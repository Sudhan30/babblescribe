@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.FlowRow

import dev.sudharsana.babbleflow.ui.components.ActionChip
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog

import android.content.Context
import dev.sudharsana.babbleflow.ui.components.localizedContext
import androidx.compose.ui.platform.LocalContext
import java.util.TimeZone
import java.util.Date
import java.time.ZonedDateTime
import java.text.DateFormat
import android.content.SharedPreferences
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
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.components.topBarLift
import dev.sudharsana.babbleflow.ui.components.CardSlice
import dev.sudharsana.babbleflow.ui.components.dialogNavigationBarsInsets
import dev.sudharsana.babbleflow.ui.components.dialogNavigationBarsPadding
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.ChoiceChip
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

/** Title, else the whole first line; the row ellipsizes it at two lines instead of cutting mid-word. */
internal fun notePreview(c: Context, entry: TranscriptEntry): String =
    entry.title.ifBlank { entry.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(240) ?: c.getString(R.string.untitled_dictation) }

/** The time of day in the phone's own style ("14:02" or "2:02 PM"), the same one the Speech flow screens use. */
internal fun clockText(moment: ZonedDateTime): String =
    DateFormat.getTimeInstance(DateFormat.SHORT, Locale.getDefault()).apply { timeZone = TimeZone.getTimeZone(moment.zone) }.format(Date.from(moment.toInstant()))

/** Day and month in the phone's language and order ("20 Oct", "10月20日", "20 окт."). */
internal fun shortDayText(day: LocalDate): String =
    DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), "dMMM"), Locale.getDefault()).format(day)

/** "14:02 · 1:24 · English". Duration and language drop out when unknown. */
internal fun historyMeta(c: Context, entry: TranscriptEntry, zone: ZoneId = ZoneId.systemDefault(), withDate: Boolean = false): String {
    val time = Instant.ofEpochMilli(entry.createdAt).atZone(zone)
    // Under a day heading the day is already said; under Pinned there is no day, so the date comes with the time.
    val parts = mutableListOf(if (withDate) shortDayText(time.toLocalDate()) + " · " + clockText(time) else clockText(time))
    if (entry.durationMs > 0) parts += recordingTime(entry.durationMs)
    val languages = entry.languages.filter { it != "und" }.joinToString(" + ") { TranscriptWords.languageName(c, it) }
    if (languages.isNotBlank()) parts += languages
    return parts.joinToString(" · ")
}

/** "Today", "Yesterday", then "Mon 20 Oct" (with the year once it is not this year). */
internal fun historyDayLabel(c: Context, day: LocalDate, today: LocalDate = LocalDate.now()): String = when {
    day == today -> c.getString(R.string.day_today)
    day == today.minusDays(1) -> c.getString(R.string.day_yesterday)
    else -> DateTimeFormatter.ofPattern(
        android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), if (day.year == today.year) "EEEdMMM" else "EEEdMMMyyyy"), Locale.getDefault(),
    ).format(day)
}

@Composable internal fun HistoryScreen(
    c: Context,
    prefs: SharedPreferences,
    history: TranscriptRepository,
    entries: List<TranscriptEntry>,
    score: WeeklyScorecard,
    loading: Boolean,
    error: String,
    navigate: (String) -> Unit,
    /** The join of notes, audio and meetings. Null shows note rows only (the first build has not run, or a test without stores). */
    index: NotesIndexHolder? = null,
    /** Whether Share audio in is on in this build. The Shared audio chip shows only then. */
    shareAudioEnabled: Boolean = c.resources.getBoolean(R.bool.share_audio_enabled),
    /** The empty state's Record a thought: starts and locks a take in place through the app's quick take gate, as Home's button does. */
    onRecord: () -> Unit = {},
    /** How many notes are stored but will not open, so are not in [entries]. */
    unreadable: Int = 0,
) {
    var search by rememberSaveable { mutableStateOf("") }
    // Remembered for the session only: it survives rotation but is never written to storage.
    var chipName by rememberSaveable { mutableStateOf(NotesFilter.ALL.name) }
    val chip = NotesFilter.entries.firstOrNull { it.name == chipName }?.takeIf { it != NotesFilter.SHARED || shareAudioEnabled } ?: NotesFilter.ALL
    // A note requested from outside the list (Insights, a theme, the floating mic) opens as its own page, once.
    LaunchedEffect(Unit) { OpenNote.takeList(); OpenNote.take()?.let { navigate(Routes.note(it)) } }
    val none = remember { MutableStateFlow<List<NoteRow>?>(null) }
    val noError = remember { MutableStateFlow<NotesIndexError?>(null) }
    val indexed by (index?.rows ?: none).collectAsState()
    val indexError by (index?.error ?: noError).collectAsState()
    LaunchedEffect(index) { index?.refresh() }
    val rows = remember(entries, indexed) { NotesRows.overlay(entries, indexed) }
    val filtered = remember(rows, search, chip) { NotesRows.filter(rows, search, chip) }
    val items = remember(filtered) { NotesRows.items(NotesRows.group(filtered)) }
    val shareRows = rememberShareJobRows(c)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val reduced = rememberReducedMotion()
    // Pin and Unpin share one path for the swipe and the TalkBack action. A row without a note has nothing to pin.
    val togglePin: (NoteRow) -> Unit = { row ->
        val note = row.note
        if (note != null) scope.launch { runCatching { history.pin(note.id, !row.pinned) } }
    }
    fun open(row: NoteRow) {
        val meeting = row.meeting
        navigate(if (meeting != null) Routes.meetingView(meeting.noteId) else Routes.note(row.note?.id ?: row.recordingId ?: row.key))
    }

    Column(Modifier.fillMaxSize()) {
        AppTopBar(stringResource(R.string.notes_title))
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().topBarLift(listState), listState,
            contentPadding = PaddingValues(start = Spacing.gutter, end = Spacing.gutter, top = Spacing.s16, bottom = Spacing.s24),
        ) {
            item(key = "search", contentType = "search") {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    FormField(
                        stringResource(R.string.notes_search_hint), search, { search = it },
                        singleLine = true, leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = if (search.isNotEmpty()) ({
                            IconButton({ search = "" }, Modifier.testTag("search-clear")) { Icon(Icons.Rounded.Close, stringResource(R.string.notes_search_clear)) }
                        }) else null,
                    )
                    // A chip shows only when it has notes (and the chosen one always shows); with nothing to choose between there is no row.
                    val chips = if (rows.isNotEmpty()) NotesFilter.shown(rows, chip, shareAudioEnabled) else emptyList()
                    if (chips.isNotEmpty()) NotesFilterChips(chips, chip) { chipName = it.name }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline)
                    UnreadableNotesLine(unreadable, "notes-unreadable")
                    // A fixed sentence on purpose: a store error can name a file or hold text, so it is never shown or logged.
                    if (indexError != null) {
                        Text(
                            stringResource(R.string.notes_index_error), Modifier.testTag("notes-index-error"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            // Shared voice notes that are running, waiting, paused or failed, with Cancel, Continue, Retry and Dismiss. No row when there is none.
            if (shareRows.isNotEmpty()) item(key = "share-jobs", contentType = "share-jobs") {
                ShareJobsSection(shareRows, { action, id -> ShareJobRows.perform(c, action, id) }, Modifier.padding(top = Spacing.section))
            }
            // Emitted only when it has something to say, so an empty status adds no gap (the Column it replaces added none either).
            if (error.isNotBlank() || (!loading && filtered.isEmpty()) || (search.isNotBlank() && filtered.isNotEmpty())) item(key = "status", contentType = "status") {
                Column(Modifier.padding(top = Spacing.section)) {
                    when {
                        error.isNotBlank() -> EmptyState(stringResource(R.string.history_error_safe, error), icon = null)
                        loading || filtered.isNotEmpty() -> Unit
                        // "No notes yet" would be untrue while stored notes will not open; the line above says so.
                        rows.isEmpty() && unreadable > 0 -> Unit
                        rows.isEmpty() -> EmptyState(
                            stringResource(R.string.history_empty_body),
                            title = stringResource(R.string.quick_widget_no_notes), icon = Icons.Rounded.Mic, tone = SectionTone.CAPTURE,
                            action = { PrimaryButton(stringResource(R.string.insx_empty_none_action), onRecord, Modifier.testTag("notes-empty-record")) },
                        )
                        chip != NotesFilter.ALL && search.isBlank() -> EmptyState(
                            stringResource(R.string.notes_filter_empty), icon = Icons.Rounded.SearchOff,
                            action = { SecondaryButton(stringResource(R.string.notes_filter_show_all), { chipName = NotesFilter.ALL.name }, Modifier.testTag("filter-show-all")) },
                        )
                        else -> EmptyState(
                            stringResource(R.string.history_no_match), icon = Icons.Rounded.SearchOff,
                            action = { SecondaryButton(
                                stringResource(if (chip != NotesFilter.ALL) R.string.notes_filter_show_all else R.string.notes_search_clear),
                                { search = ""; chipName = NotesFilter.ALL.name }, Modifier.testTag("search-clear-action"),
                            ) },
                        )
                    }
                    if (search.isNotBlank() && filtered.isNotEmpty()) {
                        Text(
                            pluralStringResource(R.plurals.notes_match, filtered.size, filtered.size),
                            Modifier.padding(bottom = Spacing.s8).testTag("history-match-count"),
                            style = MaterialTheme.typography.bodySmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(items, key = { it.key }, contentType = { if (it is NotesRows.Item.Heading) "heading" else "row" }) { item ->
                // Rows that are added, removed or moved animate; under reduce motion the specs are null and nothing moves.
                val move = Modifier.animateItem(
                    fadeInSpec = BabbleMotion.listItem(reduced), placementSpec = BabbleMotion.listItem(reduced), fadeOutSpec = BabbleMotion.listItem(reduced),
                )
                when (item) {
                    is NotesRows.Item.Heading ->
                        Box(move) { DayHeader(if (item.pinned) stringResource(R.string.notes_pinned) else historyDayLabel(localizedContext(), item.day!!), first = item.first) }
                    is NotesRows.Item.Line -> SwipeToPinRow(item.row, move, onToggle = { togglePin(item.row) }) {
                        CardSlice(item.first, item.last) { NotesListRow(item.row, onOpen = { open(item.row) }, onTogglePin = { togglePin(item.row) }) }
                    }
                }
            }
            if (rows.isNotEmpty()) {
                item(key = "learn-more", contentType = "learn-more") {
                    Column(Modifier.fillMaxWidth().padding(top = Spacing.section), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                        Text(stringResource(R.string.history_learn_summary), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LearnMoreSettings(stringResource(R.string.history_learn_detail))
                    }
                }
            }
        }
    }
}

/** How many stored notes would not open, on every screen that lists or counts notes. Nothing when all of them opened. */
@Composable internal fun UnreadableNotesLine(count: Int, tag: String) {
    if (count > 0) Text(
        pluralStringResource(R.plurals.notes_unreadable, count, count), Modifier.testTag(tag),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Quick filters under the search field: single select, wrapping at large text. FilterChip keeps the 48 dp target and exposes the selected state to TalkBack. [chips] is what [NotesFilter.shown] chose. */
@Composable private fun NotesFilterChips(chips: List<NotesFilter>, chosen: NotesFilter, onChoose: (NotesFilter) -> Unit) {
    val label = mapOf(
        NotesFilter.ALL to stringResource(R.string.notes_filter_all), NotesFilter.PINNED to stringResource(R.string.notes_pinned),
        NotesFilter.MEETINGS to stringResource(R.string.notes_filter_meetings), NotesFilter.SHARED to stringResource(R.string.notes_filter_shared),
    )
    val group = stringResource(R.string.notes_filter_group)
    FlowRow(
        Modifier.fillMaxWidth().semantics { contentDescription = group }.testTag("notes-filter-chips"),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s4),
    ) {
        chips.forEach { f ->
            ChoiceChip(label.getValue(f), f == chosen, { onChoose(f) }, Modifier.heightIn(min = 48.dp).testTag("notes-filter-${f.name.lowercase()}"))
        }
    }
}

/**
 * Swipe from start to end to pin or unpin a note row. Only a row with a note can be pinned: an audio only take or a meeting has no
 * swipe at all. The row springs back and the list animates it to its new group, so the swipe never leaves it half way. The
 * background names the action in words and an icon, and the same action is a custom action on the row for TalkBack.
 */
@Composable private fun SwipeToPinRow(row: NoteRow, modifier: Modifier, onToggle: () -> Unit, content: @Composable () -> Unit) {
    if (row.note == null) { Box(modifier) { content() }; return }
    val toggle by rememberUpdatedState(onToggle)
    val state = rememberSwipeToDismissBoxState(
        confirmValueChange = { target -> if (target == SwipeToDismissBoxValue.StartToEnd) toggle(); false },
    )
    val label = stringResource(if (row.pinned) R.string.notes_action_unpin else R.string.notes_action_pin)
    SwipeToDismissBox(
        state = state, modifier = modifier.testTag("swipe-${row.key}"),
        enableDismissFromEndToStart = false,
        backgroundContent = {
            if (state.dismissDirection == SwipeToDismissBoxValue.StartToEnd) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = Spacing.s16),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.PushPin, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        content = { content() },
    )
}

@Composable private fun RowArrow() {
    Icon(
        Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable private fun DayHeader(label: String, first: Boolean) {
    Text(
        label, Modifier.fillMaxWidth().padding(top = if (first) Spacing.section else Spacing.s24, bottom = Spacing.s8).semantics { heading() },
        style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface,
    )
}

/** The words a row without words shows as its title, never the stored English message. */
@Composable internal fun rowStateLabel(state: RowState): String = stringResource(rowStateLabelRes(state))

internal fun rowStateLabelRes(state: RowState): Int = when (state) {
    RowState.NOT_TRANSCRIBED -> R.string.notes_state_not_transcribed
    RowState.WORKING -> R.string.notes_state_working
    RowState.INTERRUPTED -> R.string.notes_state_interrupted
}

/** The action a row without words offers when opened: Try again, Continue, or none while it is still working. */
internal fun rowActionLabelRes(state: RowState): Int? = when (state) {
    RowState.NOT_TRANSCRIBED -> R.string.notes_action_try_again
    RowState.INTERRUPTED -> R.string.notes_action_continue
    RowState.WORKING -> null
}

/**
 * One take in the list. It is one TalkBack stop: its description says the title or the state, the action a row without words offers,
 * whether it has audio, whether it is a meeting, and whether it is pinned. The marks are drawn without a description of their own
 * and no second button sits in the row, so nothing splits it into several stops. A row without a note has no pin and no copy.
 */
@Composable private fun NotesListRow(row: NoteRow, onOpen: () -> Unit, onTogglePin: () -> Unit = {}) {
    val note = row.note
    val state = row.state
    val title = when {
        note != null -> notePreview(localizedContext(), note)
        state != null -> rowStateLabel(state)
        else -> stringResource(R.string.notes_meeting)
    }
    val supporting = when {
        note != null -> historyMeta(localizedContext(), note, withDate = row.pinned)
        // The day heading above already names the date: time only, unless the row sits under Pinned.
        row.recording != null -> listOf(if (row.pinned) historyDate(row.recording.createdAt) else historyTime(row.recording.createdAt), recordingTime(row.recording.durationMs)).joinToString(" · ")
        else -> historyDate(row.sortTime)
    }
    val action = state?.let(::rowActionLabelRes)?.let { stringResource(it) }
    val audio = stringResource(R.string.notes_cd_audio)
    val meeting = stringResource(R.string.notes_meeting)
    val pinned = stringResource(R.string.notes_cd_pinned)
    val pinLabel = stringResource(if (row.pinned) R.string.notes_action_unpin else R.string.notes_action_pin)
    val description = listOfNotNull(
        title, action, if (row.hasAudio) audio else null, if (row.meeting != null) meeting else null, if (row.pinned) pinned else null,
    ).joinToString(". ")
    ListRow(
        title,
        Modifier.testTag(row.note?.let { "transcript-${it.id}" } ?: "take-${row.recordingId}")
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (row.note != null) customActions = listOf(CustomAccessibilityAction(pinLabel) { onTogglePin(); true })
            },
        supporting = supporting,
        onClick = onOpen,
        supportingMaxLines = 2,
        titleMaxLines = 2,
        trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalAlignment = Alignment.CenterVertically) {
                if (action != null) {
                    // Quiet on purpose: the whole row is the tap target, so this word is a label, not a button.
                    Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (row.meeting != null) {
                    Icon(Icons.Rounded.Groups, null, Modifier.size(20.dp).testTag("mark-meeting"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (row.hasAudio) {
                    Icon(Icons.Rounded.GraphicEq, null, Modifier.size(20.dp).testTag("mark-audio"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    )
}

internal fun historyTime(time: Long): String = clockText(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

internal fun historyDate(time: Long): String {
    val moment = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
    return shortDayText(moment.toLocalDate()) + " · " + clockText(moment)
}

/** "14 Oct · 14:02 · 1:24 · 112 words · Clean dictation". */
internal fun transcriptMeta(c: Context, entry: TranscriptEntry, words: Int = entry.words): String {
    val parts = mutableListOf(historyDate(entry.createdAt), recordingTime(entry.durationMs), wordsLabel(c, words))
    when (entry.cleanupOutcome) {
        "cleaned" -> parts += c.getString(R.string.insy_cleanup_polished)
        "partial" -> parts += c.getString(R.string.insy_cl_partial)
    }
    if (entry.snippetsUsed > 0) parts += c.resources.getQuantityString(R.plurals.l10n_st_snippets_used, entry.snippetsUsed, entry.snippetsUsed)
    // Light cleanup is the default and adds nothing, so existing notes read as before.
    if (entry.cleanupOutcome in setOf("cleaned", "partial", "empty")) entry.cleanupStyle?.takeIf { it != PolishStyles.LIGHT }?.let {
        // "Polished" with the Polished style is one fact. Decided on the stored values: the two words differ in some languages.
        if (!(entry.cleanupOutcome == "cleaned" && it == PolishStyles.POLISHED)) parts += PolishStyles.displayName(c, it)
    }
    return parts.joinToString(" · ")
}

/** "First saved", "Transcribed", "Transcribed again", "Polished", "Your edit", "Your edited pages", "Rewritten · Email", "As recognised", "Made concise". */
internal fun versionKindLabel(c: Context, version: NoteVersion, all: List<NoteVersion>): String = when {
    version.baseline -> c.getString(R.string.version_first_saved)
    // A meeting's transcript with speaker labels (ADR-011): "With speakers · Groq whisper-large-v3", the speech step that wrote the words.
    version.kind == VersionKind.TRANSCRIPTION && version.speech?.speechMode == "meeting_speakers" ->
        listOfNotNull(c.getString(R.string.version_with_speakers), version.speech.provider.takeIf { it.isNotBlank() }?.let { p -> listOfNotNull(p, version.speech.model.takeIf { it.isNotBlank() }).joinToString(" ") }).joinToString(" · ")
    version.kind == VersionKind.TRANSCRIPTION ->
        if (all.takeWhile { it.id != version.id }.any { it.kind == VersionKind.TRANSCRIPTION && !it.baseline }) c.getString(R.string.version_transcribed_again) else c.getString(R.string.version_transcribed)
    version.kind == VersionKind.POLISH -> c.getString(R.string.insy_cleanup_polished)
    version.kind == VersionKind.EDIT -> c.getString(if (version.fromParts) R.string.version_your_edited_pages else R.string.version_your_edit)
    else -> VersionStyle.label(version.style)
}

private val POLISHED_OUTCOMES = setOf("cleaned", "partial", "empty")

/** "Polishing style: Light cleanup" for a note whose text polishing produced; absent style means Light (ADR-009 section 7). Null otherwise. */
internal fun polishStyleLine(c: Context, entry: TranscriptEntry): String? =
    if (entry.cleanupOutcome in POLISHED_OUTCOMES) c.getString(R.string.polish_style_line, PolishStyles.displayName(c, entry.cleanupStyle ?: PolishStyles.LIGHT)) else null

/** The same line under a polish or transcription version whose text came from polishing. Rewrite and edit versions have none. */
internal fun versionStyleLine(c: Context, version: NoteVersion): String? {
    val polished = version.kind == VersionKind.POLISH || (version.kind == VersionKind.TRANSCRIPTION && version.polish?.outcome in POLISHED_OUTCOMES)
    return if (polished && version.kind != VersionKind.REWRITE) c.getString(R.string.polish_style_line, PolishStyles.displayName(c, version.style ?: PolishStyles.LIGHT)) else null
}

/** "today 14:02", "yesterday 09:30", "Mon 20 Oct 14:02". */
internal fun versionTime(c: Context, time: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val moment = Instant.ofEpochMilli(time).atZone(zone)
    val clock = clockText(moment)
    val day = moment.toLocalDate()
    return when (day) {
        today -> c.getString(R.string.day_today_at, clock)
        today.minusDays(1) -> c.getString(R.string.day_yesterday_at, clock)
        else -> "${historyDayLabel(c, day, today)} $clock"
    }
}

private fun versionOrigin(version: NoteVersion): List<String> =
    listOf(version.speech?.provider.orEmpty(), version.speech?.model.orEmpty()).filter { it.isNotBlank() }

/** Every earlier version, newest first, each with Use this version and Show recognition. */
@Composable internal fun VersionsDialog(
    versions: List<NoteVersion>, activeId: String?, onDismiss: () -> Unit, canUse: Boolean, onUse: (NoteVersion) -> Unit,
) {
    var recognition by remember { mutableStateOf(emptySet<String>()) }
    EditorialDialog(stringResource(R.string.note_versions), onDismiss, stringResource(R.string.versions_done), onDismiss, Modifier.testTag("versions-sheet"), dismissText = null) {
        versions.asReversed().forEachIndexed { index, version ->
            val active = version.id == activeId
            if (index > 0) HorizontalDivider(Modifier.padding(vertical = Spacing.s8).testTag("version-divider-$index"), color = BabbleScribe.colors.hairline)
            Column(Modifier.fillMaxWidth().testTag("version-${version.id}"), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Text(
                    versionKindLabel(localizedContext(), version, versions) + if (active) " · " + stringResource(R.string.versions_in_use) else "",
                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface,
                )
                val words = TranscriptWords.count(version.text)
                Text(
                    (versionOrigin(version) + versionTime(localizedContext(), version.createdAt) + wordsLabel(localizedContext(), words)).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                versionStyleLine(localizedContext(), version)?.let {
                    Text(it, Modifier.testTag("version-style-${version.id}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    version.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (version.id in recognition) {
                    Text(version.raw.ifBlank { stringResource(R.string.versions_no_recognition) }, style = MaterialTheme.typography.bodyMedium)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    if (!active) TextAction({ onUse(version) }, Modifier.testTag("use-${version.id}"), enabled = canUse) { Text(stringResource(R.string.note_switch_use)) }
                    TextAction({ recognition = if (version.id in recognition) recognition - version.id else recognition + version.id }) {
                        Text(stringResource(if (version.id in recognition) R.string.versions_hide_recognition else R.string.versions_show_recognition))
                    }
                }
            }
        }
    }
}

internal fun recognitionMeta(c: Context, entry: TranscriptEntry): String {
    val model = MODEL_CATALOG.firstOrNull { it.archive == entry.model }?.name ?: entry.model
    val languages = entry.languages.joinToString(" + ") { TranscriptWords.languageName(c, it) }
    return listOf(model, languages).filter { it.isNotBlank() }.joinToString(" · ")
}

/** One plain text line of the "How this was transcribed" trace. The stored reason and failure codes stay as they are; only the words shown follow the phone's language. */
internal fun speechStepLine(c: Context, row: SpeechStepRow): String {
    val part = if (row.chunkFrom == row.chunkTo) c.getString(R.string.trace_part, row.chunkFrom) else c.getString(R.string.trace_parts, row.chunkFrom, row.chunkTo)
    val result = when (row.outcome) {
        SpeechStepRow.OK -> c.getString(R.string.trace_done, row.ms / 1000.0)
        SpeechStepRow.SKIPPED -> c.getString(R.string.trace_skipped, skipLabel(c, row.failure))
        SpeechStepRow.WAITED -> c.getString(R.string.trace_waited, row.ms / 1000.0)
        else -> failedLine(c, row).let { if (row.maybePaid) c.getString(R.string.trace_charged, it) else it }
    }
    return listOf(part, row.profile, row.model.takeIf { it.isNotBlank() }, result).filterNotNull().joinToString(" · ")
}

private fun failedLine(c: Context, row: SpeechStepRow): String =
    row.status?.let { c.getString(R.string.trace_failed_http, failureLabel(c, row.failure), it) } ?: c.getString(R.string.trace_failed, failureLabel(c, row.failure))

internal fun skipLabel(c: Context, reason: String?): String = c.getString(when (reason) {
    "disabled" -> R.string.trace_skip_disabled
    "private_take" -> R.string.trace_skip_private_take
    "cloud_off" -> R.string.trace_skip_cloud_off
    "private_address" -> R.string.trace_skip_private_address
    "setup" -> R.string.trace_skip_setup
    "setup_phone" -> R.string.trace_skip_setup_phone
    "language" -> R.string.trace_skip_language
    "model_language" -> R.string.trace_skip_model_language
    "too_long" -> R.string.trace_skip_too_long
    else -> R.string.trace_skip_other
})

internal fun failureLabel(c: Context, kind: String?): String = c.getString(when (kind) {
    "OFFLINE" -> R.string.trace_fail_offline
    "KEY_REJECTED" -> R.string.trace_fail_key_rejected
    "QUOTA_EXHAUSTED" -> R.string.trace_fail_quota
    "RATE_LIMITED" -> R.string.trace_fail_rate_limited
    "TOO_LONG" -> R.string.trace_fail_too_long
    "BAD_REQUEST" -> R.string.trace_fail_bad_request
    "SERVER_ERROR" -> R.string.trace_fail_server_error
    "DEADLINE_OR_BAD_RESPONSE" -> R.string.trace_fail_no_answer
    "EMPTY" -> R.string.trace_fail_empty
    "CANCELLED" -> R.string.trace_fail_cancelled
    "NO_LANGUAGE_MODEL" -> R.string.trace_fail_no_language_model
    else -> R.string.trace_fail_unknown
})
