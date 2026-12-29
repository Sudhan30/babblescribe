@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.layout.FlowRow

import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.components.CardBody

import android.content.Context
import dev.sudharsana.babbleflow.ui.components.localizedContext
import android.content.SharedPreferences
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.sudharsana.babbleflow.ui.MicOrb
import dev.sudharsana.babbleflow.ui.MicOrbState
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.StatusKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.DocumentField
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NoteSwitchRow
import dev.sudharsana.babbleflow.ui.components.NotesPage
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.BadgeTone
import dev.sudharsana.babbleflow.ui.components.StatusBadge
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.components.StatusLine
import dev.sudharsana.babbleflow.ui.components.StatusSegment
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

/** M:SS, and H:MM:SS from one hour on (a meeting can run 4 hours, and "75:00" reads as a mistake). */
internal fun recordingTime(ms: Long): String =
    if (ms >= 3_600_000) "%d:%02d:%02d".format(ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60)
    else "%d:%02d".format(ms / 60000, (ms / 1000) % 60)

/**
 * The Recorder's status line: the name of the step the next take starts on and whether it is this phone, or null when nothing can be read. It reads
 * [SpeechFlows.choice] with [language] (the one the toggle shows) and [privateSession], the two inputs the route badge reads with, so the two agree
 * while the Private session switch is on (a step that sits out private sessions is passed over). When no step can run it names the first step of
 * the flow, as it always has, except for a private session: that reading names no service, because the first step may be one that sits out
 * private sessions. The Recorder then shows the words it has for nothing being ready: null gives "Choose a speech connection", and a first
 * step that is the phone (which never sits out a private session) gives a blank name with the phone route, "Choose an offline model".
 */
internal fun recorderStatusRoute(c: Context, language: String?, privateSession: Boolean): Pair<String, Boolean>? =
    runCatching { SpeechFlows.choice(c, language, privateSession) }.getOrNull()?.let { choice ->
        if (privateSession && choice.runs == null) return@let if (choice.first?.isPhone == true) "" to true else null
        val named = choice.runs ?: choice.first
        (choice.runsName.ifBlank { choice.firstName }) to (named?.isPhone == true)
    }

/** The one line that says what the recorder is doing. */
internal fun studioHeadline(c: Context, state: StudioState, microphone: Boolean): String = c.getString(when (state.phase) {
    StudioPhase.IDLE -> if (microphone) R.string.studio_head_ready_record else R.string.home_head_mic
    StudioPhase.RECORDING -> if (state.paused) R.string.studio_head_paused else R.string.studio_head_listening
    StudioPhase.PROCESSING -> when {
        state.stage == StudioStage.CLEANING && state.sections > 0 && state.section > 0 -> return c.getString(R.string.vk_polishing_progress, state.section, state.sections)
        state.stage == StudioStage.CLEANING -> R.string.vk_polishing
        state.chunks > 1 && state.chunk > 0 -> return c.getString(R.string.vk_transcribing_progress, state.chunk, state.chunks)
        else -> R.string.vk_transcribing
    }
    StudioPhase.READY -> R.string.studio_head_ready
    StudioPhase.ERROR -> R.string.studio_head_error
})

/**
 * The Recorder headline: the one stop a screen reader makes on it, and a polite live region when the phase changes (start, pause, processing,
 * done, failed). It stops being one while it shows a later step of the same phase, so a long take does not speak every step; touching it still
 * reads the step. An announcement sent outright would not do: TalkBack keeps those quiet while the microphone is recording. A live box around
 * the words repeated the phase at every step, and a second live node would be a second stop.
 */
@Composable
internal fun StudioHeadline(state: StudioState, microphone: Boolean, modifier: Modifier = Modifier) {
    val c = localizedContext()
    val words = studioHeadline(c, state, microphone)
    // The first words of this phase are spoken; what follows within it is a step counter.
    val spoken = remember(studioHeadline(c, state.copy(chunk = 0, section = 0), microphone)) { words }
    Text(
        words, modifier.testTag("studio-headline").then(if (words == spoken) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
        style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
    )
}

private fun resultLabel(c: Context, outcome: String): String = c.getString(when (outcome) {
    "cleaned" -> R.string.l10n_dr_st_polished_text
    "empty" -> R.string.l10n_dr_st_nothing_to_copy
    "partial" -> R.string.l10n_dr_st_partly_polished
    else -> R.string.meeting_view_transcript
})

@Composable internal fun StudioScreen(
    c: Context,
    prefs: SharedPreferences,
    history: TranscriptRepository,
    controller: StudioViewModel,
    microphone: Boolean,
    requestMic: () -> Unit,
    navigate: (String) -> Unit,
) {
    val state by controller.state.collectAsState()
    // Start, silence and done cues. The first composition has nothing to compare with, so opening the screen stays quiet.
    val view = LocalView.current
    var previousPhase by remember { mutableStateOf(state.phase) }
    LaunchedEffect(state.phase) {
        AppHaptics.cueFor(previousPhase, state)?.let { view.performHapticFeedback(it.constant) }
        previousPhase = state.phase
    }
    // The box owns the words, so typing never waits for the controller's state to come round. The controller holds a copy, which outlasts the screen (leaving it,
    // switching tabs, rotating). Another take, or a new text for this one, reads the copy again: words the controller did not keep leave the box with their take.
    var draft by remember(state.sessionId, state.text) { mutableStateOf(controller.state.value.let { it.draft ?: it.text?.text.orEmpty() }) }
    fun edit(words: String, typed: Boolean) { draft = words; controller.setDraft(state.sessionId, words, typed) }
    // Fixed words offered for the dictionary after an explicit save that changed the text (ADR-010 BW-007). Never in a private take.
    var offers by remember(state.sessionId) { mutableStateOf<List<CorrectionFinder.Correction>>(emptyList()) }
    var editing by remember { mutableStateOf(false) }
    // Each question is tied to the take it was asked for: it holds that take's session id, shows only while the screen still shows that take, and acts only if the
    // controller still holds it at the tap. A take started meanwhile (the keyboard, the floating mic) is never cancelled by an old answer.
    var askNew by remember { mutableStateOf<String?>(null) }
    var askClose by remember { mutableStateOf<String?>(null) }
    var askDiscard by remember { mutableStateOf<String?>(null) }
    var askCloseFailed by remember { mutableStateOf<String?>(null) }
    var askStop by remember { mutableStateOf<String?>(null) }
    val confirmNew = askNew != null && askNew == state.sessionId
    val confirmClose = askClose != null && askClose == state.sessionId
    val confirmDiscard = askDiscard != null && askDiscard == state.sessionId
    val confirmCloseFailed = askCloseFailed != null && askCloseFailed == state.sessionId
    val confirmStop = askStop != null && askStop == state.sessionId && state.phase == StudioPhase.PROCESSING
    LaunchedEffect(state.sessionId) { askNew = null; askClose = null; askDiscard = null; askCloseFailed = null; askStop = null }
    // The question ends with the run it was asked about: a Retry of the same take does not bring it back.
    LaunchedEffect(state.phase) { if (state.phase != StudioPhase.PROCESSING) askStop = null }
    fun stillAsked(asked: String?) = asked != null && controller.state.value.sessionId == asked
    // Keyed on the take, so a "Changes saved" line from one take never shows under the next.
    var resultMessage by remember(state.sessionId) { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    // Text a new recording would wipe: a private or unsaved result, or an edited draft.
    val unsavedText = closeResultAsks(state, draft)

    fun startFresh() {
        controller.cancel()
        controller.start()
        controller.lock()
    }

    fun newRecording() {
        if (unsavedText) askNew = state.sessionId else startFresh()
    }

    // Closing a failed take drops its recording when that recording is temporary (a private take, history off, a keyboard take) and still offers Retry:
    // the only copy of the audio. A recording kept in Notes, or a take with no Retry, closes at once.
    fun closeFailedTake() {
        if (controller.takeHeldFor(SURFACE_OVERLAY) == TakeHold.TEMPORARY_AUDIO) askCloseFailed = state.sessionId else controller.cancel()
    }

    // Stop transcription before there are words drops a temporary recording, the only copy of the audio: the same question as closing a failed take.
    fun stopTranscription() {
        if (controller.stopLosesAudio()) askStop = state.sessionId else controller.stopTranscription()
    }

    // Closing a result that cannot be saved clears the take (and with it the editor, which is keyed on the result's text). Always ask when words would go:
    // "delivered" flags do not prove a copy happened (a failed clipboard copy or an unchanged field clears them too).
    fun closeResult() {
        if (closeResultAsks(state, draft)) askClose = state.sessionId else controller.cancel()
    }

    // The take the export was started for. The file picker can outlast the take, and the export must not write, or report on, a different one.
    var exportFor by rememberSaveable { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val startedFor = exportFor
        if (uri != null && startedFor == controller.state.value.sessionId) {
            scope.launch {
                runCatching { c.contentResolver.openOutputStream(uri)!!.use { controller.exportText(it) } }
                    .onSuccess { if (startedFor == controller.state.value.sessionId) resultMessage = c.getString(R.string.l10n_dr_st_export_done) }
                    .onFailure { if (startedFor == controller.state.value.sessionId) resultMessage = c.getString(R.string.l10n_dr_st_export_failed) }
            }
        }
    }

    // The status line and the route badge below read the choice with the same two inputs, taken here once: the language the toggle shows and the
    // Private session switch. A flip of the toggle or of the switch reads again, so the name and the badge agree; every other screen describes an
    // ordinary dictation in the language used last.
    val shown = LanguageToggleRules.shown(state)
    // The header names the step the next take starts on: one function says it, the same name as the Home chip.
    val route = remember(state.phase, state.sessionId, state.privateSession, shown) { recorderStatusRoute(c, shown, state.privateSession) }
    val local = route?.second == true
    val model = route?.first?.ifBlank { null } ?: if (local) stringResource(R.string.l10n_st_choose_offline_model) else stringResource(R.string.l10n_st_choose_speech_connection)

    val landscape = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
    NotesPage(lifts = true) {
      RecorderPanes(landscape, left = {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            StudioHeadline(state, microphone)
            StatusLine(listOf(StatusSegment(model.substringBefore(" ("), { navigate(if (local) Routes.MODELS else Routes.SPEECH) })))
        }

        if (!microphone) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                PrimaryButton(stringResource(R.string.l10n_st_mic_allow), requestMic, Modifier.fillMaxWidth())
                TextAction({ c.openSystem(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) }) { Text(stringResource(R.string.l10n_st_mic_open_permissions)) }
            }
        }
      }, right = {
        if (state.phase != StudioPhase.READY) {
            // With the pair on, the badge follows the language the toggle shows (`shown`, above), so it is read again on a flip.
            // Null until the first read lands, so the badge row can hold its place from the first frame; the read itself stays off the main thread.
            // A take that failed is read again with each new line: the step it was on may be gone by then.
            val read by produceState<PreviewRead?>(null, state.sessionId, shown, state.privateSession, state.message.takeIf { state.phase == StudioPhase.ERROR }) { value = PreviewRead(withContext(Dispatchers.IO) { SpeechPreview.recorderRead(c, shown, state.privateSession) }) }
            val toggle = LanguageToggleRules.toggle(state, keyguardLocked = false)
            val missing by produceState(emptySet<String>(), state.pair, state.sessionId, state.phase) {
                value = state.pair?.let { withContext(Dispatchers.IO) { LanguageToggleRules.missing(c, it) } } ?: emptySet()
            }
            RecorderControl(
                state, microphone, preview = read?.preview, previewPending = read == null,
                toggle = toggle, missingLanguages = missing,
                onFlip = { controller.setLanguage(it) },
                onMarker = { navigate(Routes.models(it)) },
                onStart = { controller.start(); controller.lock() },
                onMeeting = { navigate(Routes.MEETING) },
                onStop = controller::stop,
                onPauseResume = controller::pauseResume,
                onDiscard = { askDiscard = state.sessionId },
                onCancel = ::stopTranscription,
                onCloseFailed = ::closeFailedTake,
                audioListed = controller.takeHeldFor(SURFACE_OVERLAY) != TakeHold.TEMPORARY_AUDIO,
                onRetry = { if (state.retry) controller.retry() else startFresh() },
                compact = landscape,
            )
            // The switch above is gone once recording starts, so a private take says so here, read only.
            if (state.privateResult && (state.phase == StudioPhase.RECORDING || state.phase == StudioPhase.PROCESSING)) {
                PrivateSessionChip()
            }
        }
      })

        if (state.phase == StudioPhase.IDLE) {
            Section(stringResource(R.string.l10n_st_this_recording), tone = SectionTone.CAPTURE, style = GroupStyle.Primary) {
                NoteSwitchRow(
                    stringResource(R.string.l10n_st_private_session), state.privateSession, controller::privateSession,
                    supporting = stringResource(R.string.l10n_st_private_session_hint), divider = false,
                )
            }
        }

        state.text?.let { output ->
            LaunchedEffect(state.sessionId, state.flowNotice) { if (state.flowNotice != null) controller.noticeShown(state.sessionId) }
            ResultBlock(
                c = c, prefs = prefs, controller = controller, state = state, output = output,
                microphone = microphone, draft = draft, onDraft = { edit(it, typed = false) }, onType = { edit(it, typed = true) }, editing = editing,
                resultMessage = resultMessage,
                offers = if (state.entryId != null) offers else emptyList(), onOffersDone = { offers = emptyList() },
                onSaveTranscript = {
                    val words = controller.state.value.draft ?: output.text
                    offers = if (typedSinceText(controller.state.value)) CorrectionOffers.forSave(output.text, words, state.privateResult, prefs, output.snippetsUsed, CorrectionOffers.expansions(c)) else emptyList()
                    controller.saveResult(words)
                },
                onSaveEdits = {
                    scope.launch {
                        editing = true
                        // The words as they are at the tap: what is typed while the save runs stays a draft.
                        val tapped = controller.state.value
                        val words = tapped.draft ?: tapped.text?.text.orEmpty()
                        runCatching {
                            // Leaving the screen or rotating cancels this scope. The save and what follows it are one step, or the saved words stay marked as unsaved.
                            withContext(NonCancellable) {
                                controller.saveStarted(tapped.sessionId, words)
                                // This note alone is read, so another note that cannot be read does not stop the save.
                                val existing = tapped.entryId?.let { history.entry(it) } ?: error("This note was removed from history")
                                check(history.update(existing.id, words, existing.title, existing.pinned, visit = "studio:${tapped.sessionId}", baseHash = tapped.draftBase ?: tapped.text?.text?.let(NoteLabels::hash)) != null)
                                // Show as spoken saves the words before expansion; that is not a fix of a misheard word.
                                offers = if (!typedSinceText(tapped) || words == tapped.text?.spoken) emptyList() else CorrectionOffers.forSave(tapped.text?.text.orEmpty(), words, tapped.privateResult, prefs, tapped.text?.snippetsUsed ?: 0, CorrectionOffers.expansions(c))
                                // A take that started meanwhile is not the one that was saved.
                                if (controller.state.value.sessionId == tapped.sessionId) controller.acceptEdits(words)
                                resultMessage = c.getString(R.string.l10n_dr_st_changes_saved)
                            }
                        }.onFailure {
                            resultMessage = if (it is VersionKeepException) userText(c, VersionKeepException.MESSAGE) else c.getString(R.string.l10n_dr_st_save_failed)
                        }
                        controller.saveEnded(tapped.sessionId)
                        editing = false
                    }
                },
                onExport = { exportFor = state.sessionId; export.launch("BabbleScribe-transcript.txt") },
                onNewRecording = ::newRecording,
                onClose = ::closeResult,
                navigate = navigate,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            if (prefs.getBoolean("save_history", true)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                    Text(stringResource(R.string.l10n_st_encrypted_on_phone), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LearnMoreSettings(stringResource(R.string.studio_private_temporary))
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                    Text(stringResource(R.string.l10n_st_history_paused), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LearnMoreSettings(stringResource(R.string.l10n_st_history_paused_body))
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Text(stringResource(R.string.l10n_st_recording_continues), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LearnMoreSettings(stringResource(R.string.l10n_st_recording_continues_body))
            }
        }
    }

    if (confirmDiscard) {
        AdaptiveAlertDialog(
            onDismissRequest = { askDiscard = null },
            title = { Text(stringResource(R.string.l10n_st_discard_title)) },
            text = { Text(stringResource(R.string.l10n_st_discard_body)) },
            confirmButton = { TextButton({ val asked = askDiscard; askDiscard = null; if (stillAsked(asked)) controller.cancel() }) { Text(stringResource(R.string.l10n_st_discard_confirm)) } },
            dismissButton = { TextButton({ askDiscard = null }) { Text(stringResource(R.string.l10n_st_keep_recording)) } }, protectTaps = true
        )
    }
    // One question before a take that is saved nowhere is thrown away: from Close result on a failed take, and from Stop transcription.
    if (confirmCloseFailed || confirmStop) {
        val keep = { askCloseFailed = null; askStop = null }
        AdaptiveAlertDialog(
            onDismissRequest = keep,
            title = { Text(stringResource(if (confirmStop) R.string.studio_stop_discard_title else R.string.studio_close_failed_title)) },
            text = { Text(stringResource(R.string.studio_close_failed_body)) },
            confirmButton = {
                TextButton({
                    val stopping = confirmStop
                    val asked = if (stopping) askStop else askCloseFailed
                    keep()
                    // A take that finished behind the question is not wiped.
                    if (stillAsked(asked) && (!stopping || controller.state.value.phase == StudioPhase.PROCESSING)) controller.cancel()
                }, Modifier.testTag("close-failed-confirm")) { Text(stringResource(if (confirmStop) R.string.l10n_st_discard_confirm else R.string.l10n_st_close_result)) }
            },
            dismissButton = { TextButton(keep, Modifier.testTag("close-failed-keep")) { Text(stringResource(if (confirmStop) R.string.studio_stop_discard_keep else R.string.studio_close_failed_keep)) } }, protectTaps = true
        )
    }
    if (confirmClose) {
        AdaptiveAlertDialog(
            onDismissRequest = { askClose = null },
            title = { Text(stringResource(R.string.l10n_st_close_unsaved_title)) },
            text = { Text(stringResource(R.string.l10n_st_close_unsaved_body)) },
            confirmButton = { TextButton({ val asked = askClose; askClose = null; if (stillAsked(asked)) controller.cancel() }, Modifier.testTag("close-result-confirm")) { Text(stringResource(R.string.l10n_st_close_result)) } },
            dismissButton = { TextButton({ askClose = null }, Modifier.testTag("close-result-keep")) { Text(stringResource(R.string.l10n_su_q_keep)) } }, protectTaps = true
        )
    }
    if (confirmNew) NewRecordingConfirm(onStart = { val asked = askNew; askNew = null; if (stillAsked(asked)) startFresh() }, onKeep = { askNew = null })
}

/**
 * The visible name of the Stop action under the orb while a take records. The orb already names itself to a screen reader ("Stop and transcribe"), so the label
 * is cleared of semantics and Stop is never read twice. When it is not shown the label keeps its room, drawn invisible and carrying only the tag
 * "stop-label-room" (a test finds the room by it and checks that it draws nothing), so the orb and the controls under it sit where they do while recording
 * and nothing jumps when the phase changes.
 */
@Composable private fun StopLabel(shown: Boolean) {
    Box(if (shown) Modifier.clearAndSetSemantics {} else Modifier.testTag("stop-label-room").alpha(0f).clearAndSetSemantics {}) {
        Text(
            stringResource(R.string.bar_mic_action_stop), if (shown) Modifier.testTag("stop-label") else Modifier,
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * One column in portrait. In landscape the title, status and messages sit on the left and the recorder control on the right, so the timer and the orb
 * stay in view above the bottom bar without scrolling. Only the containers differ: both sides draw the same content.
 */
@Composable internal fun ColumnScope.RecorderPanes(
    landscape: Boolean, left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit,
) {
    if (!landscape) {
        left()
        right()
        return
    }
    Row(Modifier.fillMaxWidth().testTag("recorder-panes"), horizontalArrangement = Arrangement.spacedBy(Spacing.gutter)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.section), content = left)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.section), content = right)
    }
}

@Composable private fun RowArrow() {
    Icon(
        Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Waveform, timer and the one large control. The control changes with the phase; nothing else moves. */
@Composable internal fun RecorderControl(
    state: StudioState,
    microphone: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onPauseResume: () -> Unit,
    onDiscard: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    /** Where this take goes, or null while unknown. Read only. */
    preview: SpeechPreview? = null,
    /** True while the read behind [preview] is still running: the badge row keeps its height (drawn invisible) so the controls below do not move when it lands. */
    previewPending: Boolean = false,
    /** The language toggle, or null while the language pair is not active. */
    toggle: ToggleUi? = null,
    missingLanguages: Set<String> = emptySet(),
    onFlip: (String) -> Unit = {},
    onMarker: (String) -> Unit = {},
    onMeeting: () -> Unit = {},
    /** Landscape: tighter gaps and a shorter waveform, so the timer and the orb fit above the bottom bar. */
    compact: Boolean = false,
    /** Close result on a failed take. The screen asks first when closing would drop audio that still offers Retry. */
    onCloseFailed: () -> Unit = onCancel,
    /** False while the Recorder holds the only copy of a failed take's audio: Notes does not list it. */
    audioListed: Boolean = true,
) {
    val c = androidx.compose.ui.platform.LocalContext.current
    var stepRevision by remember { mutableIntStateOf(0) }
    val level = remember { mutableFloatStateOf(0f) }
    SideEffect { level.floatValue = waveformLevel(state.phase, state.paused, state.level) }
    val readLevel = remember { { level.floatValue } }
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) Spacing.s8 else Spacing.s24),
    ) {
        if (toggle != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                LanguageToggle(toggle, missingLanguages, onPick = onFlip, onMarker = onMarker)
                if (toggle.flipNotice) FlipNotice(toggle.shown)
            }
        }
        if (preview != null || previewPending) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { RouteBadge(preview) }
        Waveform(readLevel, active = state.phase == StudioPhase.RECORDING || state.phase == StudioPhase.PROCESSING, Modifier.fillMaxWidth().height(if (compact) 40.dp else 64.dp))
        Text(
            recordingTime(state.durationMs), style = MaterialTheme.typography.displaySmall.tabular(),
            color = MaterialTheme.colorScheme.onSurface,
        )
        when (state.phase) {
            StudioPhase.IDLE -> {
                // Without the microphone, "Allow microphone" above is the one primary action: the orb is dimmed, cannot be tapped and says why,
                // and the line below points at the button instead of promising a start.
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
                MicOrb(
                    if (microphone) MicOrbState.READY else MicOrbState.BLOCKED, stringResource(R.string.l10n_st_orb_start),
                    stringResource(if (microphone) R.string.l10n_st_orb_ready else R.string.studio_orb_needs_mic), Modifier.testTag("record-button"), size = 96.dp,
                    onClick = if (microphone) onStart else null, enabled = microphone,
                )
                StopLabel(shown = false)
                }
                Text(stringResource(if (microphone) R.string.l10n_st_tap_to_start else R.string.studio_mic_blocked_line), Modifier.testTag("record-hint"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextAction(onMeeting, Modifier.testTag("studio-meeting")) { Text(stringResource(R.string.bar_mic_action_meeting)) }
            }
            StudioPhase.RECORDING -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
                MicOrb(
                    MicOrbState.LISTENING, stringResource(R.string.l10n_st_orb_stop), if (state.paused) stringResource(R.string.l10n_st_orb_paused) else stringResource(R.string.l10n_st_orb_recording), Modifier.testTag("stop-button"), size = 96.dp,
                    level = readLevel, onClick = onStop,
                )
                StopLabel(shown = true)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    TextAction(onPauseResume) { Text(if (state.paused) stringResource(R.string.l10n_st_resume_recording) else stringResource(R.string.l10n_st_pause_recording)) }
                    TextAction(onDiscard) { Text(stringResource(R.string.l10n_st_discard_recording)) }
                }
            }
            StudioPhase.PROCESSING -> {
                val fraction = when {
                    state.stage == StudioStage.CLEANING && state.sections > 0 -> state.section.toFloat() / state.sections
                    state.chunks > 0 -> state.chunk.toFloat() / state.chunks
                    else -> 0f
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
                MicOrb(
                    MicOrbState.PROCESSING, stringResource(R.string.lo_rec_transcribing), stringResource(R.string.bar_mic_state_working), Modifier.testTag("working-orb"), size = 96.dp,
                    progress = if (fraction > 0f) { { fraction.coerceIn(0f, 1f) } } else null, enabled = false,
                )
                StopLabel(shown = false)
                }
                state.loadingLanguage?.let { language ->
                    Text(
                        stringResource(R.string.speech_loading_language_model, TranscriptionLanguages.displayName(language)),
                        Modifier.testTag("lang-loading"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextAction(onCancel) { Text(stringResource(R.string.l10n_st_stop_transcription)) }
            }
            StudioPhase.ERROR -> {
                val speechRefused = remember(state.failure?.stepId, state.failure?.modelHint, stepRevision) {
                    if (state.failure?.modelHint == true) refusedModelAction(c, state.failure.stepId, Task.SPEECH) else null
                }
                var speechFixed by remember(state.phase, state.failure?.stepId, state.message) { mutableStateOf(false) }
                var pickingFor by remember { mutableStateOf<RefusedModelAction?>(null) }
                var fixFailed by remember(state.phase, state.failure?.stepId, state.message) { mutableStateOf(false) }
                if (speechRefused != null) {
                    Row(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.testTag("error-message"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
                        Text(stringResource(R.string.model_refused_notice, speechRefused.connection.name), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                } else if (state.message.isNotBlank()) Row(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.testTag("error-message"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
                    Text(userText(androidx.compose.ui.platform.LocalContext.current, state.message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                if (speechRefused != null && !speechFixed) {
                    val actionLabel = if (speechRefused.nextModel != null) stringResource(R.string.model_refused_use, friendlyModelName(speechRefused.nextModel))
                        else stringResource(R.string.rerun_choose_model)
                    SecondaryButton(
                        actionLabel,
                        {
                            if (speechRefused.nextModel != null) {
                                if (speechRefused.applyNext(c)) speechFixed = true else fixFailed = true
                                stepRevision++
                            } else {
                                pickingFor = speechRefused
                            }
                        },
                        Modifier.fillMaxWidth().testTag("refused-model-action"),
                    )
                }
                pickingFor?.let { action ->
                    ModelStepDialog(
                        c, action.connection, action.task, action.connection.name, action.step.model, action.step.language,
                        stringResource(R.string.l10n_set_save), browseOnOpen = true, onDismiss = { pickingFor = null },
                    ) { model, lang ->
                        if (action.apply(c, model, lang)) speechFixed = true else fixFailed = true
                        pickingFor = null
                        stepRevision++
                    }
                }
                if (fixFailed && !speechFixed) InlineStatus(stringResource(R.string.flowscr_err_save_step), kind = StatusKind.Problem)
                PrimaryButton(
                    stringResource(if (state.retry) R.string.l10n_dr_st_retry_transcription else R.string.l10n_dr_st_record_again), onRetry,
                    // A retry reuses the saved audio, so it needs no microphone; only recording again does.
                    Modifier.fillMaxWidth(), enabled = retryEnabled(state, microphone),
                )
                if (state.retry) {
                    Text(
                        stringResource(if (audioListed) R.string.studio_retry_reuses else R.string.studio_retry_same),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextAction(onCloseFailed, Modifier.testTag("close-failed")) { Text(stringResource(R.string.l10n_st_close_result)) }
            }
            StudioPhase.READY -> Unit
        }
        // While processing, the headline already says which part is running.
        // A finished meeting's notice belongs to the Meeting screen, not the Recorder.
        if (showsGenericMessage(state)) {
            Text(
                userText(androidx.compose.ui.platform.LocalContext.current, state.message), style = MaterialTheme.typography.bodyMedium,
                color = if (state.phase == StudioPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("studio-message"),
            )
        }
    }
}

/** Whether the difference between the take's text and the editor is the person's own typing, over that same text. */
private fun typedSinceText(state: StudioState): Boolean = !state.draftRewritten && (state.draftBase == null || state.draftBase == state.text?.text?.let(NoteLabels::hash))

/** Whether closing drops words nothing else holds: any unsaved result, or an edited draft. Never decided by a delivered flag. */
internal fun closeResultAsks(state: StudioState, draft: String): Boolean =
    state.text != null && (state.entryId == null || draft != state.text.text || state.draftDirty)

/** Whether a finished result offers Close result: one that cannot be saved, or a saved one with typed words to drop. Not while a save runs: entryId is still null then, and a cancel would raise the generation in the middle of it. */
internal fun showsCloseResult(state: StudioState): Boolean = state.phase == StudioPhase.READY && !state.saving && (state.entryId == null || state.draftDirty)

/** Retrying a failed take reuses its saved audio, so it needs no microphone; only recording again does. */
internal fun retryEnabled(state: StudioState, microphone: Boolean): Boolean = microphone || state.retry

internal fun isModelRefusedWarning(warning: String?): Boolean =
    warning == PolishNotices.MODEL_REFUSED || warning?.endsWith(": ${PolishNotices.MODEL_REFUSED}") == true

/** The plain message line under the controls. Not while processing or in error (they show their own), and not a finished meeting's notice. */
internal fun showsGenericMessage(state: StudioState): Boolean =
    state.message.isNotBlank() && state.phase != StudioPhase.PROCESSING && state.phase != StudioPhase.ERROR && state.meeting == null &&
        !(state.phase == StudioPhase.READY && isModelRefusedWarning(state.text?.warning) && !state.text?.polishRefusedStepId.isNullOrBlank())

/** Read only mark that this take is private: not saved to history or stats. Icon and words, never colour alone. */
@Composable internal fun PrivateSessionChip() {
    androidx.compose.material3.Surface(
        shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.testTag("private-chip"),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.studio_private_chip), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The words of the route badge. Only a connection outside your own network is "Cloud". */
@androidx.annotation.StringRes internal fun routeBadgeText(route: PreviewRoute): Int = when (route) {
    PreviewRoute.PHONE -> R.string.l10n_st_route_on_phone
    PreviewRoute.GPU_SERVER -> R.string.lo_use_paired_server
    PreviewRoute.OWN_NETWORK -> R.string.l10n_st_route_your_server
    PreviewRoute.CLOUD -> R.string.l10n_st_route_cloud
}

/** The result of the badge read: [preview] is null when no step can run, which draws no badge. A null [PreviewRead] means the read has not landed yet. */
internal data class PreviewRead(val preview: SpeechPreview?)

/**
 * Where this take goes: on this phone, on your own server or in the cloud. Icon and words, so it never relies on colour.
 * A null [preview] is the stand in held while the read runs: the same row, invisible, with no tag and nothing for the screen reader.
 */
@Composable private fun RouteBadge(preview: SpeechPreview?) {
    val text = stringResource(routeBadgeText(preview?.route ?: PreviewRoute.PHONE))
    val goesTo = stringResource(R.string.l10n_st_route_goes_to, text)
    val identity = if (preview != null) Modifier.testTag("route-badge") else Modifier.testTag("route-badge-room").alpha(0f)
    val semantics = if (preview != null) Modifier.semantics(mergeDescendants = true) { contentDescription = goesTo } else Modifier.clearAndSetSemantics {}
    StatusBadge(
        text, identity.then(semantics),
        when (preview?.route) { PreviewRoute.PHONE, null -> Icons.Rounded.PhoneAndroid; PreviewRoute.CLOUD -> Icons.Rounded.Cloud; else -> Icons.Rounded.Dns },
        BadgeTone.ACCENT,
    )
}

/** The level the waveform is fed: the live microphone level only while recording and not paused, else 0 so the bars settle to dots. */
internal fun waveformLevel(phase: StudioPhase, paused: Boolean, level: Float): Float = if (phase == StudioPhase.RECORDING && !paused) level else 0f

/**
 * A scrolling waveform of the last [LevelHistory.DEFAULT_CAPACITY] levels, newest on the right, faded at both edges. [level] is read
 * on a 20 Hz timer, never in composition. The timer runs only while [active], the app is started, and the history still has a tail.
 * Idle is a row of flat dots. With animations removed the bars still update but nothing eases.
 * [color] is the bar colour (the accent by default; the bottom bar passes the recording red). Feed [level] through [waveformLevel] so a paused take reads 0.
 */
@Composable internal fun Waveform(level: () -> Float, active: Boolean, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val history = remember { LevelHistory() }
    var frame by remember { mutableIntStateOf(0) }
    val readLevel by rememberUpdatedState(level)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(active, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!active && history.isSilent()) { history.clear(); frame++; return@repeatOnLifecycle }
            while (true) {
                history.push(if (active) readLevel() else 0f)
                frame++
                if (!active && history.isSilent()) break
                delay(LevelHistory.INTERVAL_MS)
            }
        }
    }
    val bar = color
    val dot = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    Canvas(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        frame // read here so only drawing is invalidated by a new frame
        val slots = history.capacity
        val slot = size.width / slots
        val barWidth = (slot * 0.55f).coerceAtMost(6.dp.toPx())
        val base = 6.dp.toPx()
        val empty = history.size == 0
        for (i in 0 until slots) {
            // The newest value sits in the last slot. Slots before the first stored value are flat dots.
            val index = i - (slots - history.size)
            val value = if (index >= 0) history[index] else 0f
            val h = if (value <= 0.02f) base else maxOf(base, size.height * value)
            drawRoundRect(
                if (empty || value <= 0.02f) dot else bar,
                topLeft = Offset(i * slot + (slot - barWidth) / 2, (size.height - h) / 2),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2, barWidth / 2),
            )
        }
        drawRect(
            Brush.horizontalGradient(0f to Color.Transparent, 0.15f to Color.Black, 0.85f to Color.Black, 1f to Color.Transparent),
            blendMode = BlendMode.DstIn,
        )
    }
}

/** The finished text as a document block, then Copy, Share and the quiet follow-up actions. */
@Composable private fun ResultBlock(
    c: Context,
    prefs: SharedPreferences,
    controller: StudioViewModel,
    state: StudioState,
    output: StudioText,
    microphone: Boolean,
    draft: String,
    onDraft: (String) -> Unit,
    /** Typing in the text box only; [onDraft] is every other way the text is replaced. */
    onType: (String) -> Unit,
    editing: Boolean,
    resultMessage: String,
    offers: List<CorrectionFinder.Correction>,
    onOffersDone: () -> Unit,
    onSaveTranscript: () -> Unit,
    onSaveEdits: () -> Unit,
    onExport: () -> Unit,
    onNewRecording: () -> Unit,
    onClose: () -> Unit,
    navigate: (String) -> Unit,
) {
    val ready = state.phase == StudioPhase.READY
    var showOriginal by remember { mutableStateOf(false) }
    val words = TranscriptWords.count(draft)
    Section(
        resultLabel(c, output.cleanupOutcome),
        action = {
            Text(
                wordsLabel(localizedContext(), words), style = MaterialTheme.typography.bodySmall.tabular(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        CardBody(spacing = Spacing.s16) {
            val polishRefusedTop = remember(output.warning, output.polishRefusedStepId) {
                if (isModelRefusedWarning(output.warning)) refusedModelAction(c, output.polishRefusedStepId, Task.POLISH) else null
            }
            if (ready && state.message == StudioController.RERUN_SAVED_MESSAGE && state.entryId != null) {
                // The whole line opens the note, where Versions lists the new text beside the old.
                Text(
                    userText(androidx.compose.ui.platform.LocalContext.current, state.message), Modifier.clickable(onClickLabel = androidx.compose.ui.res.stringResource(R.string.studio_see_versions)) { navigate(Routes.note(state.entryId)) }.testTag("rerun-saved"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (ready && state.message.isNotBlank() && polishRefusedTop == null) {
                Text(userText(androidx.compose.ui.platform.LocalContext.current, state.message), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.flowNotice?.let { dev.sudharsana.babbleflow.ui.components.InlineStatus(it.text()) }
            // The language the whole recording was read as (language toggle); null when the pair was not active for this take.
            state.takeLanguage?.let { language ->
                Text(
                    stringResource(R.string.lang_result_label, TranscriptionLanguages.displayName(language)), Modifier.testTag("lang-result"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (output.cleanupOutcome == "cleaned") {
                Text(stringResource(R.string.l10n_st_polished_original_kept), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // ADR-010 BW-006: say that a snippet was used and offer the words as spoken. A saved note goes back to them through an ordinary edit, so the expansion stays in Versions.
            val spoken = output.spoken
            if (output.snippetsUsed > 0 && spoken != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    Text(
                        pluralStringResource(R.plurals.l10n_st_snippets_used, output.snippetsUsed, output.snippetsUsed), Modifier.testTag("snippets-used"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (draft != spoken) {
                        TextAction({ onDraft(spoken); if (state.entryId != null) onSaveEdits() }, Modifier.testTag("show-as-spoken"), enabled = ready && !editing) { Text(stringResource(R.string.l10n_st_show_as_spoken)) }
                    }
                }
            }
            val yourWords = stringResource(R.string.l10n_st_your_words)
            Surface(
                Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, BabbleScribe.colors.hairline),
            ) {
                DocumentField(
                    draft, onType,
                    Modifier.padding(Spacing.s16).heightIn(min = 160.dp).testTag("result-text")
                        .semantics { contentDescription = yourWords },
                    enabled = ready,
                )
            }
            val hasOriginal = output.original != output.text &&
                (output.cleanupOutcome == "cleaned" || output.cleanupOutcome == "partial" || output.heard != null)
            if (hasOriginal) {
                TextAction({ showOriginal = !showOriginal }) {
                    Text(stringResource(if (showOriginal) R.string.note_hide_original else R.string.note_show_original))
                }
                if (showOriginal) {
                    Text(output.original, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                PrimaryButton(
                    stringResource(R.string.l10n_st_copy_text), { TranscriptActions.copy(c, draft) }, Modifier.weight(1f),
                    enabled = draft.isNotBlank(), icon = Icons.Rounded.ContentCopy,
                )
                SecondaryButton(
                    stringResource(R.string.l10n_st_share), { TranscriptActions.share(c, draft) }, Modifier.weight(1f),
                    enabled = draft.isNotBlank(), icon = Icons.Rounded.Share,
                )
            }
            if (state.entryId != null && draft != output.text) {
                SecondaryButton(
                    stringResource(R.string.l10n_st_save_changes), onSaveEdits, Modifier.fillMaxWidth(), enabled = draft.isNotBlank() && !editing,
                )
            }
            val canSave = state.entryId == null && !state.privateResult && prefs.getBoolean("save_history", true)
            if (canSave) {
                SecondaryButton(
                    stringResource(if (state.saving) R.string.note_saving else R.string.l10n_dr_st_save_as_note), onSaveTranscript,
                    Modifier.fillMaxWidth(), enabled = !state.saving,
                )
            }
            var polishRevision by remember { mutableIntStateOf(0) }
            val polishRefused = remember(output.warning, output.polishRefusedStepId, polishRevision) {
                if (isModelRefusedWarning(output.warning)) refusedModelAction(c, output.polishRefusedStepId, Task.POLISH) else null
            }
            if (polishRefused != null) {
                Text(stringResource(R.string.model_refused_notice, polishRefused.connection.name), Modifier.testTag("refused-polish-notice"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (!output.warning.isNullOrBlank()) {
                Text(userText(androidx.compose.ui.platform.LocalContext.current, output.warning), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (resultMessage.isNotBlank() && polishRefused == null) {
                Text(resultMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (offers.isNotEmpty()) CorrectionCard(offers, prefs, onOffersDone)
        }
    }

    if (ready) {
        TextTools(c, draft, onDraft, state.privateResult, output.original, source = state.source)
    }

    var polishStepRevision by remember { mutableIntStateOf(0) }
    var polishFixed by remember(output.original, output.warning, output.polishRefusedStepId) { mutableStateOf(false) }
    var pickingPolish by remember { mutableStateOf<RefusedModelAction?>(null) }
    var polishFixFailed by remember(output.original, output.warning, output.polishRefusedStepId) { mutableStateOf(false) }
    val polishAction = remember(output.warning, output.polishRefusedStepId, polishStepRevision) {
        if (isModelRefusedWarning(output.warning)) refusedModelAction(c, output.polishRefusedStepId, Task.POLISH) else null
    }
    pickingPolish?.let { action ->
        ModelStepDialog(
            c, action.connection, Task.POLISH, action.connection.name, action.step.model, null,
            stringResource(R.string.l10n_set_save), browseOnOpen = true, onDismiss = { pickingPolish = null },
        ) { model, _ ->
            if (action.apply(c, model, null)) polishFixed = true else polishFixFailed = true
            pickingPolish = null
            polishStepRevision++
        }
    }
    Section(stringResource(R.string.l10n_st_more), style = GroupStyle.Primary) {
        ListRow(
            stringResource(R.string.l10n_st_export_full_text), leadingIcon = Icons.Rounded.Download, onClick = onExport.takeIf { ready },
            divider = true,
        )
        if (polishAction != null && !polishFixed && ready) {
            val actionLabel = if (polishAction.nextModel != null) stringResource(R.string.model_refused_use, friendlyModelName(polishAction.nextModel))
                else stringResource(R.string.rerun_choose_model)
            ListRow(
                actionLabel, Modifier.testTag("refused-polish-action"), leadingIcon = Icons.Rounded.Refresh,
                onClick = {
                    if (polishAction.nextModel != null) {
                        if (polishAction.applyNext(c)) polishFixed = true else polishFixFailed = true
                        polishStepRevision++
                    } else {
                        pickingPolish = polishAction
                    }
                },
            )
        }
        if (polishFixFailed && !polishFixed && ready) InlineStatus(stringResource(R.string.flowscr_err_save_step), kind = StatusKind.Problem)
        if (state.cleanupRetry && ready) {
            ListRow(stringResource(R.string.l10n_st_retry_polishing), leadingIcon = Icons.Rounded.Refresh, onClick = controller::retryCleanup)
        }
        // The notice above points at "Settings › Polishing style"; this row is that place.
        if (state.text?.editStyleHint == true && ready) {
            ListRow(stringResource(R.string.l10n_st_edit_polish_style), Modifier.testTag("edit-style"), onClick = { navigate(Routes.POLISHING) }, trailing = { RowArrow() })
        }
        if (ready) {
            ListRow(
                stringResource(R.string.l10n_st_new_recording), leadingIcon = Icons.Rounded.Mic,
                onClick = onNewRecording.takeIf { microphone }, divider = true,
            )
            // A result that cannot be saved (a private take, or history off) would otherwise block the floating mic and the voice keyboard until a new recording is discarded.
            // Not while a save runs: entryId is still null then, and a cancel would raise the generation in the middle of it.
            if (showsCloseResult(state)) {
                ListRow(
                    stringResource(R.string.l10n_st_close_result), Modifier.testTag("close-result"), onClick = onClose,
                    divider = false,
                )
            }
        }
            if (state.entryId != null) {
                ListRow(
                    stringResource(R.string.l10n_st_open_saved_notes), onClick = { navigate("history") }, divider = false,
                    trailing = { RowArrow() },
                )
            }
        }
    }

/** Dialog shown when the floating mic or voice keyboard opens the app for a refused-model step (ADR-0017 section 5). */
@Composable internal fun RefusedModelDialog(
    c: Context,
    action: RefusedModelAction,
    onDismiss: () -> Unit,
    onUpdated: () -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (picking) {
        ModelStepDialog(
            c, action.connection, action.task, action.connection.name, action.step.model,
            if (action.task == Task.SPEECH) action.step.language else null,
            stringResource(R.string.l10n_set_save), browseOnOpen = true, onDismiss = onDismiss,
        ) { model, lang ->
            if (action.apply(c, model, lang)) onUpdated() else { failed = true; picking = false }
        }
        return
    }
    val actionLabel = if (action.nextModel != null) stringResource(R.string.model_refused_use, friendlyModelName(action.nextModel))
        else stringResource(R.string.rerun_choose_model)
    EditorialDialog(
        action.connection.name,
        onDismiss = onDismiss,
        confirmText = actionLabel,
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            if (action.nextModel != null) {
                if (action.applyNext(c)) onUpdated() else failed = true
            } else {
                picking = true
            }
        },
        modifier = Modifier.testTag("refused-model-dialog"),
    ) {
        DialogText(stringResource(R.string.model_refused_notice, action.connection.name))
        if (failed) InlineStatus(stringResource(R.string.flowscr_err_save_step), kind = StatusKind.Problem)
    }
}
