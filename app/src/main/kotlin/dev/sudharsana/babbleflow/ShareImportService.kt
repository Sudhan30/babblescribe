package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The import lane's one place to start, continue and cancel shared file jobs (design share-audio-in, section 5), built like [MeetingPassRuntime]. The
 * jobs live in [ShareJobs], so unlike a meeting pass nothing needs to be held in memory: the service picks the oldest job it may run. A job that was
 * running when Android killed the process becomes `PAUSED_ASK` at the next app start ([recoverAfterKill]) and runs again only when the user taps
 * "Tap to continue" ([resume]), because Android does not allow a foreground service to start from the background.
 */
internal object ShareImportRuntime {
    const val ACTION_CONTINUE = "dev.sudharsana.babblescribe.SHARE_IMPORT_CONTINUE"
    const val ACTION_CANCEL = "dev.sudharsana.babblescribe.SHARE_IMPORT_CANCEL"
    const val EXTRA_JOB = "job"
    const val NO_SERVICE = "Android did not let BabbleScribe start this. Try again."

    private var job: Job? = null
    private var current: String? = null
    private var currentJob: Job? = null
    /** Set when Android ends the service (time limit, destroy): the running job stops after its current piece and waits for the user's tap. */
    private val abandoned = AtomicBoolean(false)
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    /** The last state and failure counted for each job, so a repeated call for the same state counts once. */
    private val counted = ConcurrentHashMap<String, String>()
    /** Receives every job change while a service runs, for the notification. */
    @Volatile internal var listener: ((ShareJob) -> Unit)? = null
    /**
     * Deletes the recording of a shared file that made no note, through the normal delete path (a recording a note names stays). A seam for tests.
     * A shared recording nobody can see is audio the user cannot open or delete from anywhere, so Cancel and Dismiss take it away with the job.
     */
    @Volatile internal var audioDiscarder: suspend (Context, String) -> Boolean = ::deleteSharedAudio
    /** Test seam: builds the dependencies instead of the real stores, routes and decoder. */
    @Volatile internal var depsFactory: ((Context) -> ShareDeps)? = null

    /** Asks the service to run what is waiting. Returns the sentence to show when Android refused, or null. [starter] is a seam for tests. */
    fun start(c: Context, starter: (Context) -> Unit = ::startService): String? {
        abandoned.set(false)
        return try { starter(c.applicationContext); null } catch (e: Exception) { NO_SERVICE }
    }

    private fun startService(c: Context) = ContextCompat.startForegroundService(c, Intent(c, ShareImportService::class.java))

    /** The user tapped "Tap to continue": [id], or every paused job when null, is queued again and the service runs it. */
    fun resume(
        c: Context, id: String? = null, jobs: ShareJobs = ShareJobs.get(c), noticeCanceller: (Context) -> Unit = ShareImportService::cancelContinueNotice,
        starter: (Context) -> Unit = ::startService,
    ): String? {
        jobs.all().filter { it.state == ShareState.PAUSED_ASK && (id == null || it.id == id) }.forEach { paused ->
            // Checked inside the update: a delete may have taken the job since the list was read.
            jobs.update(paused.id) { if (it.state == ShareState.PAUSED_ASK) it.copy(state = ShareState.QUEUED, failure = "") else it }
        }
        // Android ignores auto cancel for a notice that starts a service, so the paused notice goes here once nothing is left waiting for a tap.
        if (jobs.all().none { it.state == ShareState.PAUSED_ASK }) runCatching { noticeCanceller(c) }
        return start(c, starter)
    }

    /** The user tapped Retry on a failed job whose audio is decoded: it is queued again and the service runs it. Returns the sentence to show when Android refused, or null. */
    fun retry(c: Context, id: String, jobs: ShareJobs = ShareJobs.get(c), starter: (Context) -> Unit = ::startService): String? {
        var queued = false
        jobs.update(id) { if (ShareText.canRetry(it)) { queued = true; it.copy(state = ShareState.QUEUED, failure = "") } else it }
        return if (queued) start(c, starter) else null
    }

    /** True when the recording is gone, or a note owns it (then the note is its row). Busy, or an error, is false: the audio is still there. */
    internal suspend fun deleteSharedAudio(c: Context, id: String): Boolean = try {
        val refusal = NoteDeletion.deleteTake(c, id, alsoServer = false)
        refusal == null || refusal == DeleteRefusal.InUse
    } catch (e: CancellationException) { throw e } catch (e: Exception) { false }

    /**
     * Deletes the recording first and removes the job only when that worked. A delete that did not work leaves the job, as failed, so its recording
     * stays out of the audio rows and Dismiss can try again: audio of someone else's voice is never left looking like the user's own.
     */
    internal suspend fun discardThenForget(c: Context, id: String, jobs: ShareJobs = ShareJobs.get(c)) {
        val gone = runCatching { audioDiscarder(c, id) }.getOrDefault(false)
        if (gone) jobs.remove(id)
        else jobs.update(id) { it.copy(state = ShareState.FAILED, failure = it.failure.ifEmpty { ShareFailure.CANCELLED }) }
    }

    /** The user dismissed a finished job's row (a failure it cannot retry). The note it made, if any, stays. */
    fun dismiss(c: Context, id: String, jobs: ShareJobs = ShareJobs.get(c)) {
        if (jobs.get(id)?.state != ShareState.FAILED) return
        discardInBackground(c, id, jobs)
    }

    private fun discardInBackground(c: Context, id: String, jobs: ShareJobs = ShareJobs.get(c)) {
        val app = c.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { discardThenForget(app, id, jobs) } }
    }

    /** The user's Cancel for [id]: the job and its staged bytes go. A note that already holds text stays. */
    fun cancel(c: Context, id: String) {
        cancelled += id
        val running = synchronized(this) { if (current == id) currentJob else null }
        // A running job is cancelled alone, so the jobs behind it still run; its runner removes it when it sees the cancel, so the two never race over its files.
        running?.cancel()
        // A job nobody is running goes at once.
        if (running == null) {
            // Failed first, so nothing runs it and its recording stays hidden while it is deleted; the job goes only when the delete worked.
            ShareJobs.get(c).update(id) { it.copy(state = ShareState.FAILED, failure = ShareFailure.CANCELLED) }
            runCatching { ImportStaging.android(c).delete(id) }
            cancelled -= id
            discardInBackground(c, id)
        }
    }

    internal fun cancelRequested(id: String): Boolean = id in cancelled

    /** Runs jobs, oldest first, until none is left to run on its own or Android ends the service. Cancelling the calling coroutine stops the running job. */
    internal suspend fun runAll(c: Context, deps: ShareDeps = depsFactory?.invoke(c) ?: ShareImportDeps.create(c, { abandoned.get() }, ::cancelRequested)) {
        val runner = ShareImportRunner(deps)
        var lastId: String? = null
        kotlinx.coroutines.coroutineScope {
            while (!abandoned.get()) {
                val next = deps.jobs.nextRunnable() ?: break
                // A job that comes back runnable right after a run would spin: stop, the user can tap to continue.
                if (next.id == lastId && deps.jobs.get(next.id)?.state?.runnable == true) { deps.jobs.update(next.id) { it.copy(state = ShareState.PAUSED_ASK) }; break }
                // One child per job, so the user's Cancel ends this job alone and the ones behind it still run.
                // Lazy, and known to cancel() before it starts: a Cancel that lands between picking the job and running it finds it and stops it.
                val child = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { runner.run(next.id) }
                synchronized(this@ShareImportRuntime) { current = next.id; currentJob = child }
                child.start()
                try { child.join() } finally {
                    synchronized(this@ShareImportRuntime) { current = null; currentJob = null }
                    val byUser = next.id in cancelled
                    cancelled -= next.id
                    // The runner has let go of the job (it is out of LiveWork), so a cancelled job's audio that made no note can go now.
                    if (byUser) withContext(NonCancellable) { runCatching { ImportStaging.android(c).delete(next.id) }; runCatching { discardThenForget(c, next.id, deps.jobs) } }
                }
                lastId = next.id
            }
        }
    }

    /**
     * [runAll], repeated while a job is still runnable when it ends: a job queued or resumed while the last run was finishing has its start command
     * refused (the service is "started"), so it must be picked up here. [onIdle] runs under [lock] once nothing is left to run, or Android ended the service.
     * A run that throws or is cancelled does not repeat.
     */
    internal suspend fun runUntilIdle(
        c: Context, lock: Any, deps: (() -> ShareDeps)? = null, afterRun: () -> Unit = {}, onIdle: () -> Unit,
    ) {
        while (true) {
            val d = deps?.invoke() ?: depsFactory?.invoke(c) ?: ShareImportDeps.create(c, { abandoned.get() }, ::cancelRequested)
            runAll(c, d)
            afterRun() // a seam: a test queues a job here, in the gap the service lock closes
            val idle = synchronized(lock) {
                val more = !abandoned.get() && d.jobs.nextRunnable() != null
                if (!more) onIdle()
                !more
            }
            if (idle) return
        }
    }

    /** The service is about to run jobs again: an earlier time limit no longer applies. */
    internal fun begin() { abandoned.set(false) }

    internal fun attach(j: Job?) { synchronized(this) { job = j } }

    /** Android ended the service: the running job stops after its current piece (or sooner) and waits for the user's tap. */
    internal fun abandon() { abandoned.set(true); synchronized(this) { job }?.cancel() }

    /** Called with every job change the runner makes. */
    internal fun changed(c: Context, job: ShareJob) {
        listener?.invoke(job)
        // A failure or a pause with a reason is counted once per state change by its code for Diagnostics: the code only, never a file name or text.
        val key = job.state.name + job.failure
        val changedState = counted.put(job.id, key) != key
        if (changedState && job.failure.isNotEmpty() && (job.state == ShareState.FAILED || job.state == ShareState.PAUSED_ASK)) runCatching { ShareTrouble.record(c, job.failure) }
        // The recording follows the user's existing sync settings like any other recording (Q4), once the job has ended.
        if (job.state.finished) runCatching { VoiceSyncWorker.schedule(c) }
    }

    /**
     * Called at app start, before anything runs: the process is new, so no service holds any job. Jobs a runner held become `PAUSED_ASK`, and one
     * "Tap to continue" notification says so. Returns how many changed.
     */
    fun recoverAfterKill(c: Context, before: Long = Long.MAX_VALUE, jobs: ShareJobs = ShareJobs.get(c), notifier: (Context) -> Unit = ShareImportService::postContinueNotice): Int {
        // Under the runtime's lock, so a runner that picks a job up cannot interleave: the job it holds is alive, not killed.
        val changed = synchronized(this) { jobs.recoverAfterKill(before, keep = current) }
        if (changed > 0) runCatching { notifier(c) }
        return changed
    }

    internal fun resetForTest() { synchronized(this) { job = null; current = null; currentJob = null }; abandoned.set(false); cancelled.clear(); counted.clear(); audioDiscarder = ::deleteSharedAudio; listener = null; depsFactory = null }
    internal fun abandonedForTest() = abandoned.get()
}

/**
 * The foreground service of type dataSync that runs shared file jobs. It never restarts itself (START_NOT_STICKY) and stops when no job is left to run.
 * It runs jobs from [ShareJobs], so a stray intent can run nothing the user did not already confirm. [onTimeout] and destroy stop the running job after
 * its current piece and leave it `PAUSED_ASK` with a "Tap to continue" notice.
 */
class ShareImportService : Service() {
    companion object {
        const val CHANNEL = "share-import"
        const val NOTIFICATION_ID = 45
        const val READY_ID = 46
        private const val OPEN_CODE = 41
        private const val READY_CODE = 42
        private const val READY_CODE_BASE = 1000
        /** Test seam: replaces the call that promotes the service to the foreground. */
        @Volatile internal var foregroundStarter: ((ShareImportService, Int, Notification, Int) -> Unit)? = null

        private fun channel(c: Context) = c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.share_import_channel), NotificationManager.IMPORTANCE_DEFAULT).apply { setShowBadge(false) })

        private fun open(c: Context, code: Int) = PendingIntent.getActivity(c, code, Intent(c, MainActivity::class.java).putExtra("screen", Routes.HISTORY)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /**
         * The tap on a failure notice opens the Notes list, where the Shared voice notes card holds the failed file with its Retry (W-014). It goes through
         * [OpenNoteActivity] so the list is asked for by the app itself: a note that was open is closed, because [MainActivity] is exported and reads no such request.
         */
        internal fun openList(c: Context) = PendingIntent.getActivity(c, READY_CODE,
            Intent(c, OpenNoteActivity::class.java).setData(android.net.Uri.fromParts("notes", "list", null)).putExtra(OpenNoteActivity.EXTRA_LIST, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /**
         * The tap on a ready notice opens the note itself. The intent is explicit (this app's activity), immutable, and has its own request code per note, so
         * the notices of two notes never share one PendingIntent and the second one never opens the first one's note.
         */
        internal fun openNote(c: Context, noteId: String) = PendingIntent.getActivity(c, READY_CODE_BASE + (noteId.hashCode() and 0xFFFFFF),
            // The data makes each note's intent its own: two notes can never share a PendingIntent, whatever their request codes do.
            Intent(c, OpenNoteActivity::class.java).setData(android.net.Uri.fromParts("note", noteId, null)).putExtra(OpenNoteActivity.EXTRA_NOTE, noteId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        /**
         * Takes the ready notice of note [noteId], or every ready notice when null, off the screen. It shows the note's words, so it must not outlive the
         * note: called when the note is deleted and when Clear history runs.
         */
        fun cancelReady(c: Context, noteId: String?) {
            val manager = c.getSystemService(NotificationManager::class.java) ?: return
            if (noteId != null) { manager.cancel(noteId, READY_ID); return }
            manager.activeNotifications.filter { it.id == READY_ID && it.tag != "continue" }.forEach { manager.cancel(it.tag, it.id) }
        }

        /**
         * Called under the service lock as a run ends by cancel or error: a Continue that landed during teardown left a job QUEUED with no service, so
         * the user gets the "Tap to continue" notice instead of a silent wait.
         */
        internal fun noticeIfWaiting(c: Context, jobs: ShareJobs = ShareJobs.get(c), post: (Context) -> Unit = { postContinueNotice(it) }) {
            if (jobs.nextRunnable() != null) runCatching { post(c) }
        }

        /** Takes the "Tap to continue" notice off the screen. */
        internal fun cancelContinueNotice(c: Context) {
            c.getSystemService(NotificationManager::class.java)?.cancel("continue", READY_ID)
        }

        /** "Tap to continue". Holds no text of the file. The tap starts the service in the foreground, which Android allows from a notification tap. */
        internal fun postContinueNotice(c: Context, failure: String = "") {
            channel(c)
            val resume = PendingIntent.getForegroundService(c, OPEN_CODE, Intent(c, ShareImportService::class.java).setAction(ShareImportRuntime.ACTION_CONTINUE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(NotificationManager::class.java).notify("continue", READY_ID, NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(c.getString(R.string.share_import_continue_title)).setContentText(ShareText.pausedLine(c, failure))
                .setContentIntent(resume).setAutoCancel(true).setSilent(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var started = false
    @Volatile private var lastStartId = 0
    override fun onBind(intent: Intent?): IBinder? = null

    @Synchronized override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ShareImportRuntime.ACTION_CANCEL -> { intent.getStringExtra(ShareImportRuntime.EXTRA_JOB)?.let { ShareImportRuntime.cancel(this, it) }; return START_NOT_STICKY }
            ShareImportRuntime.ACTION_CONTINUE -> ShareImportRuntime.resume(this, intent.getStringExtra(ShareImportRuntime.EXTRA_JOB)) { }
        }
        if (started) return START_NOT_STICKY
        channel(this)
        val first = ShareJobs.get(this).nextRunnable()
        // A service that was started must reach startForeground even when there is nothing to run (a stray intent, a restart after a kill).
        try { promote(notification(first)) } catch (e: Exception) { stopSelf(startId); return START_NOT_STICKY }
        if (first == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId); return START_NOT_STICKY }
        started = true
        ShareImportRuntime.listener = { job -> onJob(job) }
        ShareImportRuntime.begin()
        val running = scope.launch {
            fun finish() {
                ShareImportRuntime.listener = null
                started = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(lastStartId)
            }
            try {
                // Under this service's lock, so a start command either ran before the check (its job is seen) or runs after it (and starts a new run).
                ShareImportRuntime.runUntilIdle(this@ShareImportService, lock = this@ShareImportService, onIdle = ::finish)
            } catch (e: CancellationException) { /* stopped by Android or by the user's Cancel */ synchronized(this@ShareImportService) { noticeIfWaiting(this@ShareImportService); finish() } }
            catch (e: Exception) { /* a failure of one run never leaves the service running with nothing to do */ synchronized(this@ShareImportService) { noticeIfWaiting(this@ShareImportService); finish() } }
        }
        ShareImportRuntime.attach(running)
        return START_NOT_STICKY
    }

    private fun promote(n: Notification) {
        val starter = foregroundStarter
        if (starter != null) starter(this, NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(NOTIFICATION_ID, n)
    }

    private fun notification(job: ShareJob?): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentTitle(getString(R.string.share_import_progress_title))
            .setContentText(ShareText.progress(this, job)).setContentIntent(open(this, OPEN_CODE)).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        if (job != null) {
            val cancel = PendingIntent.getService(this, OPEN_CODE, Intent(this, ShareImportService::class.java).setAction(ShareImportRuntime.ACTION_CANCEL)
                // The job is part of the intent's identity: the Cancel of one job's notice can never be swapped for another job's by FLAG_UPDATE_CURRENT.
                .setData(android.net.Uri.fromParts("job", job.id, null)).putExtra(ShareImportRuntime.EXTRA_JOB, job.id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, getString(R.string.share_import_cancel), cancel)
        }
        return builder.build()
    }

    internal fun onJob(job: ShareJob) {
        val manager = getSystemService(NotificationManager::class.java)
        runCatching {
            when (job.state) {
                // Posted here, before the run reports the job done, so it is on screen before the service can stop: a coroutine of the service's own scope
                // is cancelled by onDestroy and lost the notice for most shares. The listener runs on the runner's IO thread, never the main thread.
                // The words are read from the saved note; a note that is gone gives the plain "ready" notice.
                ShareState.DONE -> {
                    val entry = runCatching { kotlinx.coroutines.runBlocking { TranscriptRepository.get(this@ShareImportService).entry(job.noteId) } }.getOrNull()
                    runCatching { manager.notify(job.id, READY_ID, ShareReadyNotification.build(this, CHANNEL, openNote(this, job.noteId), entry)) }
                    // The note may have been deleted while the notice was built: it shows its words, so it must not outlive the note.
                    val still = runCatching { kotlinx.coroutines.runBlocking { TranscriptRepository.get(this@ShareImportService).entry(job.noteId) } }.getOrNull()
                    if (still == null) runCatching { cancelReady(this, job.noteId) }
                }
                // A cancel is not a failure: nothing is posted, and anything this job posted before goes. The progress notice moves on to the next job.
                ShareState.FAILED -> if (job.failure == ShareFailure.CANCELLED) {
                    manager.cancel(job.id, READY_ID)
                    ShareJobs.get(this).nextRunnable()?.let { manager.notify(NOTIFICATION_ID, notification(it)) }
                } else manager.notify(job.id, READY_ID, NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                    .setContentTitle(getString(R.string.share_import_failed_title)).setContentText(ShareText.failure(this, job.failure))
                    .setContentIntent(openList(this)).setAutoCancel(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
                ShareState.PAUSED_ASK -> postContinueNotice(this, job.failure)
                else -> manager.notify(NOTIFICATION_ID, notification(job))
            }
        }
    }

    /** Android's time limit for the data sync type: the running job stops after its current piece and waits for the user's tap. */
    override fun onTimeout(startId: Int, fgsType: Int) { ShareImportRuntime.abandon(); runCatching { postContinueNotice(this) }; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }

    override fun onDestroy() { if (started) ShareImportRuntime.abandon(); ShareImportRuntime.listener = null; scope.cancel(); super.onDestroy() }
}

/** The words of the progress line and of a failure, from resources. A failure sentence is fixed per code and holds no file name and no text. */
internal object ShareText {
    fun progress(c: Context, job: ShareJob?): String = when {
        job == null -> c.getString(R.string.share_import_decoding)
        job.switchedFrom.isNotBlank() && job.state == ShareState.RUNNING -> c.getString(R.string.share_import_switched, job.switchedFrom, job.provider)
        job.state == ShareState.PAUSED_FOR_DICTATION -> c.getString(R.string.share_import_paused_dictation)
        job.state == ShareState.WAITING_FOR_SERVER -> c.getString(R.string.share_import_waiting_server)
        job.state == ShareState.DECODING || job.piecesTotal == 0 -> c.getString(R.string.share_import_decoding)
        else -> c.getString(R.string.share_import_progress, (job.piecesDone + 1).coerceAtMost(job.piecesTotal), job.piecesTotal)
    }

    /** The one line a job's row or its note shows: where it stands, in words. A finished job shows its failure sentence, or nothing when it is done. */
    fun rowLine(c: Context, job: ShareJob): String = when (job.state) {
        ShareState.DONE -> ""
        ShareState.FAILED -> failure(c, job.failure)
        ShareState.PAUSED_ASK -> pausedLine(c, job.failure)
        ShareState.STAGED, ShareState.QUEUED -> c.getString(R.string.share_job_queued)
        else -> progress(c, job)
    }

    /** A paused job says why when no way to transcribe exists (a fresh install with no model), else just that a tap continues it. */
    fun pausedLine(c: Context, failure: String): String = c.getString(when (failure) {
        ShareFailure.ROUTE_NONE -> R.string.share_import_failed_route
        ShareFailure.ROUTE_FORGOTTEN -> R.string.server_forgotten_stopped
        ShareFailure.HISTORY_OFF -> R.string.share_import_failed_history
        else -> R.string.share_import_continue_text
    })

    /** Retry helps when the audio is already decoded and only the way to words failed. A file that could not be read is read the same way again. */
    fun canRetry(job: ShareJob): Boolean = job.state == ShareState.FAILED && job.failure in RETRYABLE

    private val RETRYABLE = setOf(
        ShareFailure.ROUTE_NONE, ShareFailure.ROUTE_ALL_FAILED, ShareFailure.SERVICE_TIMEOUT,
        ShareFailure.ROUTE_KEY_REJECTED, ShareFailure.ROUTE_OFFLINE, ShareFailure.ROUTE_QUOTA, ShareFailure.ROUTE_SERVER,
    )

    fun failure(c: Context, code: String): String = c.getString(when (code) {
        ShareFailure.DECODE_NO_AUDIO, ShareFailure.DECODE_HAS_VIDEO -> R.string.share_import_failed_audio
        // A cancelled job shows a row only while its audio could not be deleted; "could not read" is the nearest sentence, and Dismiss tries the delete again.
        ShareFailure.DECODE_FAILED, ShareFailure.DECODE_STALLED, ShareFailure.CANCELLED -> R.string.share_import_failed_decode
        ShareFailure.NO_SPEECH -> R.string.share_import_failed_nospeech
        ShareFailure.HISTORY_OFF -> R.string.share_import_failed_history
        ShareFailure.ROUTE_KEY_REJECTED -> R.string.share_import_failed_key
        ShareFailure.ROUTE_OFFLINE -> R.string.share_import_failed_offline
        ShareFailure.ROUTE_QUOTA -> R.string.share_import_failed_quota
        ShareFailure.ROUTE_SERVER -> R.string.share_import_failed_server
        else -> R.string.share_import_failed_route
    })
}

/** Waits for the phone's network to change, for the job that waits for the paired server. */
internal object NetworkChange {
    /** Returns when the default network changes (or comes back), or after [ms]. The network that is up when this is called does not count as a change. */
    suspend fun awaitOrTimeout(c: Context, ms: Long) {
        val manager = c.getSystemService(ConnectivityManager::class.java) ?: run { kotlinx.coroutines.delay(ms); return }
        val signal = CompletableDeferred<Unit>()
        // The callback reports the network that is already up at once; that is not a change. With no network up, the first one to arrive is.
        val seen = AtomicBoolean(manager.activeNetwork == null)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { if (seen.getAndSet(true)) signal.complete(Unit) }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            withTimeoutOrNull(ms) { signal.await() }
        } catch (e: SecurityException) {
            kotlinx.coroutines.delay(ms)
        } finally { runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}

/**
 * The "ready" notification of a shared voice note (design share-audio-in, Q7): the transcript itself, in a big text style, visible on the lock screen.
 * A shared note holds the words of someone who is not in the room, which is the point: the user reads it without opening the phone. The text is also
 * visible to apps with notification access, which `PRIVACY.md` says. Only a shared note does this; a note of the user's own voice, or one that is gone,
 * gets the plain private "ready" notice with no words in it.
 */
internal object ShareReadyNotification {
    /** The most words put into the notification. Android shortens a long one itself; this keeps the call small. */
    const val MAX_CHARS = 5_000

    fun build(c: Context, channel: String, open: PendingIntent, entry: TranscriptEntry?): Notification {
        val builder = NotificationCompat.Builder(c, channel).setSmallIcon(R.drawable.ic_mic).setContentTitle(c.getString(R.string.share_import_ready_title))
            .setContentIntent(open).setAutoCancel(true)
        val text = entry?.takeIf { !TranscriptSource.isOwnVoice(it.source) }?.text?.trim()?.takeIf { it.isNotEmpty() }?.let(::cut)
        if (text == null) return builder.setContentText(c.getString(R.string.share_import_ready_text)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        return builder.setContentText(text.lineSequence().first().take(200)).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC).build()
    }

    /** [MAX_CHARS] characters at most, never cutting a pair of surrogates in two. */
    internal fun cut(text: String): String =
        if (text.length <= MAX_CHARS) text else text.substring(0, if (Character.isHighSurrogate(text[MAX_CHARS - 1])) MAX_CHARS - 1 else MAX_CHARS)
}
