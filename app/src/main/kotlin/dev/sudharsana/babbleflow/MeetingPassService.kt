package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** What the screens and the notification show about the one running pass. */
internal data class PassUi(
    val noteId: String? = null, val running: Boolean = false, val plain: Boolean = false, val progress: PassProgress? = null,
    /** How the last pass ended, shown until the screen has seen it ([MeetingPassRuntime.acknowledge]). */
    val result: PassResult? = null,
)

/**
 * The one pass at a time and the only way to start it (ADR-011 section 3, D2). [start] refuses unless a BabbleScribe screen is on show, keeps the
 * request in memory, and asks [MeetingPassService] to run it: nothing here is reachable from a broadcast, a worker or a boot, and the service takes
 * its work from memory, so a stray intent starts nothing. A kill loses the request on purpose: the meeting stays `finding` and the user taps
 * "Finish finding speakers".
 */
internal object MeetingPassRuntime {
    const val NOT_VISIBLE = "Open BabbleScribe and tap the button on the Meeting screen."
    const val BUSY = "Another pass is running. Wait for it to finish."
    const val NO_SERVICE = "Android did not let BabbleScribe start this. Try again."
    const val FLOW_CHANGED = "Your speech setup changed. Read the line again and tap once more."
    const val NEEDS_CONFIRM = "A step may already have charged for this meeting. Use Retry to send it again."
    const val PRIVATE_SESSION = "Meetings are saved notes. Turn off Private session to find who spoke."

    private class Work(val request: PassRequest, val plain: Boolean)
    private val mutable = MutableStateFlow(PassUi())
    val state: StateFlow<PassUi> get() = mutable
    @Volatile private var pending: Work? = null
    private var job: Job? = null
    /** Set when Android ends the service (time limit, destroy): the pass then writes nothing, like a kill. */
    private val abandoned = AtomicBoolean(false)
    /**
     * The user's Cancel for the pass that is marked running now. Level triggered: [cancel] records it whenever a pass is running, whatever [job] holds,
     * because [job] can be the finished job of an earlier pass or a job that is ending, and the job that will run this pass is not known yet. [attach]
     * applies it to the new job. Every [start] that is accepted clears it, and so do [release] and a refused service start, so it never reaches a later pass.
     */
    private var cancelRequested = false

    /**
     * Starts a pass from a screen the user is looking at. Returns the sentence to show when it could not start, or null when the service was asked to
     * run it. [visible] and [starter] are seams for tests; the defaults are the real ones.
     */
    fun start(
        c: Context, request: PassRequest, plain: Boolean = false, visible: () -> Boolean = { AppVisibility.isVisible },
        starter: (Context) -> Unit = ::startService,
        privateBlocked: () -> Boolean = { RecordingRuntime.peek()?.state?.value?.let { it.gatesPrivate } == true },
    ): String? {
        if (!visible()) return NOT_VISIBLE
        // Meetings are saved notes: a Private session or a private field keeps nothing, and sends nothing for one (as Transcribe again refuses).
        if (privateBlocked()) return PRIVATE_SESSION
        runCatching { c.appPrefs().let { p -> if (p.getString(MeetingPassWorker.PENDING_PREF, null) == request.noteId) p.edit().remove(MeetingPassWorker.PENDING_PREF).apply() } }
        // The "Charging" notice (one slot) is stale once a pass is started by hand. It names its meeting only through PENDING_PREF, read above.
        runCatching { c.getSystemService(NotificationManager::class.java).cancel(MeetingPassWorker.NOTIFICATION_ID) }
        synchronized(this) {
            if (mutable.value.running || pending != null) return BUSY
            pending = Work(request, plain); cancelRequested = false
            // Reset here, not when a pass begins to run: an abandon that lands between two queued passes belongs to the first one.
            abandoned.set(false)
            mutable.value = PassUi(request.noteId, running = true, plain = plain, progress = PassProgress(PassStage.STARTING))
        }
        return try { starter(c.applicationContext); null } catch (e: Exception) {
            synchronized(this) { pending = null; cancelRequested = false; mutable.value = PassUi() }
            NO_SERVICE
        }
    }

    private fun startService(c: Context) = ContextCompat.startForegroundService(c, Intent(c, MeetingPassService::class.java))

    /** The service takes the request once. Null means there is nothing to run, and the service stops itself. */
    @Synchronized internal fun take(): Pair<PassRequest, Boolean>? = pending?.also { pending = null }?.let { it.request to it.plain }

    /** Runs the taken request to its end and reports through [state]. Returns how it ended. The service's job; cancelling it is [cancel] or [abandon]. */
    /** Test seam: builds the pass dependencies instead of the real stores, flows and engines. */
    @Volatile internal var depsFactory: ((Context) -> PassDeps)? = null

    internal suspend fun execute(c: Context, work: Pair<PassRequest, Boolean>, deps: PassDeps = depsFactory?.invoke(c) ?: MeetingPassDeps.create(c) { abandoned.get() }): PassResult {
        val (request, plain) = work
        val runner = MeetingPassRunner(deps)
        val progress = { p: PassProgress -> mutable.value = mutable.value.copy(progress = p) }
        // Live for exactly the run, however it ends: the Library must not call this note's audio interrupted, and Delete must wait.
        return LiveWork.run(request.noteId, LiveKind.MEETING_PASS) {
            val result = try {
                if (plain) runner.runPlain(request.noteId, progress, request.confirmed, request.flow) else runner.run(request, progress)
            } catch (e: CancellationException) { finish(request.noteId, plain, null); throw e }
            catch (e: Exception) { PassResult.Failed(MeetingPassRunner.UNEXPECTED, offerPlain = !plain) }
            finish(request.noteId, plain, result)
            result
        }
    }

    private fun finish(noteId: String, plain: Boolean, result: PassResult?) { mutable.value = PassUi(noteId, running = false, plain = plain, result = result) }

    /** The screen has shown the result. */
    fun acknowledge() { if (!mutable.value.running) mutable.value = PassUi() }

    /** The service could not even start (Android refused the promotion): nothing ran, so nothing may stay marked as running. */
    internal fun release() { synchronized(this) { pending = null; job = null; cancelRequested = false; mutable.value = PassUi() } }

    /**
     * A request that was accepted while a cancelled (or abandoned) pass was ending and that no job will take: the service's loop calls this as it ends.
     * Nothing stays pending and nothing stays marked as running, so the person can tap again. Does nothing when no request is waiting.
     */
    internal fun releaseUnserved() {
        synchronized(this) {
            val work = pending ?: return
            release()
            // Say so on the screen that asked, with the sentence a refused start already uses, so the Find speakers sheet stops waiting and reads "Try again."
            mutable.value = PassUi(work.request.noteId, running = false, plain = work.plain, result = PassResult.Refused(NO_SERVICE))
        }
    }

    /** True while a request is accepted and no job has taken it yet. */
    internal fun hasPending(): Boolean = synchronized(this) { pending != null }

    internal fun attach(j: Job?) { synchronized(this) { job = j; if (cancelRequested) { cancelRequested = false; j?.cancel() } } }

    /**
     * The user's Cancel: the pass is cancelled and settles as `failed` (or `ready` when an earlier pass exists). The request is recorded for every running
     * pass, and the attached job is cancelled as well. The recorded request is what stops a pass whose job is not attached yet: [job] may still be the
     * finished job of the pass before, or a job in its tail that will not run this pass, and cancelling either does nothing for this pass.
     */
    fun cancel() { synchronized(this) { if (mutable.value.running) cancelRequested = true; job?.cancel() } }

    /** Android ended the service: nothing is written, the meeting stays `finding`. */
    internal fun abandon() { abandoned.set(true); synchronized(this) { job }?.cancel() }

    internal fun resetForTest() { synchronized(this) { pending = null; job = null; mutable.value = PassUi(); abandoned.set(false); depsFactory = null; cancelRequested = false } }
    internal fun abandonedForTest() = abandoned.get()
    /** Test seam: the job the service attached, so a test can join the whole job tail (not only [PassUi.running], which turns false before the tail ends). Reads only. */
    @VisibleForTesting internal fun jobForTest(): Job? = synchronized(this) { job }
}

/**
 * The foreground service of type dataSync that runs a pass (ADR-011 section 3, D2). It is started only by [MeetingPassRuntime.start] from a visible
 * screen, shows "Finding who spoke" for the whole pass, never restarts itself (START_NOT_STICKY), and stops when the result is saved or the user
 * cancels. When Android calls [onTimeout] or destroys it, the pass writes nothing: the meeting stays `finding`.
 */
class MeetingPassService : Service() {
    companion object {
        const val CHANNEL = "meeting-pass"
        const val NOTIFICATION_ID = 47
        const val RESULT_ID = 48
        const val ACTION_CANCEL = "dev.sudharsana.babblescribe.MEETING_PASS_CANCEL"
        /** Test seam: replaces the call that promotes the service to the foreground. */
        @Volatile internal var foregroundStarter: ((MeetingPassService, Int, Notification, Int) -> Unit)? = null
        /** Test seam: the dispatcher the next service instance runs its job on, so a test can hold the job's first step until the job is attached. */
        @Volatile internal var dispatcherForTest: CoroutineDispatcher? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + (dispatcherForTest ?: Dispatchers.Default))
    @Volatile private var started = false
    @Volatile private var lastStartId = 0
    /**
     * True when [onStartCommand] returned early because this instance's job was still running while a request was waiting, so the intent that carried it is spent. The loop reads
     * it as the job ends: a request that is still waiting then has no intent left to start it (a cancelled job cannot run it), so it is released.
     * Guarded by this instance's monitor.
     */
    private var startSwallowed = false
    /**
     * Keeps the CPU awake for a pass, so the screen can be off while the phone model runs. Held from before a pass begins until it has ended, however it
     * ends, and again for each pass the job takes next; time capped by [PartialWakeLock] (6 hours, the data sync limit) as a safety net. Not reference counted and safe to release twice.
     */
    private val wake: WakeLockPort = PartialWakeLock(this, PartialWakeLock.MEETING_PASS_TAG, PartialWakeLock.MEETING_TIMEOUT_MS)
    override fun onBind(intent: Intent?): IBinder? = null

    @OptIn(DelicateCoroutinesApi::class)
    @Synchronized override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            MeetingPassRuntime.cancel()
            // An idle instance (its loop has ended) has nothing left to stop it but this: the stop at the end of its loop may have carried an older id that this Cancel's
            // start made stale. An id keeps a newer start that Android has queued alive.
            if (!started) stopSelf(startId)
            return START_NOT_STICKY
        }
        // While a job runs, a request that arrives is picked up by its loop when the current pass ends.
        // Remember the swallow only for a request that is waiting right now: the intent of a request the loop already took, or one that has not been
        // accepted yet, leaves nothing for the loop to release.
        if (started) { if (MeetingPassRuntime.hasPending()) startSwallowed = true; return START_NOT_STICKY }
        val work = MeetingPassRuntime.take()
        if (work == null) {
            // Nothing in memory to run (a stray intent, or a restart after a kill): a service that was started must still reach startForeground first.
            runCatching { promote(notification(getString(R.string.meeting_pass_notify_title), "")) }; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId)
            return START_NOT_STICKY
        }
        started = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.meeting_pass_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        try { promote(notification(getString(R.string.meeting_pass_notify_title), "")) }
        catch (e: Exception) {
            // Android refused the promotion. Nothing was sent: the meeting is untouched and the user can try again from the screen.
            started = false; MeetingPassRuntime.release(); stopSelf(startId); return START_NOT_STICKY
        }
        // ATOMIC: a Cancel recorded before this job was attached cancels it at once, and the body must still run to settle the pass and stop the service.
        // With the default start a job that is cancelled before its first run never runs its body, and the pass would stay marked as running.
        val job = scope.launch(start = CoroutineStart.ATOMIC) {
            // The job can run before the line below attaches it (it starts on its dispatcher as soon as launch returns). Attach here first, on the job's own
            // thread, so a recorded Cancel is applied before the pass calls any engine. attach clears the record, so the outer attach applies nothing twice.
            MeetingPassRuntime.attach(coroutineContext.job)
            val collector = launch { MeetingPassRuntime.state.collect { ui -> if (ui.running) update(ui) } }
            var next: Pair<PassRequest, Boolean>? = work
            var endId = 0
            while (next != null) {
                val current = next
                // Taken for this pass and given back when it ends, on every way out: the next pass of this job takes it again, and none is released early.
                val result = try { runCatching { wake.acquire() }; MeetingPassRuntime.execute(this@MeetingPassService, current) } catch (e: CancellationException) { null } finally { wake.release() }
                if (result != null && !AppVisibility.isVisible) postResult(result, current.first.noteId)
                synchronized(this@MeetingPassService) {
                    // A request that came in while this pass ended runs next; with none, the service ends. A start that lands after this block has a
                    // newer id, so stopSelf(endId) leaves it alone.
                    val swallowed = startSwallowed; startSwallowed = false
                    // A job that is cancelled (by its own Cancel, or because Android ended the service) takes nothing next: a request run here would start on a service
                    // that is going away. It stays pending for its own start on the next instance.
                    val cancelled = result == null || !isActive
                    next = if (cancelled) null else MeetingPassRuntime.take()
                    if (next == null) {
                        // This job was cancelled and cannot run a request in its place. One that was accepted after the pass settled, whose intent
                        // arrived while this job still ran (and was ignored), has nothing left to start it: let it go, so the screen is not stuck on a
                        // pass that never runs. One whose intent has not arrived yet is left alone: that intent starts a new job once `started` is false.
                        if (cancelled && swallowed) MeetingPassRuntime.releaseUnserved()
                        started = false; endId = lastStartId; stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
            }
            collector.cancel()
            stopSelf(endId)
        }
        MeetingPassRuntime.attach(job)
        return START_NOT_STICKY
    }

    private fun promote(n: Notification) {
        val starter = foregroundStarter
        if (starter != null) starter(this, NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(NOTIFICATION_ID, n)
    }

    private fun open() = PendingIntent.getActivity(this, 49, Intent(this, MainActivity::class.java).putExtra("screen", Routes.MEETING)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun notification(title: String, text: String): Notification {
        val cancel = PendingIntent.getService(this, 50, Intent(this, MeetingPassService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentTitle(title).setContentText(text)
            .setContentIntent(open()).setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).addAction(0, getString(R.string.meeting_find_cancel), cancel).build()
    }

    private fun update(ui: PassUi) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(getString(R.string.meeting_pass_notify_title), MeetingPassText.progress(this, ui.progress))) }
    }

    private fun postResult(result: PassResult, noteId: String) {
        val saved = result is PassResult.Saved
        runCatching {
            // The tap opens the Meeting screen, which opens this meeting's view from the app's own setting (an intent extra could name any meeting).
            if (NoteLabels.ID.matches(noteId)) appPrefs().edit().putString(MeetingPassWorker.PENDING_PREF, noteId).commit()
            getSystemService(NotificationManager::class.java).notify(noteId.takeIf { NoteLabels.ID.matches(it) }, RESULT_ID, NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(getString(if (saved) R.string.meeting_pass_done_title else R.string.meeting_pass_failed_title))
                .setContentText(getString(R.string.meeting_pass_done_text)).setContentIntent(open()).setAutoCancel(true).setSilent(true).build())
        }
    }

    /** Says the pass paused. No meeting text in it, and the meeting stays `finding` for the user's tap. */
    private fun postTimeoutNotice() {
        val noteId = MeetingPassRuntime.state.value.noteId
        runCatching {
            getSystemService(NotificationManager::class.java).notify(noteId, RESULT_ID, NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(getString(R.string.meeting_pass_notify_title)).setContentText(getString(R.string.meeting_pass_timeout_text))
                .setContentIntent(open()).setAutoCancel(true).setSilent(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
        }
    }

    /**
     * Whether this instance runs the pass that is marked running now. Only that instance may abandon it or tell the person it paused. A request that is accepted and
     * not yet taken is marked running too, but no job runs it: in the moment between a pass settling and its loop taking the monitor that request belongs to whichever
     * instance starts for it, not to this one.
     */
    private fun ownsRunningPass() = started && MeetingPassRuntime.state.value.running && !MeetingPassRuntime.hasPending()

    /**
     * Android's time limit for the data sync type: nothing is written, the meeting stays `finding`. An instance that owns no running pass marks nothing and posts
     * nothing, but still stops itself, as Android requires. It stops for the newest start it has seen (not unconditionally): a request accepted after this
     * instance's loop ended has its start queued in Android, and a stop without an id would drop it and leave the screen on a pass that never runs. Android keeps the
     * service alive for that start; it finds the promotion refused (the limit is used up) or the cancelled loop, and releases the request.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (ownsRunningPass()) { MeetingPassRuntime.abandon(); postTimeoutNotice() }
        wake.release(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(lastStartId)
    }

    /** Only the instance that owns the running pass abandons it: Android destroys an old instance after the next pass has started on a new one. */
    override fun onDestroy() { if (ownsRunningPass()) MeetingPassRuntime.abandon(); scope.cancel(); wake.release(); super.onDestroy() }
}

/** The words of the progress line, from resources. */
internal object MeetingPassText {
    fun progress(c: Context, p: PassProgress?): String = when (p?.stage) {
        null, PassStage.STARTING -> c.getString(R.string.meeting_pass_starting)
        PassStage.SPEAKERS -> c.getString(R.string.meeting_pass_speakers)
        PassStage.WORDS -> c.getString(R.string.meeting_pass_words, p.done, p.total)
        PassStage.TURNS -> c.getString(R.string.meeting_pass_turns, p.total, p.done)
        PassStage.PLAIN -> c.getString(R.string.meeting_pass_plain, p.done, p.total)
        PassStage.SAVING -> c.getString(R.string.meeting_pass_saving)
    }
}
