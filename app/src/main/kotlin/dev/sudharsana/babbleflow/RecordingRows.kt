package dev.sudharsana.babbleflow

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

internal val BUSY_STATES = setOf("recording", "restoring")
internal val ACTIVE_PHASES = setOf(StudioPhase.RECORDING, StudioPhase.PROCESSING)

/**
 * A recording left `recording` or `transcribing` that no live job owns was cut short (process death, a kill). Returns it
 * marked `interrupted` so Transcribe continues it, or null when it is fine. Only the status and message change: audio and saved parts stay.
 */
internal fun staleReconciled(record: VoiceRecording, live: (String) -> Boolean): VoiceRecording? = when {
    live(record.id) -> null
    record.status == "recording" -> record.copy(status = "interrupted")
    record.status == "transcribing" -> record.copy(status = "interrupted", message = RecordingMessages.TRANSCRIPTION_STOPPED)
    else -> null
}

/** A short label for where a recording stands: its own progress, or how much of it has reached the server. */
internal fun recordingStateLabel(c: android.content.Context, record: VoiceRecording): String = when {
    record.status == "recording" -> c.getString(R.string.lo_rec_recording)
    record.status == "restoring" -> c.getString(R.string.lo_rec_restoring)
    record.status == "interrupted" -> c.getString(R.string.lo_rec_interrupted)
    record.status == "transcribing" -> c.getString(R.string.lo_rec_transcribing)
    record.chunks > 0 && record.syncedChunks >= record.chunks -> c.getString(R.string.lo_rec_synced)
    record.syncedChunks == 0 -> c.getString(R.string.lo_rec_not_synced)
    else -> c.getString(R.string.lo_rec_partly_synced, record.syncedChunks, record.chunks)
}

/** "1:24 · 14 Oct · Synced". */
internal fun recordingMeta(c: android.content.Context, record: VoiceRecording): String =
    listOf(recordingTime(record.durationMs), historyDate(record.createdAt).substringBefore(" ·"), recordingStateLabel(c, record))
        .joinToString(" · ")

/** An empty message: the field is text, and code compares it, so the constant keeps the empty literal out of the screens. */
internal const val NO_MESSAGE = ""

/**
 * The fixed English messages stored on a recording row. The constants stay English because code stores and compares them; a screen shows
 * them through [show], which gives the phone's language for a message it knows and the text itself for any other.
 */
internal object RecordingMessages {
    const val MEETING_STOPPED = "Meeting recording stopped. The audio so far is kept."
    const val TRANSCRIPTION_STOPPED = "Transcription stopped. Tap Transcribe to continue."
    const val TRANSCRIPTION_FAILED_KEPT = "Transcription failed; original audio is kept"
    const val TRANSCRIPTION_STOPPED_KEPT = "Transcription stopped; original audio kept"
    /** A failed upload, whatever the reason: what the failure said can name an address or hold a server's words, so it is not kept. */
    const val SYNC_PENDING = "Sync pending; original audio remains on this phone"

    internal val known: Set<String> = setOf(MEETING_STOPPED, TRANSCRIPTION_STOPPED, TRANSCRIPTION_FAILED_KEPT, TRANSCRIPTION_STOPPED_KEPT, SYNC_PENDING)

    fun show(c: android.content.Context, text: String): String = when (text) {
        MEETING_STOPPED -> c.getString(R.string.l10n_st_rec_meeting_stopped)
        TRANSCRIPTION_STOPPED -> c.getString(R.string.l10n_st_rec_transcription_stopped)
        TRANSCRIPTION_FAILED_KEPT -> c.getString(R.string.l10n_fin_a_rec_failed_kept)
        TRANSCRIPTION_STOPPED_KEPT -> c.getString(R.string.l10n_fin_a_rec_stopped_kept)
        SYNC_PENDING -> c.getString(R.string.l10n_srv_vs_sync_pending)
        else -> text
    }
}
