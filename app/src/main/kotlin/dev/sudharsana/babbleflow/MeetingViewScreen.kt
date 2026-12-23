package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.topBarLift
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.heading
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.DockItem
import dev.sudharsana.babbleflow.ui.components.DockRows
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One line of the read only transcript: when, who, what. */
internal class MeetingLine(val clock: String, val key: String, val text: String)

/** One row of the speaker list: the effective key (after merges), talk time and its share. */
internal class MeetingSpeakerRow(val key: String, val talkMs: Long, val percent: Int)

/**
 * What the Meeting view shows for a pass (ADR-011 section 4, read only here; renaming, merging and moving are M8). The user's edits are applied when the
 * view renders: a `move` changes a line's speaker, a `merge` joins two speakers, and a name replaces the letter. With no edits it is the pass as built. Pure.
 */
internal object MeetingViewModel {
    fun effectiveKey(pass: SpeakerPass, index: Int): String {
        val moved = pass.moves.lastOrNull { it.index == index }?.key ?: pass.segments[index].key
        return pass.merges[moved] ?: moved
    }

    fun lines(pass: SpeakerPass): List<MeetingLine> =
        pass.segments.mapIndexed { i, s -> MeetingLine(MeetingNoteText.clock(s.startMs), effectiveKey(pass, i), s.text) }

    /**
     * The whole transcript as text for Copy and Share: one paragraph per line, "Name · 00:00:05" and then the words, with the user's moves, merges and names applied.
     * [label] turns an effective key into the name shown on screen.
     */
    fun text(pass: SpeakerPass, label: (String) -> String): String =
        lines(pass).joinToString("\n\n") { "${label(it.key)} · ${it.clock}\n${it.text}" }

    /** Talk time per speaker, merged speakers summed, biggest first. The share is of all talk time and the shares add to at most 100. */
    fun speakers(pass: SpeakerPass): List<MeetingSpeakerRow> {
        val total = pass.speakers.sumOf { it.talkMs }.coerceAtLeast(1L)
        val summed = LinkedHashMap<String, Long>()
        for (s in pass.speakers) { val key = pass.merges[s.key] ?: s.key; summed[key] = (summed[key] ?: 0L) + s.talkMs }
        return summed.map { (key, ms) -> MeetingSpeakerRow(key, ms, (ms * 100 / total).toInt()) }.sortedWith(compareByDescending<MeetingSpeakerRow> { it.talkMs }.thenBy { it.key })
    }

    /** The name the user gave [key] in this pass, or null. */
    fun name(record: MeetingRecord?, pass: SpeakerPass, key: String): String? = record?.names?.get(pass.id)?.get(key)

    /** The pass the view shows: the one made for the note's active version, else the newest. */
    fun shown(passes: List<SpeakerPass>, activeVersionId: String?): SpeakerPass? =
        passes.lastOrNull { activeVersionId != null && it.versionId == activeVersionId } ?: passes.maxByOrNull { it.createdAt }

    /** The pass's lines as segments, moves and merges applied: what the note text of this pass is built from. */
    fun noteSegments(pass: SpeakerPass): List<SpeakerSegment> = lines(pass).mapIndexed { i, line -> pass.segments[i].copy(key = line.key) }

    /** The label the note text uses for a speaker: the stored name, else the default. */
    fun noteLabel(record: MeetingRecord?, pass: SpeakerPass): (String) -> String = { name(record, pass, it) ?: MeetingNoteText.DEFAULT_LABEL(it) }

    /** True when the note is too small for every turn of the pass: it was cut at a paragraph. */
    fun noteCut(record: MeetingRecord?, pass: SpeakerPass): Boolean = noteSegments(pass).let { MeetingNoteText.kept(it, noteLabel(record, pass)) < it.size }

    /** True when [text] is the pass's own note text, with the stored names or the default labels. */
    fun isPassText(record: MeetingRecord?, pass: SpeakerPass, text: String): Boolean = noteSegments(pass).let {
        text == MeetingNoteText.build(it, noteLabel(record, pass)) || text == MeetingNoteText.build(it)
    }

    /**
     * True when the note was edited, polished or switched to another version after the speakers were labelled: it uses a version that belongs to no
     * pass, or its text is not the pass's own. The text is read too because an edit soon after a rename updates the same version in place, and a first
     * pass names no version (its note had none yet, and the first edit made one).
     */
    fun editedSince(passes: List<SpeakerPass>, activeVersionId: String?, noteText: String, record: MeetingRecord? = null): Boolean {
        if (activeVersionId == null) return false
        val pass = shown(passes, activeVersionId) ?: return false
        if (pass.versionId != null && passes.none { it.versionId == activeVersionId }) return true
        return !isPassText(record, pass, noteText)
    }
}

/** Everything the view reads for one meeting. */
internal class MeetingViewData(
    val record: MeetingRecord?, val recording: VoiceRecording?, val entry: TranscriptEntry?, val passes: List<SpeakerPass>,
    /** The plain transcript was cut to fit the note, and the recording's stored parts still hold all of it. */
    val plainCut: Boolean = false,
    /** This is the interrupted meeting the Meeting screen offers to continue. */
    val continuable: Boolean = false,
) {
    val pass: SpeakerPass? get() = MeetingViewModel.shown(passes, entry?.activeVersionId)
    /** The note moved on after the speakers were labelled: the speaker turns stay, a banner says so, and Copy and Share use the note's own text. */
    val edited: Boolean = entry != null && MeetingViewModel.editedSince(passes, entry.activeVersionId, entry.text, record)
    /** The recognised words of a plain note fill it, so it was most likely cut, whether or not the parts to prove and export that are still here. */
    val plainFull: Boolean = entry != null && entry.speechMode != "meeting_speakers" && entry.original.length >= MeetingNoteText.MAX - 1
    /** The speaker note was cut to fit: it holds only the first turns. A plain note says so through [plainCut]. */
    val speakerCut: Boolean = entry?.speechMode == "meeting_speakers" && pass?.let { MeetingViewModel.noteCut(record, it) } == true
}

/**
 * Whether the plain transcript in the recording's stored parts is longer than a note can hold, joined as the pass joins it. The parts must start with
 * the note's recognised words, so parts another pass wrote over since are never offered as the full transcript. The note's own length says nothing:
 * the cut can be one short at a surrogate pair, and an edit changes it.
 */
internal fun plainNoteCut(recordings: VoiceRecordingStore, recording: VoiceRecording, entry: TranscriptEntry): Boolean {
    val parts = (0 until recording.transcriptChunks).map { recordings.text(recording.id, it) }
    fun joined(text: (StudioText) -> String) = parts.map { text(it).trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    val original = joined { it.original }
    return entry.original.isNotEmpty() && original.startsWith(entry.original) && maxOf(original.length, joined { it.text }.length) > MeetingNoteText.MAX
}

internal suspend fun loadMeetingView(c: Context, noteId: String): MeetingViewData = withContext(Dispatchers.IO) {
    val repo = TranscriptRepository.get(c)
    val epoch = repo.policy().epoch
    val meetings = MeetingRuntime.get(c)
    val recordings = VoiceRecordingStore.get(c)
    val record = runCatching { meetings.getMeeting(noteId, epoch) }.getOrNull()
    val recording = runCatching { recordings.get(noteId) }.getOrNull()
    val entry = runCatching { repo.entry(noteId) }.getOrNull()
    MeetingViewData(
        record, recording, entry,
        passes = runCatching { meetings.listPasses(noteId, epoch) }.getOrDefault(emptyList()),
        // Only a finished meeting reads every part, so a running pass does not decrypt them on each step.
        plainCut = record?.status == MeetingStatus.READY && recording != null && entry != null && entry.speechMode != "meeting_speakers" &&
            // A later pass that did not finish may have written over some of them; `speakers` is the one step that writes none.
            (record.pending == null || record.pending.step == "speakers") &&
            runCatching { plainNoteCut(recordings, recording, entry) }.getOrDefault(false),
        continuable = record?.status == MeetingStatus.INTERRUPTED && runCatching { MeetingSweep.pending(recordings, meetings, epoch)?.id == noteId }.getOrDefault(false),
    )
}

/** What the End sheet needs. A plain value so the sheet can be tested without flows. */
internal data class FindSheetUi(
    val line: String, val packReady: Boolean, val hasSpeakerStep: Boolean, val chargingOffer: Boolean, val queued: Boolean = false, val note: String = "",
    /** The speaker pack's download as the downloader reports it, or null when none is known. Shown in place of the Download button while it runs or after it failed. */
    val pack: DownloadState? = null,
    /** A new pass would write over the only full copy of a plain transcript the note could not hold. */
    val replacesFull: Boolean = false,
)

/** The End sheet's data from the plan and the live flags. The charging offer needs a slow pass on a phone that is not charging. */
internal fun findSheetUi(view: PassPlanView, allowCharging: Boolean, charging: Boolean, queued: Boolean, note: String, pack: DownloadState? = null, replacesFull: Boolean = false) =
    FindSheetUi(view.shownLine, view.packReady, view.hasSpeakerStep, chargingOffer = allowCharging && view.phoneMs > MeetingEstimate.CHARGING_OFFER_MS && !charging, queued = queued, note = note, pack = pack, replacesFull = replacesFull)

/** Whether the speaker pack is being fetched or installed right now. */
internal fun packBusy(pack: DownloadState?): Boolean = pack is DownloadState.Downloading || pack is DownloadState.Extracting || pack is DownloadState.Paused

/** Whether the confirm sheet may show its send button. A speakers button that can only fail is replaced by a note. */
internal fun confirmCanSend(kind: ConfirmKind, hasSpeakerStep: Boolean): Boolean = kind == ConfirmKind.PLAIN || hasSpeakerStep

/**
 * The small sheet after End (ADR-011 section 3): "How many people spoke?", the line that names where the audio goes, and "When charging" when the
 * phone is slow and not charging. A tap on a chip starts the pass at once. Dismissing it (Back, a tap outside, a swipe) or tapping Later only closes it and starts nothing (amended 2026-11-23).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable internal fun FindSpeakersSheet(
    ui: FindSheetUi, onStart: (Int?) -> Unit, onWhenCharging: () -> Unit, onGetPack: () -> Unit, onPlain: () -> Unit, onDismiss: () -> Unit,
) {
    AppSheet(onDismiss, Modifier.testTag("find-sheet"), title = stringResource(R.string.meeting_find_title)) {
        if (ui.replacesFull) Text(stringResource(R.string.meeting_find_replaces_full), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("find-replaces-full"))
        if (ui.hasSpeakerStep) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                SecondaryButton(stringResource(R.string.meeting_find_not_sure), { onStart(null) }, Modifier.testTag("find-chip-0"))
                for (n in 2..5) SecondaryButton(n.toString(), { onStart(n) }, Modifier.testTag("find-chip-$n"))
                SecondaryButton(stringResource(R.string.meeting_find_six_plus), { onStart(null) }, Modifier.testTag("find-chip-6"))
            }
        } else if (!ui.packReady) {
            if (packBusy(ui.pack)) {
                val percent = (ui.pack as? DownloadState.Downloading)?.progress
                Column(Modifier.fillMaxWidth().testTag("find-pack-progress"), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    Text(
                        when (ui.pack) {
                            is DownloadState.Paused -> stringResource(R.string.phone_model_paused)
                            is DownloadState.Extracting -> stringResource(R.string.meeting_find_pack_installing)
                            else -> stringResource(R.string.meeting_find_pack_downloading, ((percent ?: 0f) * 100).toInt())
                        },
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (percent != null && percent > 0f) LinearProgressIndicator(progress = { percent }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            } else {
                if (ui.pack is DownloadState.Error) Text(stringResource(R.string.meeting_find_pack_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("find-pack-error"))
                PrimaryButton(stringResource(R.string.meeting_find_get_pack), onGetPack, Modifier.fillMaxWidth().testTag("find-get-pack"))
            }
        }
        Text(ui.line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("find-line"))
        if (ui.hasSpeakerStep && ui.chargingOffer && !ui.queued) SecondaryButton(stringResource(R.string.meeting_find_when_charging), onWhenCharging, Modifier.fillMaxWidth().testTag("find-charging"))
        if (ui.queued) Text(stringResource(R.string.meeting_find_queued), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("find-queued"))
        if (!ui.hasSpeakerStep) SecondaryButton(stringResource(R.string.meeting_find_plain), onPlain, Modifier.fillMaxWidth().testTag("find-plain"))
        if (ui.note.isNotBlank()) Text(ui.note, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("find-note"))
        SecondaryButton(stringResource(R.string.meeting_find_later), onDismiss, Modifier.fillMaxWidth().testTag("find-later"))
    }
}

/** What the view offers, from the stored meeting and whether a pass is running now. */
internal enum class ViewMode { WORKING, FINISH, CONFIRM, FIND, FAILED, READY, INTERRUPTED, RECORDING, GONE }

internal fun viewMode(record: MeetingRecord?, recording: VoiceRecording?, running: Boolean): ViewMode = when {
    record == null || recording == null -> ViewMode.GONE
    running -> ViewMode.WORKING
    record.status == MeetingStatus.FINDING -> if (record.pending?.maybeBilled == true) ViewMode.CONFIRM else ViewMode.FINISH
    record.status == MeetingStatus.RECORDED -> ViewMode.FIND
    record.status == MeetingStatus.FAILED -> ViewMode.FAILED
    record.status == MeetingStatus.READY -> ViewMode.READY
    record.status == MeetingStatus.INTERRUPTED -> ViewMode.INTERRUPTED
    record.status == MeetingStatus.RECORDING -> ViewMode.RECORDING
    else -> ViewMode.GONE
}

/**
 * The read only Meeting view (ADR-011 sections 3 and 4): the state of the pass, talk time per speaker, and the transcript with times. Every start of a
 * pass here comes from a tap on a visible screen.
 */
/** What the user is confirming from the view: every one of them shows the line for the flow as it is now before anything is sent. */
internal enum class ConfirmKind { FINISH, RETRY, PLAIN }

/** Starts a pass and watches what the runtime says about it, so a refusal or a changed flow is shown instead of lost. */
internal class PassStarter(val c: Context, val noteId: String) {
    var note by mutableStateOf("")
    var starting by mutableStateOf(false)
    fun start(request: PassRequest, plain: Boolean = false) { note = MeetingPassRuntime.start(c, request, plain).orEmpty(); starting = note.isEmpty() }
}

/** The sentence for a pass that ended without sending, or null when it did run. */
internal fun notRunMessage(result: PassResult?): String? = when (result) {
    PassResult.FlowChanged -> MeetingPassRuntime.FLOW_CHANGED
    PassResult.NeedsConfirm -> MeetingPassRuntime.NEEDS_CONFIRM
    is PassResult.Refused -> result.message
    else -> null
}

/** [onStarted] runs once the pass is really under way; [onChanged] when it was refused so the sheet should read its line again. */
@Composable internal fun rememberPassStarter(c: Context, noteId: String, onStarted: () -> Unit, onChanged: () -> Unit): PassStarter {
    val run by MeetingPassRuntime.state.collectAsState()
    val starter = remember(noteId) { PassStarter(c, noteId) }
    LaunchedEffect(run, starter.starting) {
        if (!starter.starting || run.noteId != noteId) return@LaunchedEffect
        val message = notRunMessage(run.result)
        when {
            message != null -> { starter.note = userText(c, message); starter.starting = false; MeetingPassRuntime.acknowledge(); onChanged() }
            run.result != null || (run.progress != null && run.progress?.stage != PassStage.STARTING) -> { starter.starting = false; onStarted() }
        }
    }
    return starter
}

/**
 * The read only Meeting view (ADR-011 sections 3 and 4): the state of the pass, talk time per speaker, and the transcript with times. Every start of a
 * pass here comes from a tap on a visible screen, after the line that names where the audio goes.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable internal fun MeetingViewScreen(
    c: Context, noteId: String, load: suspend (Context, String) -> MeetingViewData = ::loadMeetingView,
    /** The back arrow of this page's own top bar and what a screen reader says it does; no arrow when [onBack] is null. */
    onBack: (() -> Unit)? = null, backDescription: String? = null,
    navigate: (String) -> Unit,
) {
    val run by MeetingPassRuntime.state.collectAsState()
    var data by remember(noteId) { mutableStateOf<MeetingViewData?>(null) }
    var sheet by remember(noteId) { mutableStateOf(false) }
    var confirm by remember(noteId) { mutableStateOf<ConfirmKind?>(null) }
    var deleting by remember(noteId) { mutableStateOf(false) }
    // The speaker being renamed, and a counter that reloads the view after a rename (a rename that leaves the note's text as it was moves nothing else).
    var renaming by remember(noteId) { mutableStateOf<String?>(null) }
    var reloads by remember(noteId) { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    var finishing by remember(noteId) { mutableStateOf(false) }
    // The export the recording's own page offers, for a plain transcript the note could not hold. Registered before the early return below, so a
    // result that comes back to a recreated screen is not lost.
    val exportText = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val done = runCatching { withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(uri)!!.use { VoiceRecordingStore.get(c).exportText(noteId, it) } } }.isSuccess
            c.notice(c.getString(if (done) R.string.notes_audio_transcript_exported else R.string.recordings_action_failed))
        }
    }
    val running = run.running && run.noteId == noteId
    // Edits, polishing, version switches and deletes made in Open as note move this counter, so Back shows the note as it is now.
    val revision by remember(c) { TranscriptRepository.get(c).changes }.collectAsState()
    var hadNote by remember(noteId) { mutableStateOf(false) }
    var left by remember(noteId) { mutableStateOf(false) }
    val leave = { if (!left) { left = true; navigate(Routes.HISTORY) } }
    LaunchedEffect(noteId, run.running, run.result, revision, reloads) {
        val loaded = load(c, noteId)
        // A note that was there and is not any more was deleted: leave instead of showing live buttons for nothing.
        if (loaded.entry != null) hadNote = true else if (hadNote) { leave(); return@LaunchedEffect }
        data = loaded
    }
    val view = data ?: run {
        // Until the first read lands there is nothing to show: a bar says the screen is working, where an empty page looks broken.
        MeetingViewFrame(onBack, backDescription, onDelete = null, actions = null) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter, vertical = Spacing.s16).testTag("meeting-view-loading"), color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline)
        }
        return
    }
    val mode = viewMode(view.record, view.recording, running)
    val minutes = ((view.recording?.durationMs ?: 0) / 60_000).toInt().coerceAtLeast(1)
    // The step that may already have charged: named with its estimate, so a retry is the user's informed tap. Read off the main thread.
    val maybeCharged = view.record?.pending?.maybeBilled == true && mode != ViewMode.WORKING
    val billed by produceState<Pair<String, Long?>?>(null, noteId, maybeCharged) {
        value = if (maybeCharged) withContext(Dispatchers.IO) { MeetingPassPlanner.billedStep(c, view.recording?.durationMs ?: 0, MeetingPassPlanner.languageOf(c, noteId)) } else null
    }
    val provider = billed?.first ?: stringResource(R.string.meeting_view_provider_unknown)
    val charged = billed?.second?.let { stringResource(R.string.meeting_view_charged_cost, provider, UsageFormat().usd(it)) } ?: stringResource(R.string.meeting_view_charged, provider)
    val listState = rememberLazyListState()
    // A meeting that has a note always shows it. After a pass that did not finish it is the note's own words that are shown, copied and shared:
    // a pass may have been written before its note was.
    val unfinished = mode == ViewMode.FINISH || mode == ViewMode.CONFIRM || mode == ViewMode.FAILED
    val showNote = view.entry != null && (mode == ViewMode.READY || unfinished)
    // Copy, Share and Open as note sit in a bottom bar like the note page's, once the transcript exists.
    val dockActions = if (showNote && view.entry != null) {
        val shownPass = view.pass?.takeIf { !unfinished }
        val text = shownPass?.takeIf { !view.edited }?.let { p -> MeetingViewModel.text(p) { key -> MeetingViewModel.name(view.record, p, key) ?: defaultLabel(c, key) } } ?: view.entry.text
        val title = view.entry.displayTitle.takeIf { view.entry.title.isNotBlank() }
        listOf(
            DockItem(Icons.Rounded.ContentCopy, stringResource(R.string.note_copy), { TranscriptActions.copy(c, text) }, "meeting-view-copy", enabled = text.isNotBlank()),
            DockItem(Icons.Rounded.Share, stringResource(R.string.note_share), { TranscriptActions.share(c, text, subject = title) }, "meeting-view-share", enabled = text.isNotBlank()),
            DockItem(Icons.Rounded.EditNote, stringResource(R.string.meeting_view_open_note), { navigate(Routes.meetingNote(noteId)) }, "meeting-view-open-note"),
        )
    } else null
    val canDelete = mode != ViewMode.RECORDING && (view.entry != null || view.record != null || view.recording != null)
    MeetingViewFrame(onBack, backDescription, onDelete = if (canDelete) ({ deleting = true }) else null, actions = dockActions) {
    LazyColumn(Modifier.topBarLift(listState).fillMaxSize().testTag("meeting-view"), state = listState, contentPadding = PaddingValues(start = Spacing.gutter, end = Spacing.gutter, top = Spacing.s16, bottom = Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
        item {
            Text(view.entry?.displayTitle?.takeIf { view.entry.title.isNotBlank() } ?: stringResource(R.string.meeting_view_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() }.testTag("meeting-view-title"))
        }
        item {
            val status = when (mode) {
                ViewMode.GONE -> stringResource(R.string.meeting_view_gone)
                ViewMode.RECORDING -> stringResource(R.string.meeting_head_recording)
                ViewMode.WORKING -> MeetingPassText.progress(c, run.progress)
                ViewMode.FAILED -> stringResource(R.string.meeting_view_status_failed)
                ViewMode.INTERRUPTED -> stringResource(R.string.meeting_stopped_early, stringResource(R.string.lo_meeting_min_kept, minutes))
                else -> stringResource(R.string.meeting_view_status_recorded, minutes)
            }
            Text(status, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("meeting-view-status"))
        }
        view.record?.pending?.failure?.takeIf { mode == ViewMode.FAILED || mode == ViewMode.READY || mode == ViewMode.FINISH || mode == ViewMode.CONFIRM }?.let { why ->
            item { Text(userText(c, why), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("meeting-view-reason")) }
        }
        if (maybeCharged) item {
            Text(charged, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("meeting-view-charged"))
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                when (mode) {
                    ViewMode.WORKING -> SecondaryButton(stringResource(R.string.meeting_find_cancel), { MeetingPassRuntime.cancel() }, Modifier.fillMaxWidth().testTag("meeting-view-cancel"))
                    ViewMode.FINISH -> PrimaryButton(stringResource(R.string.meeting_find_finish), { confirm = if (view.record?.pending?.step == "plain") ConfirmKind.PLAIN else ConfirmKind.FINISH }, Modifier.fillMaxWidth().testTag("meeting-view-finish"))
                    ViewMode.CONFIRM -> PrimaryButton(stringResource(R.string.meeting_find_retry, provider), { confirm = if (view.record?.pending?.step == "plain") ConfirmKind.PLAIN else ConfirmKind.RETRY }, Modifier.fillMaxWidth().testTag("meeting-view-retry"))
                    ViewMode.FIND, ViewMode.FAILED -> PrimaryButton(stringResource(R.string.meeting_find_start), { sheet = true }, Modifier.fillMaxWidth().testTag("meeting-view-find"))
                    ViewMode.READY -> SecondaryButton(stringResource(R.string.meeting_find_again), { sheet = true }, Modifier.fillMaxWidth().testTag("meeting-view-again"))
                    ViewMode.INTERRUPTED -> {
                        PrimaryButton(stringResource(R.string.meeting_recovery_finish), {
                            finishing = true
                            scope.launch {
                                val closed = try {
                                    withContext(Dispatchers.IO) {
                                        runCatching { MeetingSweep.finish(VoiceRecordingStore.get(c), MeetingRuntime.get(c), TranscriptRepository.get(c).policy().epoch, noteId, System.currentTimeMillis()) }.getOrDefault(false)
                                    }
                                } finally { finishing = false }
                                if (!closed) c.notice(userText(c, MeetingCapture.CANNOT_CONTINUE))
                                // Finish changes no note, so nothing else would read the meeting again.
                                reloads++
                            }
                        }, Modifier.fillMaxWidth().testTag("meeting-view-finish-interrupted"), enabled = !finishing)
                        // Recording goes on only from the Meeting screen, where the timer lives, and that screen offers the newest one.
                        if (view.continuable) SecondaryButton(stringResource(R.string.meeting_recovery_continue), { navigate(Routes.MEETING) }, Modifier.fillMaxWidth().testTag("meeting-view-continue"), enabled = !finishing)
                    }
                    ViewMode.RECORDING -> PrimaryButton(stringResource(R.string.meeting_find_open), { navigate(Routes.MEETING) }, Modifier.fillMaxWidth().testTag("meeting-view-open-recording"))
                    ViewMode.GONE -> {}
                }
                // Also for a note that was cut and whose parts are gone: a new pass is the one way back to the whole text.
                if (mode == ViewMode.FIND || mode == ViewMode.FAILED || mode == ViewMode.CONFIRM || (mode == ViewMode.READY && view.plainFull && !view.plainCut)) SecondaryButton(stringResource(R.string.meeting_find_plain), { confirm = ConfirmKind.PLAIN }, Modifier.fillMaxWidth().testTag("meeting-view-plain"))
            }
        }
        if (mode == ViewMode.READY && view.edited) item {
            Column(Modifier.testTag("meeting-view-edited"), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Text(stringResource(R.string.meeting_view_edited), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SecondaryButton(stringResource(R.string.meeting_view_edited_open), { navigate(Routes.meetingNote(noteId)) }, Modifier.testTag("meeting-view-edited-open"))
            }
        }
        val pass = view.pass?.takeIf { !unfinished }
        // Said above the transcript, not below it: the page can be very long.
        if (showNote && (view.plainCut || view.plainFull || view.speakerCut)) item {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Text(
                    // "Showing the first" only when the page does cut: an edit can leave a short note.
                    if (pass == null && view.entry != null && plainTextCut(view.entry.text)) stringResource(R.string.meeting_view_preview_note_cut, java.text.NumberFormat.getIntegerInstance().format(PLAIN_TEXT_LIMIT))
                    else stringResource(R.string.meeting_view_note_cut),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("meeting-view-note-cut"),
                )
                // Not offered for speakers: the stored parts carry no names or times.
                if (view.plainCut) SecondaryButton(stringResource(R.string.notes_audio_export_transcript), { exportText.launch("BabbleScribe-$noteId.txt") }, Modifier.testTag("meeting-view-export"))
            }
        }
        if (mode == ViewMode.READY && pass != null) {
            val label = { key: String -> MeetingViewModel.name(view.record, pass, key) ?: defaultLabel(c, key) }
            // A note the user edited keeps their text, so its labels are not renamed from here.
            val rename: ((String) -> Unit)? = if (view.edited) null else { key -> renaming = key }
            // A speaker row that can be renamed shows a pencil and opens the rename dialog: a button for TalkBack with the action "Rename Speaker A".
            item {
                // Rows that open the rename dialog are tappable, so the group keeps the card; a read only list stays quiet.
                Section(stringResource(R.string.meeting_view_speakers), style = if (rename != null) GroupStyle.Primary else GroupStyle.Quiet) {
                    for (row in MeetingViewModel.speakers(pass)) {
                        val name = label(row.key)
                        ListRow(
                            talkLine(c, name, row.talkMs, row.percent), Modifier.testTag("speaker-${row.key}"),
                            trailing = rename?.let { { Icon(Icons.Rounded.Edit, null, Modifier.size(24.dp).testTag("speaker-edit-${row.key}"), tint = MaterialTheme.colorScheme.onSurfaceVariant) } },
                            onClick = rename?.let { { it(row.key) } },
                            onClickLabel = rename?.let { stringResource(R.string.meeting_rename_action, name) },
                        )
                    }
                }
            }
            if (pass.truncated) item { Text(stringResource(R.string.meeting_view_cut, MeetingNoteText.clock(MeetingPassBuilder.cutAtMs(pass))), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("meeting-view-cut")) }
            item { Section(stringResource(R.string.meeting_view_transcript)) {} }
            items(MeetingViewModel.lines(pass)) { line ->
                Column(Modifier.testTag("line")) {
                    Text(stringResource(R.string.l10n_fin_a_clock_label, line.clock, label(line.key)), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.renameTap(label(line.key), rename?.let { { it(line.key) } }).testTag("line-label"))
                    Text(line.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        } else if (showNote && view.entry != null) {
            // No pass to show: just the note's words. A speaker note keeps its labels in them.
            item { Section(stringResource(if (view.entry.speechMode == "meeting_speakers") R.string.meeting_view_transcript else R.string.meeting_view_plain)) {} }
            item { Text(view.entry.text.take(PLAIN_TEXT_LIMIT), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.testTag("meeting-view-plain-text")) }
            // The cut is said, as the speaker view says its own. A note that was cut too says so above instead, since it does not hold every word.
            if (!view.plainCut && !view.plainFull && !view.speakerCut && plainTextCut(view.entry.text)) item {
                Text(stringResource(R.string.meeting_view_text_cut, java.text.NumberFormat.getIntegerInstance().format(PLAIN_TEXT_LIMIT)), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("meeting-view-text-cut"))
            }
        }
    }
    }
    val audioMs = view.recording?.durationMs ?: 0
    if (sheet && view.recording != null) FindSpeakersHost(c, noteId, audioMs, allowCharging = mode == ViewMode.FIND || mode == ViewMode.FAILED, onStarted = { sheet = false }, onClose = { sheet = false }, replacesFull = view.plainCut)
    if (deleting) MeetingDeleteDialog(c, noteId, hasNote = view.entry != null, onDeleted = { deleting = false; leave() }, onDismiss = { deleting = false })
    val renamingKey = renaming
    val renamingPass = view.pass
    if (renamingKey != null && renamingPass != null) {
        val shownName = MeetingViewModel.name(view.record, renamingPass, renamingKey)
        val default = defaultLabel(c, renamingKey)
        SpeakerRenameDialog(
            current = shownName ?: default, default = default,
            onSave = { typed ->
                renaming = null
                scope.launch {
                    if (!MeetingRename.apply(c, noteId, renamingPass.id, renamingKey, MeetingRename.clean(typed, default))) c.notice(c.getString(R.string.meeting_rename_failed))
                    reloads++
                }
            },
            onDismiss = { renaming = null },
        )
    }
    confirm?.let { kind ->
        ConfirmSendHost(c, noteId, audioMs, kind, resume = view.record?.status == MeetingStatus.FINDING, chargedProvider = provider, onClose = { confirm = null })
    }
}

/**
 * The Meeting view's page: its own top bar (back arrow, and a More menu that holds Delete meeting when [onDelete] is set) and, when [actions] is set, a bottom
 * bar of those actions like the note page's. The body sits between them, so the bar never covers the last lines of the transcript.
 */
@Composable private fun MeetingViewFrame(onBack: (() -> Unit)?, backDescription: String?, onDelete: (() -> Unit)?, actions: List<DockItem>?, content: @Composable () -> Unit) {
    var moreOpen by remember { mutableStateOf(false) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            AppTopBar(
                stringResource(R.string.routes_title_meeting), onBack = onBack, backDescription = backDescription,
                actions = {
                    if (onDelete != null) Box {
                        IconButton({ moreOpen = true }, Modifier.testTag("meeting-view-more")) {
                            Icon(Icons.Rounded.MoreVert, stringResource(R.string.note_more_options))
                        }
                        DropdownMenu(moreOpen, { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.meeting_view_delete), color = MaterialTheme.colorScheme.error) },
                                // Only opens the confirmation; nothing is deleted from the menu.
                                onClick = { moreOpen = false; onDelete() },
                                modifier = Modifier.testTag("meeting-view-delete"),
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (actions != null) Surface(color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxWidth().testTag("meeting-view-dock")) {
                    HorizontalDivider(color = BabbleScribe.colors.hairline)
                    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.s8, vertical = Spacing.s4)) { DockRows(actions, compact = false) }
                }
            }
        },
    ) { padding -> Box(Modifier.padding(padding)) { content() } }
}

/** The label a speaker has until the user names them, in the phone's language. */
internal fun defaultLabel(c: Context, key: String): String =
    if (key == SpeakerSegments.OTHERS) c.getString(R.string.meeting_view_other) else c.getString(R.string.meeting_view_speaker, key)

/** A speaker label that opens the rename dialog: a button for TalkBack with the action "Rename Speaker A", and at least 48 dp tall. No tap when [onRename] is null. */
internal fun Modifier.renameTap(label: String, onRename: (() -> Unit)?): Modifier =
    if (onRename == null) this
    else composed {
        val action = stringResource(R.string.meeting_rename_action, label)
        heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically).clickable(onClickLabel = action, role = Role.Button, onClick = onRename)
    }

/** The small dialog that renames one speaker: [current] is the name shown now; saving it unchanged, or empty, keeps or returns the [default] label. */
@Composable internal fun SpeakerRenameDialog(current: String, default: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember(current) { mutableStateOf(MeetingRename.capped(current)) }
    QuietDialog(
        title = stringResource(R.string.meeting_rename_title), onDismiss = onDismiss, confirmLabel = stringResource(R.string.save), onConfirm = { onSave(text) },
        modifier = Modifier.testTag("rename-dialog"),
    ) {
        Text(stringResource(R.string.meeting_rename_helper, default), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FormField(stringResource(R.string.meeting_rename_field), text, { text = MeetingRename.capped(it) }, Modifier.testTag("rename-field"))
    }
}

/** How many characters of a plain meeting transcript the view shows. */
internal const val PLAIN_TEXT_LIMIT = 20_000

/** True when the plain transcript is longer than the view shows, so the view says it was cut. */
internal fun plainTextCut(text: String): Boolean = text.length > PLAIN_TEXT_LIMIT

/** One speaker's talk time: whole minutes, and "under 1 min" instead of "0 min" for a short turn. */
internal fun talkLine(c: Context, label: String, talkMs: Long, percent: Int): String =
    if (talkMs < 60_000) c.getString(R.string.meeting_view_talk_short, label, percent)
    else c.getString(R.string.meeting_view_talk, label, (talkMs / 60_000).toInt(), percent)

/**
 * The End sheet with its live data, read off the main thread: the line under the chips from the flows as they are now, and the ways out. A tap on a chip
 * starts the pass from this visible screen with the flow the line named. Dismissing the sheet never starts a pass. [onClose] runs when the sheet goes away for any reason, and
 * [onStarted] when a pass is really under way.
 */
@Composable internal fun FindSpeakersHost(c: Context, noteId: String, audioMs: Long, allowCharging: Boolean, onStarted: () -> Unit, onClose: () -> Unit, replacesFull: Boolean = false) {
    var queued by remember(noteId) { mutableStateOf(false) }
    var pulse by remember { mutableStateOf(0) }
    val plan by produceState<PassPlanView?>(null, noteId, pulse) { value = withContext(Dispatchers.IO) { MeetingPassPlanner.describe(c, audioMs, MeetingPassPlanner.languageOf(c, noteId)) } }
    val charging = remember(noteId) { isCharging(c) }
    val starter = rememberPassStarter(c, noteId, onStarted = { onStarted(); onClose() }, onChanged = { pulse++ })
    // The download runs in the app's downloader, so the sheet only watches it: progress while it runs, a fresh plan the moment it is done.
    val pack = ModelDownloader.states.collectAsStateWithLifecycle().value[SpeakerPack.MODEL.archive]
    LaunchedEffect(pack is DownloadState.Done) { if (pack is DownloadState.Done) pulse++ }
    val getPack = rememberSpeechDownloadGate(c) { ModelDownloader.download(c.applicationContext, it) }
    val view = plan ?: return
    fun go(count: Int?) = starter.start(PassRequest(noteId, count, flow = view.flow))
    FindSpeakersSheet(
        findSheetUi(view, allowCharging, charging, queued, starter.note, pack, replacesFull),
        onStart = ::go,
        onWhenCharging = { MeetingPassWorker.enqueue(c, noteId); queued = true },
        onGetPack = { getPack(SpeakerPack.MODEL) },
        onPlain = { starter.start(PassRequest(noteId, flow = view.plainFlow), plain = true) },
        onDismiss = onClose,
    )
}

/**
 * The sheet that stands between a tap on Finish finding speakers, Retry or Get the transcript without speakers and the send: the line for the flow as it
 * is now, and one button. The request carries that flow, so a flow that changes after the line was read asks again.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ConfirmSendHost(c: Context, noteId: String, audioMs: Long, kind: ConfirmKind, resume: Boolean, chargedProvider: String, onClose: () -> Unit) {
    var pulse by remember { mutableStateOf(0) }
    val plan by produceState<PassPlanView?>(null, noteId, pulse) { value = withContext(Dispatchers.IO) { MeetingPassPlanner.describe(c, audioMs, MeetingPassPlanner.languageOf(c, noteId)) } }
    val starter = rememberPassStarter(c, noteId, onStarted = onClose, onChanged = { pulse++ })
    val view = plan ?: return
    val label = when (kind) {
        ConfirmKind.FINISH -> stringResource(R.string.meeting_find_finish)
        ConfirmKind.RETRY -> stringResource(R.string.meeting_find_retry, chargedProvider)
        ConfirmKind.PLAIN -> stringResource(R.string.meeting_find_plain)
    }
    AppSheet(onClose, Modifier.testTag("confirm-sheet")) {
        Text(if (kind == ConfirmKind.PLAIN) view.plainLine else view.shownLine, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("confirm-line"))
        if (!confirmCanSend(kind, view.hasSpeakerStep)) Text(stringResource(R.string.meeting_find_no_speaker_step), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("confirm-no-step"))
        else PrimaryButton(label, {
            when (kind) {
                ConfirmKind.PLAIN -> starter.start(PassRequest(noteId, resume = resume, confirmed = resume, flow = view.plainFlow), plain = true)
                else -> starter.start(PassRequest(noteId, resume = true, confirmed = kind == ConfirmKind.RETRY, flow = view.flow))
            }
        }, Modifier.fillMaxWidth().testTag("confirm-go"))
        if (starter.note.isNotBlank()) Text(starter.note, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("confirm-note"))
    }
}

/** Whether the phone is charging now, for the "When charging" offer. */
internal fun isCharging(c: Context): Boolean = runCatching {
    val intent = c.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
    (intent?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
}.getOrDefault(false)
