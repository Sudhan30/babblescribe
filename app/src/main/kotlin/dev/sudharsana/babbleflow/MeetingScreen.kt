package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.launch
import dev.sudharsana.babbleflow.ui.theme.tabular
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.NotesPage
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the Meeting screen shows. A plain value, so the screen can be tested without a recorder. */
internal data class MeetingUi(
    val phase: StudioPhase = StudioPhase.IDLE,
    val paused: Boolean = false,
    val saving: Boolean = false,
    val elapsedMs: Long = 0,
    /** The live input level, 0 to 1, for the small meter. */
    val level: Float = 0f,
    val microphone: Boolean = true,
    val spaceLine: String = "",
    /** The newest interrupted meeting that can be continued, as "42 min kept", or null. */
    val interrupted: String? = null,
    /** A refusal or a result to show under the buttons. */
    val note: String = "",
    val finished: MeetingResult? = null,
    /** Why Start is grey, in a few words, or blank when it is not. Never leaves the button grey without a reason. */
    val waiting: String = "",
)

internal const val MEETING_WAIT_DICTATING = "Dictation is recording. Start the meeting when it ends."
internal const val MEETING_WAIT_FINISHING = "Finishing your last recording…"

internal fun meetingUi(state: StudioState, microphone: Boolean, spaceLine: String, interrupted: String?, refusal: String): MeetingUi {
    val ours = state.source == "meeting"
    return MeetingUi(
        // A finished dictation (READY) or a failed one (ERROR) is only a result on show: it never blocks a meeting, whoever recorded it.
        // Only a take that is still recording or being turned into text is busy.
        phase = if (state.phase in setOf(StudioPhase.ERROR, StudioPhase.READY, StudioPhase.IDLE)) StudioPhase.IDLE else if (ours) state.phase else StudioPhase.PROCESSING,
        paused = ours && state.paused, saving = ours && state.saving, elapsedMs = if (ours) state.durationMs else 0, level = if (ours && !state.paused) state.level else 0f,
        microphone = microphone, spaceLine = spaceLine, interrupted = interrupted,
        note = refusal.ifBlank { state.meeting?.message.orEmpty() }, finished = state.meeting,
        waiting = if (ours) "" else when (state.phase) { StudioPhase.RECORDING -> MEETING_WAIT_DICTATING; StudioPhase.PROCESSING -> MEETING_WAIT_FINISHING; else -> "" },
    )
}

/** The Meeting screen: Start, then a timer with Pause and End. Nothing else is shown while recording, and nothing leaves the phone. */
@Composable internal fun MeetingScreen(c: Context, studio: StudioViewModel, requestMic: () -> Unit, navigate: (String) -> Unit) {
    val state by studio.state.collectAsState()
    var refusal by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // A pause that outlasted its limit while the phone slept ends as soon as the screen is looked at.
    LaunchedEffect(state.paused) { studio.checkPauseLimit() }
    var space by remember { mutableStateOf("") }
    var interrupted by remember { mutableStateOf<VoiceRecording?>(null) }
    // Finish runs off the main thread. While it does, the interrupted card (both buttons) is hidden, so a Continue or a second Finish cannot
    // start on the same meeting. An id that was just finished is never offered again by a re-read that began before it finished.
    var finishing by remember { mutableStateOf(false) }
    val finishedIds = remember { mutableSetOf<String>() }
    // Read again whenever a meeting ends or starts, so the free space and the "continue" offer are never stale.
    LaunchedEffect(state.phase, state.meeting) {
        val (line, pending) = withContext(Dispatchers.IO) {
            val free = runCatching { MeetingSpace.line(c, MeetingSpace.freeBytes(c)) }.getOrDefault("")
            val found = runCatching {
                MeetingSweep.pending(VoiceRecordingStore.get(c), MeetingRuntime.get(c), TranscriptRepository.get(c).policy().epoch)
            }.getOrNull()
            free to found
        }
        space = line; interrupted = pending?.takeIf { it.id !in finishedIds }
    }
    val ui = meetingUi(state, micGranted(c), space, interrupted?.takeIf { !finishing }?.let { c.getString(R.string.lo_meeting_min_kept, (it.durationMs / 60_000).coerceAtLeast(1)) }, refusal)
    // The sheet that asks how many people spoke comes up once for every meeting that was just saved, and only while the STORED meeting is still waiting:
    // the id is remembered for the life of the process (not per screen), so reopening the screen after Later does not bring it back, so a sheet that was dealt with never comes back and never sends a second time.
    var sheetFor by remember { mutableStateOf<MeetingResult?>(null) }
    LaunchedEffect(state.meeting?.noteId, state.meeting?.status) {
        val done = state.meeting
        val id = done?.noteId ?: return@LaunchedEffect
        if (done.status != MeetingStatus.RECORDED || MeetingOffers.wasOffered(id)) return@LaunchedEffect
        val stored = withContext(Dispatchers.IO) { runCatching { MeetingRuntime.get(c).getMeeting(id, TranscriptRepository.get(c).policy().epoch)?.status }.getOrNull() }
        if (stored == MeetingStatus.RECORDED) { MeetingOffers.markOffered(id); sheetFor = done }
    }
    // The "Charging" notification opens this screen; the meeting it was about is named by the app's own setting, never by an intent extra.
    LaunchedEffect(Unit) {
        val prefs = c.appPrefs()
        val id = prefs.getString(MeetingPassWorker.PENDING_PREF, null) ?: return@LaunchedEffect
        prefs.edit().remove(MeetingPassWorker.PENDING_PREF).apply()
        if (NoteLabels.ID.matches(id)) navigate(Routes.meetingView(id))
    }
    sheetFor?.let { done ->
        FindSpeakersHost(c, done.noteId!!, done.durationMs, allowCharging = true, onStarted = { studio.dismissMeetingResult() }, onClose = { sheetFor = null })
    }
    MeetingContent(
        ui,
        onStart = {
            refusal = ""
            when (val result = studio.startMeeting()) { is MeetingStart.Refused -> refusal = result.message; MeetingStart.Started -> studio.dismissMeetingResult() }
        },
        onContinue = {
            refusal = ""
            val id = interrupted?.id?.takeIf { !finishing }
            if (id == null) refusal = MeetingCapture.CANNOT_CONTINUE
            else when (val result = studio.startMeeting(id)) { is MeetingStart.Refused -> refusal = result.message; MeetingStart.Started -> studio.dismissMeetingResult() }
        },
        onFinishInterrupted = {
            val id = interrupted?.id
            if (id != null && !finishing) {
                finishing = true
                // Reads and writes the recording and meeting stores, so it runs off the main thread.
                scope.launch {
                    val closed = try {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                MeetingSweep.finish(VoiceRecordingStore.get(c), MeetingRuntime.get(c), TranscriptRepository.get(c).policy().epoch, id, System.currentTimeMillis())
                            }.getOrDefault(false)
                        }
                    } finally { finishing = false }
                    if (closed) finishedIds += id
                    refusal = if (closed) "" else MeetingCapture.CANNOT_CONTINUE
                    interrupted = null
                }
            }
        },
        onPause = studio::pauseResume,
        onEnd = studio::stop,
        onAllowMicrophone = requestMic,
        onDone = { studio.dismissMeetingResult() },
        onOpenNotes = { navigate(Routes.HISTORY) },
        onOpenMeeting = { state.meeting?.noteId?.let { navigate(Routes.meetingView(it)) } },
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable internal fun MeetingContent(
    ui: MeetingUi,
    onStart: () -> Unit = {}, onContinue: () -> Unit = {}, onFinishInterrupted: () -> Unit = {},
    onPause: () -> Unit = {}, onEnd: () -> Unit = {}, onAllowMicrophone: () -> Unit = {}, onDone: () -> Unit = {}, onOpenNotes: () -> Unit = {},
    onOpenMeeting: () -> Unit = {},
) {
    val recording = ui.phase == StudioPhase.RECORDING
    // A finished meeting that is fully saved: its note is stored, its meeting details were written and it ended normally (RECORDED). The one main action is then Open meeting.
    // Only the intro and the button layout follow this flag. The headline still says "Meeting saved" for every finished result that has a note id, as it always did, because the audio is kept as a note in all of those.
    // Every other finished result keeps the intro, Start and Open Notes. Open meeting is removed from a refused or interrupted meeting and from a note whose meeting details were not written: an interrupted meeting is offered on this screen, and the others have no meeting to open.
    val saved = !recording && ui.finished?.let { it.noteId != null && it.detailsSaved && it.status == MeetingStatus.RECORDED } == true
    val c = androidx.compose.ui.platform.LocalContext.current
    NotesPage(lifts = true) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(
                when {
                    ui.saving -> stringResource(R.string.meeting_head_saving)
                    recording && ui.paused -> stringResource(R.string.meeting_head_paused)
                    recording -> stringResource(R.string.meeting_head_recording)
                    ui.finished != null && ui.finished.noteId != null -> stringResource(R.string.meeting_head_saved)
                    else -> stringResource(R.string.meeting_head_idle)
                },
                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("meeting-headline"),
            )
            // The intro explains what a meeting recording is. Once one is saved it is stale, so it goes.
            if (!recording && !saved) {
                Text(
                    stringResource(R.string.meeting_intro),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (recording) {
            Text(recordingTime(ui.elapsedMs), style = MaterialTheme.typography.displayMedium.tabular(), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("meeting-timer"))
            // A small level meter: a quiet one says the microphone hears nothing. Decorative, so a screen reader skips it.
            androidx.compose.material3.LinearProgressIndicator(
                progress = { ui.level.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(4.dp).testTag("meeting-level").clearAndSetSemantics {},
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                SecondaryButton(stringResource(if (ui.paused) R.string.bar_mic_action_resume else R.string.bar_mic_action_pause), onPause, Modifier.weight(1f).testTag("meeting-pause"), enabled = !ui.saving, icon = if (ui.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause)
                PrimaryButton(stringResource(R.string.recording_notify_action_end), onEnd, Modifier.weight(1f).testTag("meeting-end"), enabled = !ui.saving, icon = Icons.Rounded.Stop)
            }
            Text(stringResource(R.string.meeting_background_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            if (ui.spaceLine.isNotBlank()) Text(ui.spaceLine, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("meeting-space"))
            // After a save Start is a secondary button, so Open meeting is the only filled one. Same tag, same 48dp height, same place in the reading order.
            if (!ui.microphone) {
                if (saved) SecondaryButton(stringResource(R.string.vk_allow_mic), onAllowMicrophone, Modifier.fillMaxWidth().testTag("meeting-start"), icon = Icons.Rounded.Mic)
                else PrimaryButton(stringResource(R.string.vk_allow_mic), onAllowMicrophone, Modifier.fillMaxWidth().testTag("meeting-start"), icon = Icons.Rounded.Mic)
            } else if (saved) SecondaryButton(stringResource(R.string.share_sheet_start), onStart, Modifier.fillMaxWidth().testTag("meeting-start"), enabled = ui.phase == StudioPhase.IDLE, icon = Icons.Rounded.Mic)
            else PrimaryButton(stringResource(R.string.share_sheet_start), onStart, Modifier.fillMaxWidth().testTag("meeting-start"), enabled = ui.phase == StudioPhase.IDLE, icon = Icons.Rounded.Mic)
            if (ui.waiting.isNotBlank() && ui.microphone) {
                Text(userText(c, ui.waiting), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("meeting-waiting"))
            }
            ui.interrupted?.let { kept ->
                Column(Modifier.padding(top = Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    Text(stringResource(R.string.meeting_stopped_early, kept), style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("meeting-interrupted"))
                    // Wraps like the Open Notes and Done pair below: at the largest text size on a narrow phone "Finish" drops to a second line instead of breaking mid word.
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                        SecondaryButton(stringResource(R.string.meeting_recovery_continue), onContinue, Modifier.testTag("meeting-continue"), enabled = ui.phase == StudioPhase.IDLE && ui.microphone)
                        SecondaryButton(stringResource(R.string.meeting_recovery_finish), onFinishInterrupted, Modifier.testTag("meeting-finish"))
                    }
                }
            }
            if (ui.finished != null) {
                if (saved) {
                    PrimaryButton(stringResource(R.string.meeting_find_open), onOpenMeeting, Modifier.fillMaxWidth().testTag("meeting-open"))
                    SecondaryButton(stringResource(R.string.versions_done), onDone, Modifier.testTag("meeting-done"))
                } else androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    // The buttons that stay for every other finished result. They wrap onto a second line at large text, so "Done" never breaks mid word.
                    SecondaryButton(stringResource(R.string.meeting_open_notes), onOpenNotes, Modifier.testTag("meeting-notes"))
                    SecondaryButton(stringResource(R.string.versions_done), onDone, Modifier.testTag("meeting-done"))
                }
            }
        }
        if (ui.note.isNotBlank()) {
            Text(
                userText(c, ui.note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("meeting-note"),
            )
        }
    }
}

/**
 * The meetings whose End sheet was already shown, kept for the life of the process. The Meeting screen is recreated whenever the user leaves and
 * returns, so a per screen memory let the sheet reappear after Later. Ids only, nothing is stored.
 */
internal object MeetingOffers {
    private val offered = java.util.Collections.synchronizedSet(HashSet<String>())
    fun wasOffered(id: String): Boolean = id in offered
    fun markOffered(id: String) { offered += id }
    internal fun reset() = offered.clear()
}
