@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppDropdownMenu
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.FlowRow
import dev.sudharsana.babbleflow.ui.components.ActionChip
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import android.content.Context
import dev.sudharsana.babbleflow.ui.components.localizedContext
import android.content.SharedPreferences
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.rememberUpdatedState
import dev.sudharsana.babbleflow.ui.theme.BabbleMotion
import dev.sudharsana.babbleflow.ui.rememberReducedMotion
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.material3.AssistChip
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import dev.sudharsana.babbleflow.ui.components.CardSlice
import dev.sudharsana.babbleflow.ui.components.dialogNavigationBarsInsets
import dev.sudharsana.babbleflow.ui.components.dialogNavigationBarsPadding
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.AppTopBar
import dev.sudharsana.babbleflow.ui.components.DocumentColumn
import dev.sudharsana.babbleflow.ui.components.DocumentField
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NotesPage
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.components.DockRows
import dev.sudharsana.babbleflow.ui.components.DockItem
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * One note as a page (the [Routes.NOTE] destination). [noteId] names a note or, for a take without words, its recording; the id arrives as a
 * route argument, so it survives process recreation. A meeting id hands over to the meeting view. Closing (Back, a finished delete or save) calls
 * [onClose]; the caller pops the back stack, so Back returns to wherever the note was opened from.
 */
@Composable internal fun NotePage(
    c: Context,
    history: TranscriptRepository,
    entries: List<TranscriptEntry>,
    noteId: String,
    navigate: (String) -> Unit,
    onCloseRequest: () -> Unit,
    controller: StudioViewModel? = null,
    /** The join of notes, audio and meetings. Null resolves note rows only (a test without stores). */
    index: NotesIndexHolder? = null,
    /** True when the user chose "Open as note" on a meeting: the note page stays instead of handing over to the meeting view. */
    openAsNote: Boolean = false,
    /** Told whether the page holds edits that are not saved, so the app never drops the page from under them. */
    onUnsaved: (Boolean) -> Unit = {},
) {
    // A save or delete finishes on a worker thread's continuation; popping the back stack must happen on the main thread.
    val onClose: () -> Unit = {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) onCloseRequest()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(onCloseRequest)
    }
    val none = remember { MutableStateFlow<List<NoteRow>?>(null) }
    val indexed by (index?.rows ?: none).collectAsState()
    val rows = remember(entries, indexed) { NotesRows.overlay(entries, indexed) }
    val row = remember(rows, noteId) { NotesRows.find(rows, noteId) }
    // A meeting opens its own view, not the note page: the id may come from the floating mic, so it is resolved here as a row.
    LaunchedEffect(row?.key, openAsNote) {
        if (openAsNote) return@LaunchedEffect
        val meeting = row?.meeting ?: return@LaunchedEffect
        onClose()
        navigate(Routes.meetingView(meeting.noteId))
    }
    val entry = row?.note?.let { note -> entries.firstOrNull { it.id == note.id } }
    if (entry != null) TranscriptDetail(c, history, entry, controller, navigate, onClose, afterDelete = { if (openAsNote) navigate(Routes.HISTORY) }, onUnsaved = onUnsaved)
    else if (row != null && row.note == null && row.meeting == null) {
        row.recording?.let { AudioOnlyDetail(c, it, row.state, controller, navigate, onClose) }
    }
}

@Composable internal fun TranscriptDetail(
    c: Context, history: TranscriptRepository, entry: TranscriptEntry, controller: StudioViewModel?, navigate: (String) -> Unit, close: () -> Unit,
    /** Runs after the note was deleted from this page and the page closed. Open as note on a meeting sends the user to History from here. */
    afterDelete: () -> Unit = {},
    onUnsaved: (Boolean) -> Unit = {},
) {
    // Saveable: an Appearance change or a rotation recreates the activity, and unsaved edits must survive it.
    var text by rememberSaveable(entry.id) { mutableStateOf(entry.text) }
    var title by rememberSaveable(entry.id) { mutableStateOf(entry.title) }
    // A hash of the text this editor loaded or last saved. It is saved with the page, so Save can tell that the note moved on while the page was away.
    var baseHash by rememberSaveable(entry.id) { mutableStateOf(NoteLabels.hash(entry.text)) }
    // The hash of the text the note list last showed this page. The list can be behind the page's own save, so only a text that differs from this is news.
    var listHash by rememberSaveable(entry.id) { mutableStateOf(NoteLabels.hash(entry.text)) }
    // A page that comes back with nothing typed shows the note as it is now, not as it was.
    remember(entry.id) {
        val behind = text != entry.text && NoteLabels.hash(text) == baseHash && NoteLabels.hash(entry.text) != listHash
        if (behind) text = entry.text
        // Text that matches the note counts as seen: a rotation during a save brings the new text back with the old hash.
        if (text == entry.text) baseHash = NoteLabels.hash(entry.text)
        behind
    }
    // A title that lands from outside (a suggestion) shows up unless the user has typed over the field.
    // savedTitle is only the title the list last showed: no write of this page assigns it.
    val savedTitle = remember(entry.id) { mutableStateOf(entry.title) }
    // The title this page itself wrote last, trimmed as the store keeps it. It holds until the list brings a changed title (the effect clears it).
    // The unsaved test reads it as the saved title; the effect only uses it to leave a field alone that differs from it (an edit typed after the write).
    var ownTitle by remember(entry.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(entry.title) {
        if (title == savedTitle.value && (ownTitle == null || title.trim() == ownTitle)) title = entry.title
        savedTitle.value = entry.title; ownTitle = null
    }
    var suggesting by remember(entry.id) { mutableStateOf(false) }
    var suggestion by remember(entry.id) { mutableStateOf<String?>(null) }
    var titleNote by remember(entry.id) { mutableStateOf("") }
    // The route reads the key store, so it is read off the main thread.
    var titleRoute by remember(entry.id) { mutableStateOf<TitleButtonRoute?>(null) }
    // Decided once per open, from the last read (kept across starts of the app), so the title row cannot come and go while this read is still out.
    val lastReadReady = remember(entry.id) { TitleButtonRoute.lastPageReadWasReady(c) }
    val titleConfirm = rememberSendConfirm(entry.id)
    val privateNowForTitle = controller?.state?.value?.let { it.gatesPrivate } ?: false
    // Read again at the tap and just before the send, so a Private session started after the last composition still counts.
    fun privateLiveForTitle() = controller?.state?.value?.let { it.gatesPrivate } ?: privateNowForTitle
    LaunchedEffect(entry.id, entry.title, privateNowForTitle) {
        titleRoute = withContext(Dispatchers.IO) { TitleButtonRoute.pageRead(c, privateNowForTitle) }.also { TitleButtonRoute.notePageRead(c, it) }
    }
    var pinned by remember(entry.id) { mutableStateOf(entry.pinned) }
    var original by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var showVersions by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    // The Tools sheet: opening or closing it never starts work. The tools' jobs live in [tools], not in the sheet.
    var toolsOpen by rememberSaveable(entry.id) { mutableStateOf(false) }
    // The language list opened from the Tools sheet's polish row. A pick goes to the tab row once (PolishedInTabs), which saves the tab and opens its panel: nothing is sent.
    var languageOpen by remember(entry.id) { mutableStateOf(false) }
    var pickedLanguage by remember(entry.id) { mutableStateOf<String?>(null) }
    // Only whether the sheet is open is saved (never the recording or anything from the sheet), so it comes back when Android closes the app behind a browser panel.
    var rerunning by rememberSaveable(entry.id) { mutableStateOf(false) }
    var switching by remember { mutableStateOf<NoteVersion?>(null) }
    val revision by history.changes.collectAsState()
    var versions by remember(entry.id) { mutableStateOf<List<NoteVersion>>(emptyList()) }
    // One id per visit to this note; saves in the same visit coalesce into one "Your edit" version.
    val visit = remember(entry.id) { UUID.randomUUID().toString() }
    var ownBusy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    // The text as last saved, so a Save that changes it can offer the fixed words for the dictionary (ADR-010 BW-007).
    // A page that comes back with nothing typed counts its own text as saved, even while the list still shows an earlier one.
    var savedText by remember(entry.id) { mutableStateOf(if (NoteLabels.hash(text) == baseHash) text else entry.text) }
    // The count follows the saved text, not the words as first recognised (those stay in the stored entry for the week's totals).
    val savedWords = remember(savedText) { TranscriptWords.count(savedText) }
    var offers by remember(entry.id) { mutableStateOf<List<CorrectionFinder.Correction>>(emptyList()) }
    // False once the text was replaced by something other than typing (a version, a rewrite, a draft): the next Save offers nothing, then typing counts again.
    var typedOnly by remember(entry.id) { mutableStateOf(true) }
    fun external(next: String) { text = next; typedOnly = false }
    // Text the history already saved (a version, a kept rewrite): the editor shows it and it counts as saved, so closing does not ask.
    fun shownSaved(next: String) { external(next); savedText = next; baseHash = NoteLabels.hash(next) }
    val scope = rememberCoroutineScope()
    // The rewrite tools' work lives with this page on the back stack, not with the tools, so it survives them leaving composition.
    val tools = rememberNoteToolsState(entry.id)
    // Work in progress on this page: its own saves and switches, or a rewrite chip's claim, which lives in the state and survives a rotation.
    val busy = ownBusy || tools.tidy.held
    // The list reloads after the page is drawn, so a change of its text only says to read the store: the store is never behind this page's own save,
    // as the list can be. The store's words are shown only while nothing is typed here. A busy page shows its own write, so this waits for it.
    // The store is read again when the typing is taken back, since a read made while words were typed changed nothing, and after any write to the
    // history, since the store can go back to the text the list already shows.
    val untouched = remember(text, baseHash) { NoteLabels.hash(text) == baseHash }
    LaunchedEffect(entry.id, entry.text, busy, untouched, revision) {
        listHash = NoteLabels.hash(entry.text)
        if (busy) return@LaunchedEffect
        val seen = baseHash
        val now = runCatching { history.entry(entry.id)?.text }.getOrElse { if (it is CancellationException) throw it else null } ?: return@LaunchedEffect
        if (text == now) { baseHash = NoteLabels.hash(now); savedText = now }
        else if (NoteLabels.hash(text) == seen) shownSaved(now)
    }
    // The tools write the editor text they would work from, so an edit made while they are closed is seen. The page owns it, not the tools.
    SideEffect { tools.editorText = if (tools.useOriginal) entry.original else text }
    ApplyToolResults(tools, { shownSaved(it) }, { message = it })
    LaunchedEffect(entry.id, revision) { versions = runCatching { history.versionsOf(entry.id) }.getOrElse { if (it is CancellationException) throw it else emptyList() } }
    fun switchTo(version: NoteVersion) {
        if (busy) return
        scope.launch {
            ownBusy = true
            runCatching { history.useVersion(entry.id, version.id) }
                .onSuccess { next ->
                    if (next != null) { shownSaved(next.text); message = c.getString(R.string.note_now_using, versionKindLabel(c, version, versions).lowercase(Locale.getDefault())) }
                    else message = c.getString(R.string.note_version_gone)
                }
                .onFailure { message = if (it is VersionKeepException) userText(c, VersionKeepException.MESSAGE) else c.getString(R.string.note_switch_versions_failed) }
            ownBusy = false
        }
    }

    val studio = controller?.state?.collectAsState()?.value
    val recordingId = entry.recordingId
    var recording by remember(entry.id) { mutableStateOf<VoiceRecording?>(null) }
    // Re-read after a run ends: a failed run still offers the saved recording again.
    LaunchedEffect(entry.id, recordingId, revision, studio?.phase) {
        recording = if (controller == null) null else withContext(Dispatchers.IO) {
            recordingId?.takeIf { it.isNotBlank() }?.let { id ->
                runCatching { VoiceRecordingStore.get(c).takeIf { s -> s.exists(id) }?.get(id) }.getOrNull()?.takeIf { it.status != VoiceRecording.DISCARDED }
            }
        }
    }
    val rerunAvailable = if (controller == null) RerunAvailability.HIDDEN else rerunAvailability(
        recordingId, recording != null, c.appPrefs().getBoolean("save_history", true),
    )
    val offersBetter = rememberServerOffersBetter(c, entry)
    val liveNow = LiveWork.jobs.collectAsState().value
    val shareJobs = remember { ShareJobs.get(c) }
    val shareRevision = shareJobs.changes.collectAsState().value
    val shareUnfinished = remember(liveNow, shareRevision, entry.id, recordingId) { ShareWork.unfinished(listOfNotNull(entry.id, recordingId), shareJobs, liveNow) }
    // A new transcription replaces what the Recorder holds, so a draft or an unsaved take there comes first.
    val recorderHolds = studio != null && controller.takeHeldFor("") != TakeHold.NONE
    val rerunReason = if (rerunAvailable != RerunAvailability.AVAILABLE) null else when {
        studio?.blocksRecover == true -> userText(c, StudioController.PRIVATE_RECOVER_MESSAGE)
        studio?.phase in ACTIVE_PHASES -> stringResource(R.string.note_rerun_wait)
        recording?.status in BUSY_STATES -> stringResource(R.string.note_rerun_saving)
        shareUnfinished -> stringResource(R.string.note_rerun_share_wait)
        recorderHolds -> stringResource(R.string.vk_finish_last_take)
        else -> null
    }

    // Read again at the moment a new transcription runs: a take can finish while the sheet or the save question is open.
    fun recorderFree(): Boolean {
        val free = controller == null || controller.takeHeldFor("") == TakeHold.NONE
        if (!free) message = c.getString(R.string.vk_finish_last_take)
        return free
    }

    // Saves the text and title as typed. [then] runs once the save worked (it closes the note); a failed save keeps it open.
    fun save(then: (() -> Unit)? = null) {
        scope.launch {
            ownBusy = true
            // What this save writes, taken now: the title field stays editable while the save runs, so a later read of [title] could count a keystroke as saved that was never written.
            val savingText = text; val savingTitle = title
            // The title the list showed when the save started: if the list moves while the save runs, the page cannot tell which of the two titles the store holds, so the save does not count its own title as saved, and the list's title stays the saved one until the next read of the history.
            val listTitle = savedTitle.value
            // Read before the save: a note that holds an expansion is never mined for corrections.
            val usedSnippets = runCatching { history.entry(entry.id)?.snippetsUsed }.getOrNull() ?: entry.snippetsUsed
            runCatching { history.update(entry.id, savingText, savingTitle, pinned, visit, baseHash, fromNotePage = true) }
                .onSuccess { written ->
                    // The history gives null when the note is no longer there (deleted or cleared while this page was open): nothing was written, so this is a refused save, not a saved one.
                    if (written == null) { message = c.getString(R.string.note_save_failed); return@onSuccess }
                    message = c.getString(R.string.note_saved)
                    // A tool that waited for this save no longer has anything to say.
                    if (titleNote == c.getString(R.string.na_save_first)) titleNote = ""
                    val privateNow = controller?.state?.value?.let { it.gatesPrivate } ?: false
                    offers = if (typedOnly) CorrectionOffers.forSave(savedText, savingText, privateNow, c.appPrefs(), usedSnippets, CorrectionOffers.expansions(c)) else emptyList()
                    savedText = savingText; baseHash = NoteLabels.hash(savingText)
                    // The title is written with the text, so it counts as saved now; waiting for the app to re-read the history would leave Save drawn over a saved note.
                    // Exactly what the store wrote (the snapshot, trimmed as the store keeps it), unless the list moved while the save ran. savedTitle stays the list's title, so the page's own write never makes a re-read overwrite the field.
                    if (savedTitle.value == listTitle) ownTitle = savingTitle.trim()
                    typedOnly = true
                    then?.invoke()
                }
                .onFailure {
                    message = if (it is VersionKeepException) userText(c, VersionKeepException.MESSAGE)
                    else c.getString(R.string.note_save_failed)
                }
            ownBusy = false
        }
    }
    // Unsaved edits: the text or the title differs from what is saved (the title is saved trimmed). Save is drawn only then, and Back asks first. The saved text moves to the new text only when a save lands,
    // so a running save still counts as an unsaved edit: Save stays drawn (reading Saving) until it lands.
    // Read at call time, never captured: a Back right after a keystroke must see that keystroke, before the page recomposes.
    val isDirty = { text != savedText || title.trim() != (ownTitle ?: savedTitle.value.trim()) }
    val dirty = isDirty()
    SideEffect { onUnsaved(dirty) }
    // What waits for the answer to "Save your changes?": every way off this page goes through [leave].
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(away: () -> Unit) { if (isDirty()) leaving = away else away() }
    val requestClose = { leave(close) }

    // A page, not a window: system Back goes through the same guard as the arrow. The app shell already applies the system bar and keyboard insets.
    BackHandler(onBack = requestClose)
    Box(Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Column(Modifier.fillMaxWidth().testTag("note-dock")) {
                            HorizontalDivider(color = BabbleScribe.colors.hairline)
                            if (rerunAvailable == RerunAvailability.HISTORY_OFF || rerunReason != null) {
                                Text(
                                    if (rerunAvailable == RerunAvailability.HISTORY_OFF) TranscribeAgainPlan.historyOff(c) else rerunReason.orEmpty(),
                                    Modifier.padding(horizontal = Spacing.gutter, vertical = Spacing.s8)
                                        .testTag(if (rerunAvailable == RerunAvailability.HISTORY_OFF) "rerun-history-off" else "rerun-reason"),
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // While the keyboard is up the dock keeps one slim row of icons (each still named for TalkBack), so the text keeps its room.
                            // Otherwise, at a large font the four labels cannot share one row without cutting a word, so they take two rows of two.
                            val compact = WindowInsets.isImeVisible
                            val actions = buildList {
                                add(DockItem(Icons.Rounded.ContentCopy, stringResource(R.string.note_copy), { TranscriptActions.copy(c, text) }, "dock-copy", enabled = text.isNotBlank()))
                                add(DockItem(Icons.Rounded.Share, stringResource(R.string.note_share), { TranscriptActions.share(c, text, subject = title) }, "dock-share", enabled = text.isNotBlank()))
                                if (rerunAvailable == RerunAvailability.AVAILABLE) {
                                    add(DockItem(Icons.Rounded.GraphicEq, stringResource(R.string.note_transcribe_again), { rerunning = true }, "transcribe-again", enabled = rerunReason == null))
                                }
                                add(DockItem(Icons.Rounded.Tune, stringResource(R.string.note_tools), { toolsOpen = true }, "dock-tools"))
                            }
                            Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.s8, vertical = Spacing.s4)) {
                                // Q9: the phone wrote this note and the paired server answers its health check. Never automatic: only this tap runs it.
                                if (offersBetter && recording != null && rerunAvailable == RerunAvailability.AVAILABLE) {
                                    Text(
                                        stringResource(R.string.shared_better_hint), Modifier.padding(horizontal = Spacing.s8).testTag("shared-better-hint"),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val reasonNow by rememberUpdatedState(rerunReason)
                                    var asking by remember { mutableStateOf(false) }
                                    SecondaryButton(
                                        stringResource(R.string.shared_better_transcript),
                                        {
                                            val record = recording ?: return@SecondaryButton
                                            fun run() = leave {
                                                if (!recorderFree()) return@leave
                                                controller?.recover(record, SharedNoteLines.betterOverride(entry), entry.id)
                                                // Like Transcribe again: the take runs in Studio, so the note closes first and Back does not return to a stale copy.
                                                close()
                                                navigate(Routes.STUDIO)
                                            }
                                            // An http server was not asked when the note opened: it is asked now, and nothing is run until it has answered.
                                            if (!UnattendedSync.pairedNeedsTap(c)) run()
                                            else {
                                                asking = true
                                                scope.launch {
                                                    try {
                                                        if (!SharedNoteLines.serverAnswers(c)) message = c.getString(R.string.problem_network)
                                                        else if (reasonNow == null) run()
                                                    } finally {
                                                        asking = false
                                                    }
                                                }
                                            }
                                        },
                                        Modifier.fillMaxWidth().padding(vertical = Spacing.s4).testTag("shared-better"), enabled = rerunReason == null && !asking,
                                    )
                                }
                                DockRows(actions, compact)
                            }
                        }
                    }
                },
                topBar = {
                    AppTopBar(
                        stringResource(R.string.note_title), onBack = requestClose, backDescription = stringResource(R.string.notes_back_to_list),
                        actions = {
                            IconButton({
                                scope.launch {
                                    val next = !pinned
                                    runCatching { history.pin(entry.id, next) }
                                        .onSuccess { pinned = next }
                                        .onFailure { message = c.getString(R.string.note_pin_failed) }
                                }
                            }) {
                                Icon(
                                    Icons.Rounded.PushPin, stringResource(if (pinned) R.string.note_unpin else R.string.note_pin),
                                    tint = if (pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Box {
                                IconButton({ moreOpen = true }, Modifier.testTag("note-more")) {
                                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.note_more_options))
                                }
                                AppDropdownMenu(moreOpen, { moreOpen = false }) {
                                    if (versions.isNotEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.note_versions)) },
                                            onClick = { moreOpen = false; showVersions = true },
                                            modifier = Modifier.testTag("menu-versions"),
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) },
                                        // Only opens the confirmation; nothing is deleted from the menu.
                                        onClick = { moreOpen = false; deleting = true },
                                        modifier = Modifier.testTag("menu-delete"),
                                    )
                                }
                            }
                        },
                    )
                },
            ) { padding ->
                Box(Modifier.padding(padding)) {
                    NotesPage(lifts = true) {
                        DocumentColumn(Modifier.fillMaxWidth()) {
                            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s24)) {
                                // The title, its action and its hint are one group (s4 apart); the transcript is a new group, s24 below.
                                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                                    val titleLabel = stringResource(R.string.note_cd_title)
                                    DocumentField(
                                        title, { title = it.take(200) },
                                        Modifier.testTag("transcript-title").semantics { contentDescription = titleLabel },
                                        textStyle = MaterialTheme.typography.headlineSmall, placeholder = stringResource(R.string.note_title_hint),
                                    )
                                    // Suggest title is drawn only when a title can be written (ADR-006 section 3, amended 2026-12-09), or while a suggestion runs, a chip is shown or a
                                    // note from a tap is up. With no route nothing is drawn: no greyed button and no reason line under every note.
                                    // The row keeps its room, drawn invisible (no semantics, no tag), so nothing under the title moves when the route turns ready or stops being ready
                                    // while the page is open. Room is held while the read is out and the last read was ready or never kept, while the page was opened in a Private session (it
                                    // ends and the route may be ready again; a session that starts later holds nothing, a route that was ready had already drawn the row), and for the rest of the open once the row has been drawn or held.
                                    // The one rise: where the last read found none, nothing is held, so a setup that turns ready under an open page (and the title then changes, which reads again) inserts the row once.
                                    val titleLive = suggesting || suggestion != null || titleNote.isNotBlank()
                                    val titleReady = titleRoute is TitleButtonRoute.Ready || (titleRoute == null && lastReadReady == true)
                                    val buttonDrawn = titleReady || titleLive
                                    val privateAtOpen = remember(entry.id) { privateNowForTitle }
                                    val roomWanted = buttonDrawn || privateAtOpen || (titleRoute == null && lastReadReady == null)
                                    val roomSeen = remember(entry.id) { booleanArrayOf(false) }
                                    SideEffect { if (roomWanted) roomSeen[0] = true }
                                    if (roomWanted || roomSeen[0]) FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                                        TextAction(
                                            {
                                                // The title is made from the saved words, so it waits while the typed ones are not saved.
                                                val saveFirst = c.getString(R.string.na_save_first)
                                                if (text != savedText) { titleNote = saveFirst; return@TextAction }
                                                // On a note kept off the cloud, a title call to a cloud connection asks first (design share-audio-in, Q5).
                                                val cloudAtTap = SharedNoteSend.cloudName((titleRoute as? TitleButtonRoute.Ready)?.route)
                                                titleConfirm.gate(entry.source, cloudAtTap) {
                                                // Words typed while the question waited count too.
                                                if (text != savedText) { titleNote = saveFirst; return@gate }
                                                scope.launch {
                                                    suggesting = true; titleNote = ""; suggestion = null
                                                    val route = (withContext(Dispatchers.IO) { TitleButtonRoute.capture(c, privateLiveForTitle()) } as? TitleButtonRoute.Ready)?.route
                                                    val saved = history.entry(entry.id)
                                                    if (route == null || saved == null) { suggesting = false; return@launch }
                                                    if (SharedNoteSend.applies(entry.source) && !SharedNoteSend.sameAsConfirmed(cloudAtTap, SharedNoteSend.cloudName(route))) {
                                                        titleNote = c.getString(R.string.shared_destination_changed); suggesting = false; return@launch
                                                    }
                                                    // A Private session or a gate switched on since the tap's capture changes the route: send nothing and say why.
                                                    val recheck = withContext(Dispatchers.IO) { TitleButtonRoute.capture(c, privateLiveForTitle()) }
                                                    if ((recheck as? TitleButtonRoute.Ready)?.route != route) {
                                                        titleNote = (recheck as? TitleButtonRoute.Unavailable)?.reason ?: c.getString(R.string.shared_destination_changed)
                                                        suggesting = false; return@launch
                                                    }
                                                    val epoch = history.policy().epoch
                                                    val result = withContext(Dispatchers.IO) {
                                                        TitleSuggester.serviceFor(c).suggest(route.copy(report = CleanupReport(UUID.randomUUID().toString(), TidyRun.privateNow(privateLiveForTitle()), epoch)), saved.text, NoteTitleLanguage.of(saved, LanguagePair.current(c) != null))
                                                    }
                                                    // A title typed or saved while the call ran counts: the suggestion then only offers itself as a chip.
                                                    suspend fun typedNow(): Boolean {
                                                        val now = history.entry(saved.id)
                                                        return now != null && (now.title.isNotBlank() && now.titleSource != TranscriptEntry.TITLE_SUGGESTED || title != now.title)
                                                    }
                                                    when {
                                                        result == null -> titleNote = c.getString(R.string.note_title_none)
                                                        typedNow() -> suggestion = result
                                                        history.applySuggestedTitle(saved.id, result, NoteLabels.hash(saved.text), epoch, overwriteSuggested = true) -> { title = result; ownTitle = result.trim() }
                                                        typedNow() -> suggestion = result
                                                        else -> titleNote = c.getString(R.string.note_title_changed)
                                                    }
                                                    suggesting = false
                                                }
                                                }
                                            },
                                            if (buttonDrawn) Modifier.testTag("suggest-title") else Modifier.alpha(0f).clearAndSetSemantics {}, enabled = !suggesting && titleRoute is TitleButtonRoute.Ready && text.isNotBlank(),
                                        ) { Text(stringResource(if (suggesting) R.string.note_suggesting else R.string.note_suggest_title)) }
                                        suggestion?.let { s ->
                                            ActionChip(
                                                {
                                                    scope.launch {
                                                        // Only the title is written, so no stale text from this screen can reach the note.
                                                        if (history.setTypedTitle(entry.id, s)) { title = s.trim(); ownTitle = s.trim(); suggestion = null } else titleNote = c.getString(R.string.note_title_save_failed)
                                                    }
                                                },
                                                { Text(stringResource(R.string.note_use_title, s)) }, Modifier.testTag("title-chip"),
                                            )
                                        }
                                    }
                                    // Only what a tap left (a note it wrote) is a line here. The reason the route is unavailable is not drawn: with no route there is no button to explain.
                                    if (titleNote.isNotBlank()) {
                                        Text(userText(c, titleNote), Modifier.testTag("title-note").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    SendConfirmLine(titleConfirm)
                                }
                                // The language tabs sit directly above the text; they change which version the text shows.
                                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                                    PolishedInTabs(
                                        c, history, entry.id, text, savedText, busy, { ownBusy = it }, { shownSaved(it) }, { message = it },
                                        privateSession = controller?.state?.value?.let { it.gatesPrivate } ?: false,
                                        source = entry.source,
                                        picked = pickedLanguage, onPickHandled = { pickedLanguage = null },
                                        activeVersionId = entry.activeVersionId,
                                    )
                                    val textLabel = stringResource(R.string.note_cd_text)
                                    DocumentField(
                                        text, { text = it },
                                        Modifier.heightIn(min = 72.dp).testTag("transcript-text")
                                            .semantics { contentDescription = textLabel },
                                        enabled = !busy, placeholder = stringResource(R.string.note_text_hint),
                                    )
                                }
                                // Save sits directly under the text and is drawn only while there are unsaved edits (a running save counts as one). A note nobody has touched
                                // shows no button. With nothing to show the group is left out whole, so it adds no gap of its own.
                                if (dirty || message.isNotBlank() || offers.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                                    if (dirty) {
                                        PrimaryButton(
                                            stringResource(if (busy) R.string.note_saving else R.string.note_save),
                                            { save() },
                                            Modifier.fillMaxWidth().testTag("note-save"), enabled = dirty && text.isNotBlank() && !busy,
                                        )
                                    } else if (offers.isNotEmpty()) {
                                        // The save just landed and offers dictionary words, which are tappable. Save keeps its room (drawn invisible, no semantics, no tag,
                                        // not enabled) so the offer does not rise under a finger that is still on Save. The message line above it is text and may move.
                                        PrimaryButton(
                                            stringResource(R.string.note_save), {}, Modifier.fillMaxWidth().alpha(0f).clearAndSetSemantics {}, enabled = false,
                                        )
                                    }
                                    if (message.isNotBlank()) {
                                        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (offers.isNotEmpty()) CorrectionCard(offers, c.appPrefs(), { offers = emptyList() })
                                }
                                Column(Modifier.testTag("note-meta"), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                                    Text(
                                        transcriptMeta(localizedContext(), entry, savedWords), style = MaterialTheme.typography.bodySmall.tabular(),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    SharedNoteStatus(c, entry.id, entry.source)
                                    SharedNotePlayerSlot(c, entry.id, entry.source, recording)
                                    if (cleanupNeedsRetry(entry.cleanupOutcome)) {
                                        Text(
                                            entry.cleanupWarning?.let { userText(c, it) } ?: stringResource(R.string.note_polish_unavailable),
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        // The two technical cards (how the text was transcribed, and the recognition facts) are one section that starts closed: most people never
                        // need them, and they made the page long. The content inside is the same as when each was a card of its own.
                        DocumentColumn(Modifier.fillMaxWidth()) {
                            LearnMoreSettings(Modifier.testTag("note-details"), label = stringResource(R.string.l10n_set_polish_details)) {
                                if (entry.speechSteps.isNotEmpty()) {
                                    Section(stringResource(R.string.note_how_title), style = GroupStyle.Primary) {
                                        CardBody(Modifier.testTag("how-transcribed"), spacing = Spacing.s8) {
                                            if (entry.mixed) {
                                                Text(
                                                    stringResource(R.string.note_how_mixed),
                                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            entry.speechSteps.forEach {
                                                Text(speechStepLine(localizedContext(), it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                }
                                Section(stringResource(R.string.note_recognition), style = GroupStyle.Primary) {
                                    val styleLine = polishStyleLine(localizedContext(), entry)
                                    ListRow(
                                        entry.provider.ifBlank { stringResource(R.string.note_speech_recognition) },
                                        supporting = recognitionMeta(localizedContext(), entry),
                                        divider = styleLine != null,
                                    )
                                    styleLine?.let { ListRow(stringResource(R.string.note_polishing), Modifier.testTag("polish-style-line"), supporting = it, divider = false) }
                                    // With versions, the Versions item of More options shows every earlier text, original included.
                                    if (versions.isEmpty()) {
                                        TextAction({ original = !original }) {
                                            Text(stringResource(if (original) R.string.note_hide_original else R.string.note_show_original))
                                        }
                                        if (original) {
                                            Text(entry.original, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (toolsOpen) {
            NoteToolsSheet({ toolsOpen = false }) {
                // As recognised only switches the saved note, so nothing typed and unsaved can be lost or mixed in.
                val studioNow = controller?.state?.collectAsState()?.value
                NoteTidyActions(
                    c, history, entry.id, entry.text, text, busy,
                    privateSession = studioNow?.let { it.gatesPrivate } ?: false,
                    tools = tools, source = entry.source, onLeaveReview = { toolsOpen = false },
                    leadingChip = {
                        ActionChip(
                            {
                                if (busy) return@ActionChip
                                scope.launch {
                                    ownBusy = true
                                    runCatching { history.useRaw(entry.id) }
                                        .onSuccess { next ->
                                            if (next != null) { shownSaved(next.text); message = c.getString(R.string.note_now_using_recognised) }
                                            else message = c.getString(R.string.note_nothing_back)
                                        }
                                        .onFailure { message = if (it is VersionKeepException) userText(c, VersionKeepException.MESSAGE) else c.getString(R.string.note_switch_failed) }
                                    ownBusy = false
                                }
                            },
                            { Text(stringResource(R.string.note_as_recognised)) }, Modifier.testTag("as-recognised"),
                            enabled = !busy && text == entry.text && entry.original.isNotBlank() && entry.text != entry.original,
                        )
                    },
                )
                // Polish in a chosen language: the row only opens the language list. Picking one saves its tab; the panel under the tabs holds the one button that sends.
                ListRow(
                    stringResource(R.string.polish_add_language),
                    Modifier.testTag("tools-polish-language").alpha(if (busy) 0.38f else 1f).semantics { if (busy) disabled() },
                    leadingIcon = Icons.Rounded.Language,
                    onClick = if (busy) null else { { toolsOpen = false; languageOpen = true } },
                    trailing = { Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    divider = false,
                )
                // The rewrite also reads the Private session switch itself at call time.
                TextTools(
                    c, text, { external(it) }, privateSession = false, originalText = entry.original, savedText = savedText,
                    tools = tools, source = entry.source,
                    base = {
                        withContext(Dispatchers.IO) { history.entry(entry.id)?.let { DraftBase(it.text, it.original, history.policy().epoch) } }
                    },
                    keep = { draft, style, model, base ->
                        if (busy) return@TextTools c.getString(R.string.note_tool_wait)
                        ownBusy = true
                        try {
                            val kept = history.keepRewrite(entry.id, draft, style, model, NoteLabels.hash(base.text), NoteLabels.hash(base.raw), base.epoch)
                            if (kept != null) { shownSaved(kept.text); null } else c.getString(R.string.note_keep_changed)
                        } catch (e: CancellationException) { throw e }
                        catch (e: VersionKeepException) { userText(c, VersionKeepException.MESSAGE) }
                        catch (e: Exception) { c.getString(R.string.note_keep_failed) }
                        finally { ownBusy = false }
                    },
                )
            }
        }
        if (languageOpen) LanguageSheet({ languageOpen = false }, { code -> languageOpen = false; pickedLanguage = code })
        // The recording is read again after a restore, so the sheet opens once it is back.
        recording?.takeIf { rerunning }?.let { record ->
            TranscribeAgainSheetFor(c, record, entry.source, { rerunning = false }) { override ->
                rerunning = false
                leave {
                    if (!recorderFree()) return@leave
                    controller?.recover(record, override, entry.id)
                    // Like the audio only view: the take runs in Studio, so the note closes first and Back does not return to a stale copy.
                    close()
                    navigate(Routes.STUDIO)
                }
            }
        }
        if (showVersions && versions.isNotEmpty()) {
            VersionsDialog(
                versions, entry.activeVersionId, { showVersions = false }, canUse = !busy,
                onUse = { version ->
                    showVersions = false
                    if (text != entry.text) switching = version else switchTo(version)
                },
            )
        }
        switching?.let { version ->
            // The Versions dialog's Use this version sits where this confirm lands, so the confirm waits out the double tap timeout too.
            val armed = rememberArmedAfterTap()
            AdaptiveAlertDialog(
                onDismissRequest = { switching = null },
                title = { Text(stringResource(R.string.note_switch_title)) },
                text = { Text(stringResource(R.string.note_switch_body)) },
                confirmButton = { TextButton({ switching = null; switchTo(version) }, Modifier.testTag("switch-confirm"), enabled = armed) { Text(stringResource(R.string.note_switch_use)) } },
                dismissButton = { TextButton({ switching = null }) { Text(stringResource(R.string.note_unsaved_keep)) } },
            )
        }
        leaving?.let { away ->
            // The tap that asked can be the first of a double tap, and either answer acts on the note.
            val armed = rememberArmedAfterTap()
            AdaptiveAlertDialog(
                onDismissRequest = { leaving = null },
                title = { Text(stringResource(R.string.note_unsaved_title)) },
                text = { Text(stringResource(R.string.note_unsaved_body)) },
                confirmButton = {
                    TextButton({ leaving = null; save(away) }, Modifier.testTag("unsaved-save"), enabled = armed && text.isNotBlank() && !busy) { Text(stringResource(R.string.note_unsaved_save)) }
                },
                dismissButton = {
                    Row {
                        TextButton({ leaving = null }, Modifier.testTag("unsaved-keep")) { Text(stringResource(R.string.note_unsaved_keep)) }
                        TextButton({ leaving = null; away() }, Modifier.testTag("unsaved-discard"), enabled = armed) { Text(stringResource(R.string.note_unsaved_discard)) }
                    }
                }, protectTaps = true
            )
        }
        if (deleting) {
            // The recording is read off the main thread: the server choice shows when its manifest names a server and no other note uses the audio.
            val facts by produceState<NoteDeletion.Facts?>(null, entry.id) { value = NoteDeletion.facts(c, entry.id, history) }
            var alsoServer by remember { mutableStateOf(false) }
            var refusal by remember { mutableStateOf<DeleteRefusal?>(null) }
            var working by remember { mutableStateOf(false) }
            val phoneOnly = remember { PhoneOnly.isOn(c) }
            // The menu's Delete item sits where this dialog's button can land, so the confirm waits out the double tap timeout (as the send buttons do).
            val armed = rememberArmedAfterTap()
            NoteDeleteDialog(
                offerServer = facts?.offerServer == true, alsoServer = alsoServer, refusal = refusal, enabled = facts != null && !working && armed, working = working,
                onAlsoServer = { if (armed) { alsoServer = it; refusal = null } },
                sharedAudio = facts?.shared == true, uncheckedAudio = facts?.unchecked == true, serverWaits = phoneOnly,
                onConfirm = {
                    working = true
                    scope.launch {
                        // delete() reads the recording again, so a first upload that began after the dialog opened is still deleted.
                        runCatching { NoteDeletion.delete(c, entry.id, alsoServer, controller?.state?.value ?: RecordingRuntime.peek()?.state?.value, history) }
                            .onSuccess { result -> if (result == null) { close(); afterDelete() } else { refusal = result; working = false } }
                            .onFailure { message = c.getString(R.string.note_delete_failed); deleting = false }
                    }
                },
                onDismiss = { deleting = false },
            )
    }
}
