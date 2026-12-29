package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What a shared note says about itself on its page (design share-audio-in, sections 5 and 6). */
internal object SharedNoteLines {
    /** Test seam: whether the paired server answers a health check now. The default asks the labels route's `/health`, once, and only for a note that could use it. */
    @Volatile internal var serverAnswers: suspend (Context) -> Boolean = { c ->
        withContext(Dispatchers.IO) { LabelRoute.capture(c)?.let { LabelsClient(it).available() } != null }
    }

    /** The phone wrote at least one piece of a note that was kept off the cloud (Q9). Only then can the server offer a better one. */
    fun phoneWroteIt(entry: TranscriptEntry): Boolean = entry.source == TranscriptSource.SHARED_LOCAL && entry.speechMode == "phone"

    /**
     * The one tap better transcript: Transcribe again on exactly the paired server, no polishing, with the phone's text kept as a version. The paired
     * server is the user's own, so the tap is its consent. Never built by anything but the user's tap.
     */
    fun betterOverride(entry: TranscriptEntry, now: Long = System.currentTimeMillis()) = RouteOverride(
        SpeechChoice(PAIRED_SERVER_ID, "", entry.requestedLanguage?.takeIf { it.isNotBlank() && it != "auto" }), PolishChoice.Off, consentAt = now,
    )
}

/**
 * The lines under a shared note's details: "First 40 minutes only" for a file that was cut, and where the work stands ("Transcribing, 3 of 9", paused,
 * waiting for the server) while the job is not finished. They come from the job list, so they follow it live. A note of the user's own voice shows none.
 */
@Composable internal fun SharedNoteStatus(c: Context, noteId: String, source: String, modifier: Modifier = Modifier) {
    if (TranscriptSource.isOwnVoice(source)) return
    val jobs = remember { ShareJobs.get(c) }
    val revision by jobs.changes.collectAsState()
    val job = remember(revision, noteId) { jobs.get(noteId) } ?: return
    val working = !job.state.finished
    if (!job.cutAt40 && !working) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        if (job.cutAt40) Text(stringResource(R.string.shared_note_cut), Modifier.testTag("shared-cut-line"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (working) Text(ShareText.rowLine(c, job), Modifier.testTag("shared-progress-line"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * True once the paired server answers, for a note the phone wrote. The health check runs only for such a note, and again when the note changes.
 * An http server is not asked by itself ([UnattendedSync.pairedNeedsTap]): the button is offered, and the tap asks before anything is run.
 */
@Composable internal fun rememberServerOffersBetter(c: Context, entry: TranscriptEntry): Boolean {
    val could = SharedNoteLines.phoneWroteIt(entry)
    val answers by produceState(false, entry.id, could) {
        value = false
        if (could) value = runCatching {
            if (withContext(Dispatchers.IO) { UnattendedSync.pairedNeedsTap(c) }) withContext(Dispatchers.IO) { LabelRoute.capture(c) != null }
            else SharedNoteLines.serverAnswers(c)
        }.getOrElse { if (it is CancellationException) throw it else false }
    }
    return could && answers
}

/** When the note page offers the compact audio player: only for a shared note, and only once its recording is finished and no job still writes it. */
internal object SharedNotePlayer {
    fun shows(source: String, status: String, live: Boolean, shareJobWorking: Boolean): Boolean =
        !TranscriptSource.isOwnVoice(source) && status !in BUSY_STATES && !live && !shareJobWorking
}

/** The compact player under a shared note's details. Plays the stored copy on the phone; nothing is sent anywhere. */
@Composable internal fun SharedNotePlayerSlot(c: Context, noteId: String, source: String, recording: VoiceRecording?) {
    // A shared note owns the recording with its own id; any other pairing is not trusted with a player.
    if (recording == null || TranscriptSource.isOwnVoice(source) || recording.id != noteId) return
    val jobs = remember { ShareJobs.get(c) }
    val revision by jobs.changes.collectAsState()
    val working = remember(revision, noteId, recording.id) { listOf(noteId, recording.id).any { jobs.get(it)?.state?.finished == false } }
    val live by LiveWork.jobs.collectAsState()
    if (!SharedNotePlayer.shows(source, recording.status, live.any { it.id == noteId || it.id == recording.id }, working)) return
    Box(Modifier.testTag("shared-note-player")) { RecordingPlayer(VoiceRecordingStore.get(c), recording) }
}
