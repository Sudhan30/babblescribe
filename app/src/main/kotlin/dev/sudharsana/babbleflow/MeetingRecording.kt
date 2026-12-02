package dev.sudharsana.babbleflow

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File

/** Settings of meeting capture that are decided by measurement on the owner's phone (ADR-011 device gates), kept in one place. */
internal object MeetingFlags {
    /** Off until the owner's device check DM1 shows that it helps: a recording must not hold the CPU awake for nothing. */
    @Volatile var wakeLockEnabled = false
    /** `VOICE_RECOGNITION` until device check DM2 shows that `MIC` hears distant voices more clearly. */
    @Volatile var audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
}

object MeetingLimits {
    /** The hard stop (ADR-011 section 1). */
    const val MAX_MS = 4L * 3_600_000
    const val LIMIT_MESSAGE = "Meeting reached 4 hours of recording · everything is kept"
    /** A paused meeting records nothing but keeps its notification; after this long it ends and the audio is kept. */
    const val MAX_PAUSE_MS = 2L * 3_600_000
    const val PAUSE_LIMIT_MESSAGE = "Meeting ended after a 2 hour pause · everything is kept"
    fun maxFrames(rate: Int): Long = MAX_MS * rate / 1000
    /** Whether [frames] recorded at [rate] have used up the four hours. */
    fun reached(frames: Long, rate: Int): Boolean = frames >= maxFrames(rate)
}

/** How the microphone is opened for a meeting. [continueRate] is the one rate of a recording that is being continued. */
class MeetingCapture(val continueRate: Int? = null) {
    val audioSource: Int get() = MeetingFlags.audioSource
    /** 16 kHz first (what recognition and speaker models use, a third of the storage), then the rates the phone may insist on. */
    fun rates(): List<Int> = if (continueRate != null) listOf(continueRate) else listOf(16000, 48000, 44100, 32000)
    companion object { const val CANNOT_CONTINUE = "This meeting can no longer be continued." }
}

sealed interface MeetingStart {
    object Started : MeetingStart
    data class Refused(val message: String) : MeetingStart
}

/** The reasons a meeting does not start. Each is a plain sentence, shown as it is. Nothing here touches the recorder session. */
internal object MeetingGate {
    const val NOT_VISIBLE = "Open BabbleScribe and tap Start on the Meeting screen."
    const val NO_MICROPHONE = "Allow microphone access to record a meeting."
    const val PRIVATE_SESSION = "Meetings are saved notes. Turn off Private session to record one."
    const val HISTORY_OFF = "Meetings are saved notes. Turn on Save notes in history to record one."
    const val BUSY = "Finish your current recording first, then start the meeting."
    const val DICTATION = "Dictation is using the microphone. Finish it, then start the meeting."
    const val NO_STORE = "Could not start the meeting. Free up space and try again."

    fun refusal(
        visible: Boolean, microphoneAllowed: Boolean, privateSession: Boolean, historyOn: Boolean,
        phase: StudioPhase, source: String, leaseHeld: Boolean, keyboardHoldsTake: Boolean,
    ): String? = when {
        !visible -> NOT_VISIBLE
        !microphoneAllowed -> NO_MICROPHONE
        privateSession -> PRIVATE_SESSION
        !historyOn -> HISTORY_OFF
        keyboardHoldsTake || leaseHeld || (phase in setOf(StudioPhase.RECORDING, StudioPhase.PROCESSING) && source in setOf("overlay", "keyboard")) -> DICTATION
        phase in setOf(StudioPhase.RECORDING, StudioPhase.PROCESSING) -> BUSY
        else -> null
    }
}

/** "About 3 h 40 min of space": what the free storage buys at 16 kHz mono, never more than the 4 hour limit. */
internal object MeetingSpace {
    const val BYTES_PER_SECOND = 16000L * 2
    /** Free bytes of the volume holding the recordings, read with StatFs. */
    fun freeBytes(context: Context): Long = Problems.freeBytes(File(context.noBackupFilesDir, "voice-library"))
    fun usableMs(freeBytes: Long): Long = ((freeBytes - Problems.MIN_FREE_BYTES).coerceAtLeast(0L) / BYTES_PER_SECOND).coerceAtMost(MeetingLimits.MAX_MS / 1000) * 1000
    fun line(context: Context, freeBytes: Long): String {
        val ms = usableMs(freeBytes)
        if (ms >= MeetingLimits.MAX_MS) return context.getString(R.string.meeting_space_full)
        val minutes = (ms / 60_000 / 5) * 5
        if (minutes < 10) return context.getString(R.string.meeting_space_none)
        val h = minutes / 60; val m = minutes % 60
        return when {
            h > 0 && m > 0 -> context.getString(R.string.meeting_space_hm, h, m)
            h > 0 -> context.getString(R.string.meeting_space_h, h)
            else -> context.getString(R.string.meeting_space_m, m)
        }
    }
}

/**
 * The partial wake lock that keeps the 5 second write loop running with the screen off. It does nothing while
 * [MeetingFlags.wakeLockEnabled] is false. [release] is safe to call any number of times and from any exit path.
 */
internal class MeetingWakeLock(private val context: Context) {
    private var lock: PowerManager.WakeLock? = null
    val held: Boolean @Synchronized get() = lock?.isHeld == true
    @Synchronized fun acquire() {
        if (!MeetingFlags.wakeLockEnabled || lock != null) return
        val manager = context.getSystemService(PowerManager::class.java) ?: return
        lock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "babblescribe:meeting").apply {
            setReferenceCounted(false)
            acquire(TIMEOUT_MS)
        }
    }
    @Synchronized fun release() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
    }
    companion object { const val TIMEOUT_MS = MeetingLimits.MAX_MS + 5 * 60_000 }
}

/**
 * Opens the microphone for a meeting and only then starts the recording service, so a start that fails (no storage, the microphone busy)
 * never creates a service that would have to be promoted as something else. A service start Android refuses is handed to [onRefused]
 * with the capture left running: the audio is kept, never cancelled.
 */
internal fun startMeetingCapture(
    capture: StudioAudioSource, context: Context, onRefused: (ForegroundStartRefused) -> Unit,
    onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit,
) {
    capture.start(onLevel, onComplete, onError)
    try { startMeetingService(context) } catch (refused: ForegroundStartRefused) { onRefused(refused) }
}

/**
 * Starts the recording service for a meeting with plain `startService`, never `startForegroundService`. A service started the second way
 * must call `startForeground` or Android raises "did not then call startForeground", even if the service stops itself at once; a meeting
 * can end its service the moment a promotion is refused, so it must not carry that promise. A plain start is allowed because the
 * Meeting screen is on show (the start gate). A start Android refuses becomes [ForegroundStartRefused].
 */
internal fun startMeetingService(c: Context) {
    try { c.startService(Intent(c, RecordingService::class.java)) }
    catch (e: IllegalStateException) { throw ForegroundStartRefused(e) }
    catch (e: SecurityException) { throw ForegroundStartRefused(e) }
}

/** One shared meeting database for the process. */
internal object MeetingRuntime {
    @Volatile private var instance: MeetingStore? = null
    fun get(c: Context): MeetingStore = instance ?: synchronized(this) {
        instance ?: MeetingStore(MeetingDatabase(c.applicationContext), AesHistoryCipher.android()).also { store ->
            instance = store
            // Clear history takes the meetings with it.
            TranscriptRepository.get(c).addClearListener { store.wipe() }
        }
    }
    internal fun createForTest(c: Context, cipher: HistoryCipher): MeetingStore = synchronized(this) { MeetingStore(MeetingDatabase(c.applicationContext), cipher).also { instance = it } }
    internal fun resetForTest() { synchronized(this) { instance = null } }
}

/** What happens to a meeting that was recording when the process died, and the way a user closes one. */
internal object MeetingSweep {
    const val CHANNEL = "meeting-recovery"
    const val NOTIFICATION_ID = 44
    const val ACTION_FINISH = "dev.sudharsana.babblescribe.MEETING_FINISH"
    const val EXTRA_ID = "meeting_id"
    /** A meeting row this young (or newer than the clock reading) belongs to a meeting that is starting, not one that was cut short. */
    const val FRESH_MS = 10_000L
    /** A row dated further than this after the clock is stale: the phone's clock was set back, so it must not stay "fresh" for ever. */
    const val MAX_CLOCK_SKEW_MS = 10L * 60_000

    /**
     * A meeting still marked `recording` that no live session owns was cut short. It becomes `interrupted` (recording and meeting row both),
     * unless it holds no audio (then both are removed) or its audio was already finished (then it is simply `recorded`). Returns the
     * interrupted ones, newest first.
     */
    fun reconcile(recordings: VoiceRecordingStore, meetings: MeetingStore, epoch: Long, liveSessionId: () -> String, now: Long): List<VoiceRecording> {
        val interrupted = mutableListOf<VoiceRecording>()
        for (record in recordings.entries()) {
            // The live session is read again for every entry (decrypting takes a while, and a Start can land in between), and a row written in
            // the last few seconds is a meeting that is only now starting.
            if (record.id == liveSessionId()) continue
            val meeting = meetings.getMeeting(record.id, epoch) ?: continue
            if (record.status == "recording" && meeting.status == MeetingStatus.INTERRUPTED) {
                // The pair a failed Continue used to leave behind: repair it, so the meeting can be continued or finished.
                val repaired = recordings.modify(record.id) { it.copy(status = "interrupted") }; interrupted += repaired; continue
            }
            if (meeting.status != MeetingStatus.RECORDING || (now - meeting.updatedAt).let { it < FRESH_MS && it > -MAX_CLOCK_SKEW_MS }) continue   // a row a little after "now" is fresh too; one far in the future is a clock that was set back
            when {
                record.frames == 0L && record.status in setOf("recording", "interrupted") -> { runCatching { recordings.delete(record.id) }; meetings.delete(record.id) }
                record.status in setOf("recording", "interrupted") -> {
                    val marked = recordings.modify(record.id) { it.copy(status = "interrupted", message = RecordingMessages.MEETING_STOPPED) }
                    meetings.putMeeting(meeting.copy(status = MeetingStatus.INTERRUPTED, updatedAt = now), epoch)
                    interrupted += marked
                }
                else -> meetings.putMeeting(meeting.copy(status = MeetingStatus.RECORDED, updatedAt = now), epoch)
            }
        }
        return interrupted
    }

    /** Closes an interrupted meeting without continuing it: the audio is kept as a finished recording. False when [id] is not an interrupted meeting. */
    fun finish(recordings: VoiceRecordingStore, meetings: MeetingStore, epoch: Long, id: String, now: Long): Boolean {
        if (!NoteLabels.ID.matches(id)) return false
        // The check and the write are one step under [transition], as in a Continue: a Finish and a Continue (or a second Finish) on the same
        // meeting cannot both pass the check, so exactly one of them wins.
        return synchronized(transition) {
            val meeting = meetings.getMeeting(id, epoch) ?: return@synchronized false
            val record = runCatching { recordings.get(id) }.getOrNull() ?: return@synchronized false
            if (meeting.status != MeetingStatus.INTERRUPTED || record.status != "interrupted") return@synchronized false
            recordings.modify(id) { it.copy(status = "saved", message = NO_MESSAGE) }
            meetings.putMeeting(meeting.copy(status = MeetingStatus.RECORDED, updatedAt = now), epoch) == MeetingWrite.Saved
        }
    }

    /** Held while an interrupted meeting changes state: Finish (to recorded) and Continue (to recording) both check and write under it. */
    val transition = Any()

    /** The interrupted meeting to offer on the Meeting screen: the newest one that can still be continued. */
    fun pending(recordings: VoiceRecordingStore, meetings: MeetingStore, epoch: Long): VoiceRecording? =
        recordings.entries().firstOrNull { it.status == "interrupted" && meetings.getMeeting(it.id, epoch)?.status == MeetingStatus.INTERRUPTED }

    /** Runs at app start, off the main thread. Never throws. */
    fun run(c: Context) {
        runCatching {
            val app = c.applicationContext
            val history = TranscriptRepository.get(app)
            val live = { RecordingRuntime.peek()?.state?.value?.takeIf { it.phase == StudioPhase.RECORDING && it.source == "meeting" }?.sessionId ?: "" }
            val stopped = reconcile(VoiceRecordingStore.get(app), MeetingRuntime.get(app), history.policy().epoch, live, System.currentTimeMillis())
            stopped.firstOrNull()?.let { notifyStopped(app, it) }
        }
    }

    private fun notifyStopped(c: Context, record: VoiceRecording) {
        runCatching {
            val manager = c.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, c.getString(R.string.meeting_recovery_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(c, 45, Intent(c, MainActivity::class.java).putExtra("screen", Routes.MEETING)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
            val finish = PendingIntent.getBroadcast(c, 46, Intent(c, MeetingActionReceiver::class.java).setAction(ACTION_FINISH).putExtra(EXTRA_ID, record.id), flags)
            manager.notify(NOTIFICATION_ID, NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(c.getString(R.string.meeting_recovery_title, (record.durationMs / 60_000).coerceAtLeast(1).toInt()))
                .setContentText(c.getString(R.string.meeting_recovery_text))
                .setContentIntent(open).setAutoCancel(true).setSilent(true)
                .addAction(0, c.getString(R.string.meeting_recovery_continue), open).addAction(0, c.getString(R.string.meeting_recovery_finish), finish).build())
        }
    }
}

/** Handles Finish on the "Meeting recording stopped" notification. Not exported: only this app's own notification can send it. */
class MeetingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MeetingSweep.ACTION_FINISH) return
        val id = intent.getStringExtra(MeetingSweep.EXTRA_ID) ?: return
        val pending = goAsync()
        Thread({
            try {
                val app = context.applicationContext
                MeetingSweep.finish(VoiceRecordingStore.get(app), MeetingRuntime.get(app), TranscriptRepository.get(app).policy().epoch, id, System.currentTimeMillis())
                app.getSystemService(NotificationManager::class.java).cancel(MeetingSweep.NOTIFICATION_ID)
            } catch (_: Exception) {
            } finally { pending.finish() }
        }, "babblescribe-meeting-finish").start()
    }
}
