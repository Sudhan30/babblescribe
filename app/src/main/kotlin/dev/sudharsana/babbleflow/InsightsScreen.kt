@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.topBarLift
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.foundation.layout.FlowRow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.TrendingDown
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.components.DisclosureRow
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.ChartBar
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InsightsChart
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

// Rounded mobile typing average from https://userinterfaces.aalto.fi/typing37k/.
internal const val DEFAULT_TYPING_WPM = 36

internal fun count(value: Long): String = NumberFormat.getIntegerInstance().format(value)

private fun percent(part: Int, whole: Int): String = "${(part * 100f / whole.coerceAtLeast(1)).roundToLong()}%"

internal fun takesLabel(c: Context, takes: Int): String = c.resources.getQuantityString(R.plurals.insx_takes, takes, takes)

private fun daysLabel(c: Context, days: Int): String = c.resources.getQuantityString(R.plurals.insx_days, days, days)

private enum class InsightEdit { GOAL, TYPING }

/**
 * Insights for the chosen grain, period and filters. [now] and [zone] default to the real clock; tests pass fixed values.
 */
@Composable internal fun InsightsScreen(
    c: Context, prefs: SharedPreferences, entries: List<TranscriptEntry>, revision: Int,
    loading: Boolean, error: String, navigate: (String) -> Unit, now: Instant? = null, zone: ZoneId = ZoneId.systemDefault(),
    /** The empty state's Record a thought: starts and locks a take in place through the app's quick take gate, as Home's button does. */
    onRecord: () -> Unit = {},
) {
    var selection by rememberSaveable { mutableStateOf(InsightGrain.WEEK.name) }
    val grain = InsightGrain.parse(selection)
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable(stateSaver = InsightFilterSaver) { mutableStateOf(InsightFilter()) }
    var filtersOpen by rememberSaveable { mutableStateOf(false) }

    // The previous figures stay on screen while a new calculation runs. A preference change bumps [revision]
    // many times a second at worst, and blanking the page each time made the screen flicker.
    var hidden by remember { mutableStateOf(prefs.getStringSet(HIDDEN_WORDS_KEY, null).orEmpty().toSet()) }
    var showHidden by remember { mutableStateOf(false) }
    fun setHidden(next: Set<String>) {
        hidden = next
        prefs.edit().putStringSet(HIDDEN_WORDS_KEY, next).apply()
    }

    var recap by remember { mutableStateOf<InsightRecap?>(null) }
    var dismissedWeek by remember { mutableStateOf(prefs.getString(InsightRecap.DISMISSED_KEY, null)) }
    LaunchedEffect(entries, hidden, revision) {
        recap = withContext(Dispatchers.Default) { InsightRecap.calculate(entries, now ?: Instant.now(), zone, hidden) }
    }

    // Kept across a grain switch so the page stays mounted; [calculating] says the figures on screen are for another grain until the new ones land.
    var stats by remember { mutableStateOf<InsightStats?>(null) }
    LaunchedEffect(entries, grain, offset, filter, hidden, revision) {
        stats = withContext(Dispatchers.Default) { Insights.calculate(entries, grain, now ?: Instant.now(), zone, offset, filter, hidden, c) }
    }
    val calculating = stats?.grain != grain

    var editing by remember { mutableStateOf<InsightEdit?>(null) }
    var input by remember { mutableStateOf("") }
    var inputError by remember { mutableStateOf("") }
    val typing = prefs.getInt("insights_typing_wpm", DEFAULT_TYPING_WPM)
    val goal = prefs.getInt("weekly_word_goal", 1000)

    fun edit(kind: InsightEdit, initial: String) {
        input = initial
        inputError = ""
        editing = kind
    }

    val scroll = rememberScrollState()
    Column(
        Modifier.topBarLift(scroll).fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = Spacing.gutter).padding(top = Spacing.s16, bottom = Spacing.s24),
        verticalArrangement = Arrangement.spacedBy(Spacing.section),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
            recap?.takeIf { it.weekKey != dismissedWeek }?.let { card ->
                RecapCard(
                    card,
                    onDismiss = {
                        dismissedWeek = card.weekKey
                        prefs.edit().putString(InsightRecap.DISMISSED_KEY, card.weekKey).apply()
                    },
                    navigate = navigate,
                    onShare = { TranscriptActions.share(c, it, c.getString(R.string.insx_share_recap)) },
                )
            }
            GrainSwitcher(grain) {
                selection = it.name
                offset = 0
            }
            stats?.takeIf { !calculating }?.let { s ->
                if (grain != InsightGrain.ALL) PeriodStepper(s, grain, { offset = (s.offset + 1) }, { offset = (s.offset - 1).coerceAtLeast(0) })
                FilterBar(s.options, filter, filtersOpen, { filtersOpen = !filtersOpen }, { filter = it })
            }
            if (loading || calculating) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline,
                )
            }
        }
        val s = stats
        when {
            error.isNotBlank() -> Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Text(error, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
                MutedText(stringResource(R.string.insx_error_history))
            }
            // Dimmed, not removed, while the figures for a new grain are worked out, so the page does not flash.
            s != null -> Box(Modifier.alpha(if (calculating) 0.4f else 1f)) {
                InsightsBody(
                    c, s, typing, goal, navigate, onRecord, onClearFilters = { filter = InsightFilter() },
                    hidden = hidden, onHide = { setHidden(hidden + it) }, onManageHidden = { showHidden = true },
                    onEditGoal = { edit(InsightEdit.GOAL, goal.toString()) },
                    onEditTyping = { edit(InsightEdit.TYPING, if (typing > 0) typing.toString() else DEFAULT_TYPING_WPM.toString()) },
                    themesFixtures = themesFixturesEnabled(BuildConfig.DEBUG, prefs),
                    entries = entries, zone = zone,
                )
            }
        }
    }

    if (showHidden) HiddenWordsDialog(hidden, { setHidden(hidden - it) }, { showHidden = false })

    editing?.let { kind ->
        val isGoal = kind == InsightEdit.GOAL
        fun save() {
            val value = input.toIntOrNull()
            val upper = if (isGoal) 100_000 else 500
            if (value != null && value in 1..upper) {
                prefs.edit().putInt(if (isGoal) "weekly_word_goal" else "insights_typing_wpm", value).apply()
                editing = null
            } else {
                inputError = c.getString(R.string.insx_number_range, count(upper.toLong()))
            }
        }
        QuietDialog(
            title = stringResource(if (isGoal) R.string.insx_goal_title else R.string.insx_typing_title),
            onDismiss = { editing = null },
            confirmLabel = stringResource(R.string.insx_save),
            onConfirm = ::save,
        ) {
            FormField(
                label = stringResource(if (isGoal) R.string.insx_words_per_week else R.string.insx_words_per_minute),
                value = input,
                onValueChange = { input = it.filter(Char::isDigit).take(if (isGoal) 6 else 3) },
                numeric = true,
                error = inputError.ifBlank { null },
            )
            if (!isGoal) {
                MutedText(stringResource(R.string.insights_typing_default_hint, DEFAULT_TYPING_WPM))
                TextButton({
                    prefs.edit().remove("insights_typing_wpm").apply()
                    editing = null
                }, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.insights_typing_use_average, DEFAULT_TYPING_WPM), style = MaterialTheme.typography.labelLarge)
                }
                if (typing > 0) {
                    TextButton({
                        prefs.edit().putInt("insights_typing_wpm", 0).apply()
                        editing = null
                    }, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.insx_typing_off), style = MaterialTheme.typography.labelLarge) }
                }
            }
        }
    }
}

@Composable private fun InsightsBody(
    c: Context, s: InsightStats, typing: Int, goal: Int, navigate: (String) -> Unit, onRecord: () -> Unit, onClearFilters: () -> Unit,
    hidden: Set<String>, onHide: (String) -> Unit, onManageHidden: () -> Unit, onEditGoal: () -> Unit, onEditTyping: () -> Unit,
    themesFixtures: Boolean = false, entries: List<TranscriptEntry> = emptyList(), zone: ZoneId = ZoneId.systemDefault(),
) {
    val sectionGap = Arrangement.spacedBy(Spacing.section)
    Column(verticalArrangement = sectionGap) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
            FigureRow(s, typing, onEditTyping, Modifier.testTag("insight-summary"))
            if (s.filter.active) FilteredNote(s.filter)
            // Nothing to compare when both periods hold no words: a "0 words compared with" line would only be noise.
            s.previousWords?.takeIf { it > 0 || s.words > 0 }?.let { previous -> ComparisonLine(s, s.words - previous) }
        }

        if (s.takes == 0) {
            when {
                s.historyTakes == 0 -> EmptyState(
                    stringResource(R.string.insx_empty_none_body),
                    title = stringResource(R.string.insx_empty_none_title), icon = Icons.Rounded.BarChart, tone = SectionTone.INSIGHTS,
                    modifier = Modifier.padding(vertical = 0.dp),
                    action = { PrimaryButton(stringResource(R.string.insx_empty_none_action), onRecord, Modifier.testTag("insights-empty-record")) },
                )
                s.filter.active -> EmptyState(
                    stringResource(R.string.insx_empty_filter_body, s.label),
                    title = stringResource(R.string.insx_empty_filter_title), icon = Icons.Rounded.FilterList, tone = SectionTone.INSIGHTS,
                    modifier = Modifier.padding(vertical = 0.dp),
                    action = { SecondaryButton(stringResource(R.string.insx_clear_filters), onClearFilters) },
                )
                else -> EmptyState(
                    stringResource(R.string.insx_empty_quiet_body, s.label),
                    title = stringResource(R.string.insx_empty_quiet_title), icon = Icons.Rounded.Bedtime, tone = SectionTone.INSIGHTS,
                    modifier = Modifier.padding(vertical = 0.dp),
                )
            }
        }

        // In view: the figures above, then Activity with its heat map, Your words and the weekly goal.
        ActivitySection(s)
        if (s.takes > 0) HeatmapSection(s.heatmap)
        if (s.takes > 0) WordsSection(s.wordLists, hidden.size, onHide, onManageHidden)
        if (s.grain == InsightGrain.WEEK && !s.filter.active) GoalSection(s, goal, onEditGoal)

        // The long tail sits behind one row that starts closed and keeps its state across a rotation.
        var detailsOpen by rememberSaveable { mutableStateOf(false) }
        Column(verticalArrangement = sectionGap) {
            DisclosureRow(
                stringResource(R.string.insx_more_details), detailsOpen, { detailsOpen = !detailsOpen },
                Modifier.testTag("insight-more-details"), divider = !detailsOpen,
            )
            if (detailsOpen) {
                if (s.takes > 0) VocabularySection(s.wordLists)
                if (s.takes > 0) PaceLengthSection(s, navigate)
                if (s.takes > 0) CleanupSection(s)
                RhythmSection(s)
                if (s.languages.isNotEmpty()) LanguagesSection(s)
                if (s.setups.isNotEmpty()) SetupsSection(s)
                if (s.takes > 0) SourcesSection(s)
                ProcessingSection(s, typing, onEditTyping)
                if (themesFixtures) {
                    val sample = remember { ThemesFixtures.model() }
                    ThemesToneCard(sample)
                } else if (s.takes > 0) ThemesToneHost(c, entries, s, zone, navigate)
            }
        }
        // Sharing stays in view: it is an action, not detail, and it reads the figures above.
        if (s.takes > 0) ShareSection(c, s)

        MutedText(stringResource(R.string.insx_footer))
    }
}

// Grain switcher, period stepper and filters ---------------------------------------------------------------------

@Composable private fun GrainSwitcher(selected: InsightGrain, onSelect: (InsightGrain) -> Unit) {
    val shape = MaterialTheme.shapes.medium
    val outline = MaterialTheme.colorScheme.outline
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth < 300.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) 2 else 4
        Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, outline, shape).selectableGroup()) {
            InsightGrain.entries.chunked(columns).forEachIndexed { row, items ->
                if (row > 0) HorizontalDivider(color = outline)
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    items.forEachIndexed { index, item ->
                        if (index > 0) VerticalDivider(Modifier.fillMaxHeight(), color = outline)
                        val chosen = item == selected
                        Box(
                            Modifier.weight(1f).heightIn(min = 48.dp)
                                .background(if (chosen) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .selectable(chosen, onClick = { onSelect(item) }, role = Role.RadioButton)
                                .testTag("insight-range-${item.name}").padding(Spacing.s8),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(stringResource(item.labelRes), style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                                color = if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/** Moves between periods of the chosen grain. Arrows name the period they lead to, so a screen reader hears "Previous month, September 2026". */
@Composable private fun PeriodStepper(s: InsightStats, grain: InsightGrain, onEarlier: () -> Unit, onLater: () -> Unit) {
    val noun = stringResource(grain.nounRes)
    val previousText = stringResource(R.string.insx_prev_period, noun, s.previousLabel.orEmpty())
    val nextText = stringResource(R.string.insx_next_period, noun, s.nextLabel ?: stringResource(R.string.insx_period_latest, noun))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onEarlier, Modifier.size(48.dp).testTag("insight-period-previous"), enabled = s.hasEarlier) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, previousText)
        }
        Text(
            s.label, Modifier.weight(1f).testTag("insight-period-label").semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
        )
        IconButton(onLater, Modifier.size(48.dp).testTag("insight-period-next"), enabled = s.nextLabel != null) {
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, nextText)
        }
    }
}

/** True when the filter panel has something to show: a dimension with two or more values (a chosen one counts), pinned notes, or an active filter. */
internal fun filtersWorthShowing(options: InsightOptions, filter: InsightFilter): Boolean {
    fun <T> many(all: List<T>, chosen: T?) = (all + listOfNotNull(chosen)).distinct().size >= 2
    return filter.active || options.hasPinned || filter.pinnedOnly ||
        many(options.sources, filter.source) || many(options.languages, filter.language) || many(options.setups, filter.setup) ||
        many(options.modes, filter.mode) || many(options.cleanups, filter.cleanup)
}

/** A "Filters (2)" toggle, a single clear action, and one row of chips per dimension that has more than one value in history. */
@Composable internal fun FilterBar(
    options: InsightOptions, filter: InsightFilter, open: Boolean, onToggle: () -> Unit, onChange: (InsightFilter) -> Unit,
) {
    // With nothing to choose between (no dimension has two values, nothing pinned, nothing active) the button would open an empty panel.
    if (!filtersWorthShowing(options, filter)) return
    val ctx = localizedContext()
    val expandedText = stringResource(if (open) R.string.insx_expanded else R.string.insx_collapsed)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            TextButton(
                onToggle, Modifier.heightIn(min = 48.dp).testTag("insight-filters-toggle").semantics { stateDescription = expandedText },
                contentPadding = PaddingValues(0.dp),
            ) { Text(if (filter.active) stringResource(R.string.insx_filters_count, filter.count) else stringResource(R.string.insx_filters), style = MaterialTheme.typography.labelLarge) }
            if (filter.active) {
                TextButton({ onChange(InsightFilter()) }, Modifier.heightIn(min = 48.dp).testTag("insight-filters-clear"), contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.insx_clear_filters), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (open) {
            // A chosen value stays listed even if its notes were deleted, so it can always be switched off.
            fun <T> values(all: List<T>, chosen: T?) = (all + listOfNotNull(chosen)).distinct()
            ChipGroup(stringResource(R.string.insx_filter_source), values(options.sources, filter.source), filter.source, { insightSourceLabel(ctx, it) }) { onChange(filter.copy(source = it)) }
            ChipGroup(stringResource(R.string.insx_filter_language), values(options.languages, filter.language), filter.language, { TranscriptWords.languageName(ctx, it) }) { onChange(filter.copy(language = it)) }
            ChipGroup(stringResource(R.string.insx_filter_setup), values(options.setups, filter.setup), filter.setup, { "${it.provider}, ${it.model}" }) { onChange(filter.copy(setup = it)) }
            ChipGroup(stringResource(R.string.insx_filter_mode), values(options.modes, filter.mode), filter.mode, { insightModeLabel(ctx, it) }) { onChange(filter.copy(mode = it)) }
            ChipGroup(stringResource(R.string.insx_filter_polishing), values(options.cleanups, filter.cleanup), filter.cleanup, { ctx.getString(it.res) }) { onChange(filter.copy(cleanup = it)) }
            if (options.hasPinned || filter.pinnedOnly) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    InsightChip(stringResource(R.string.insx_filter_pinned), filter.pinnedOnly, "insight-filter-pinned") { onChange(filter.copy(pinnedOnly = !filter.pinnedOnly)) }
                }
            }
        }
    }
}

/** One dimension of chips. Choosing the lit chip again turns the dimension off. Dimensions with a single value are not worth a filter. */
@Composable private fun <T> ChipGroup(title: String, values: List<T>, chosen: T?, label: (T) -> String, onChoose: (T?) -> Unit) {
    if (values.size < 2) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            values.forEach { value ->
                InsightChip(label(value), value == chosen, "insight-filter-$title-${label(value)}") { onChoose(if (value == chosen) null else value) }
            }
        }
    }
}

@Composable internal fun InsightChip(label: String, selected: Boolean, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = modifier.testTag(tag),
        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
        shape = MaterialTheme.shapes.small,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true, selected = selected,
            borderColor = MaterialTheme.colorScheme.outline, selectedBorderColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/** Keeps the filter across rotation and process recreation. Empty text stands for "any". */
private val InsightFilterSaver = listSaver<InsightFilter, Any>(
    save = { f ->
        listOf(
            f.source.orEmpty(), f.language.orEmpty(), f.setup?.provider.orEmpty(), f.setup?.model.orEmpty(),
            f.mode.orEmpty(), f.cleanup?.name.orEmpty(), f.pinnedOnly,
        )
    },
    restore = { v ->
        InsightFilter(
            (v[0] as String).ifEmpty { null }, (v[1] as String).ifEmpty { null },
            if ((v[2] as String).isEmpty()) null else InsightSetupKey(v[2] as String, v[3] as String),
            (v[4] as String).ifEmpty { null }, InsightCleanup.entries.firstOrNull { it.name == v[5] }, v[6] as Boolean,
        )
    },
)

// Headline figures ----------------------------------------------------------------------------------------------

/** The four figure summary that leads the page: words, notes, spoken time and typing time, all in tabular digits. Later sections do not repeat them. */
@Composable private fun FigureRow(s: InsightStats, typing: Int, onEditTyping: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = localizedContext()
    val spoken = if (s.recordedTakes > 0) insightDuration(ctx, s.recordingMs) else null
    // With no recorded take the cell still shows a short figure, so the four cells keep one baseline; the long wording is only for TalkBack.
    val spokenShown = spoken ?: insightDuration(ctx, 0)
    val typed = if (typing > 0) insightDuration(ctx, (s.words * 60000.0 / typing).roundToLong()) else null
    val wordsText = stringResource(R.string.insx_fig_words)
    val notesText = stringResource(R.string.insx_fig_notes)
    val spokenText = stringResource(R.string.insx_fig_spoken)
    val typingText = stringResource(R.string.insx_fig_typing)
    val notRecorded = stringResource(R.string.insx_fig_not_recorded)
    val setPace = stringResource(R.string.insx_fig_set_pace)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val compact = maxWidth < 300.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s16)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Figure(wordsText, count(s.words), "insight-words", Modifier.weight(1f))
                Figure(notesText, count(s.takes.toLong()), "insight-takes", Modifier.weight(1f))
                if (!compact) {
                    Figure(spokenText, spokenShown, "insight-time", Modifier.weight(1f), spoken = spoken != null, spokenDescription = notRecorded)
                    Figure(typingText, typed ?: setPace, "insight-typing", Modifier.weight(1f), available = typed != null, onClick = onEditTyping)
                }
            }
            if (compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                Figure(spokenText, spokenShown, "insight-time", Modifier.weight(1f), spoken = spoken != null, spokenDescription = notRecorded)
                Figure(typingText, typed ?: setPace, "insight-typing", Modifier.weight(1f), available = typed != null, onClick = onEditTyping)
            }
        }
    }
}

/** A large tabular figure over a small label. Unavailable values drop to a quiet body size so they can wrap. */
@Composable private fun Figure(
    label: String, value: String, tag: String, modifier: Modifier, available: Boolean = true, onClick: (() -> Unit)? = null,
    spoken: Boolean = true, spokenDescription: String = "",
) {
    Column(
        modifier.then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
    ) {
        Box(Modifier.heightIn(min = 34.dp), contentAlignment = Alignment.BottomStart) {
            Text(
                value, Modifier.testTag(tag).then(if (!spoken) Modifier.semantics { contentDescription = spokenDescription } else Modifier),
                style = if (available) MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp).tabular() else MaterialTheme.typography.bodyMedium,
                maxLines = Int.MAX_VALUE,
                color = if (available) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Says the page is narrowed, right under the numbers it narrows, so a filtered view is never mistaken for everything. */
@Composable private fun FilteredNote(filter: InsightFilter) {
    val ctx = localizedContext()
    MutedText(stringResource(R.string.insx_filtered_note, filter.describe(ctx)), Modifier.testTag("insight-filtered-note"))
}

@Composable private fun ComparisonLine(s: InsightStats, difference: Long) {
    val ctx = localizedContext()
    val reference = if (s.offset > 0) s.previousLabel.orEmpty() else stringResource(R.string.insx_compare_same_point, stringResource(s.grain.nounRes))
    val icon = when {
        difference > 0 -> Icons.AutoMirrored.Rounded.TrendingUp
        difference < 0 -> Icons.AutoMirrored.Rounded.TrendingDown
        else -> Icons.Rounded.Remove
    }
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        Icon(icon, null, Modifier.padding(top = 2.dp).size(18.dp), tint = MaterialTheme.colorScheme.primary)
        MutedText(stringResource(R.string.insx_compare_line, (if (difference > 0) "+" else "") + wordsLabel(ctx, difference, count(difference)), reference), Modifier.weight(1f))
    }
}

// Sections ------------------------------------------------------------------------------------------------------

@Composable private fun ActivitySection(stats: InsightStats) {
    val ctx = localizedContext()
    val points = stats.chart
    var selected by remember(points) {
        mutableIntStateOf(points.indexOfLast { it.takes > 0 }.takeIf { it >= 0 } ?: points.indexOfLast { !it.upcoming }.coerceAtLeast(0))
    }
    val point = points[selected]
    val calendarAvailable = stats.grain == InsightGrain.MONTH || stats.grain == InsightGrain.YEAR
    var calendar by rememberSaveable { mutableStateOf(false) }
    var asList by rememberSaveable { mutableStateOf(false) }
    val showCalendar = calendar && calendarAvailable
    val axisPattern = when (stats.grain) {
        InsightGrain.ALL -> "yyyy"
        InsightGrain.YEAR -> "MMM"
        InsightGrain.MONTH -> "d MMM"
        InsightGrain.WEEK -> "EEE"
    }
    val title = stringResource(when (stats.grain) {
        InsightGrain.ALL -> R.string.insx_title_yearly
        InsightGrain.YEAR -> R.string.insx_title_monthly
        else -> R.string.insx_title_daily
    })
    val hint = stringResource(when {
        showCalendar -> R.string.insx_hint_calendar
        stats.grain == InsightGrain.ALL -> R.string.insx_hint_all
        stats.grain == InsightGrain.YEAR -> R.string.insx_hint_year
        else -> R.string.insx_hint_day
    })
    val detailPattern = when (stats.grain) {
        InsightGrain.ALL -> "yyyy"
        InsightGrain.YEAR -> "MMMM yyyy"
        else -> "EEE, d MMM"
    }
    val bars = remember(points) {
        val axis = DateTimeFormatter.ofPattern(axisPattern)
        points.map { ChartBar(it.words, it.date.format(axis), it.upcoming) }
    }
    val finding = remember(points, showCalendar) {
        val peak = points.filter { it.words > 0 }.maxWithOrNull(compareBy<InsightBucket> { it.words }.thenBy { it.date })
        when {
            peak == null -> ctx.getString(R.string.insx_finding_none, stats.label)
            showCalendar -> ctx.getString(
                R.string.insx_finding_calendar, ctx.resources.getQuantityString(R.plurals.insx_active_days_count, stats.activeDays, stats.activeDays),
                stats.label, stats.bestDay?.let { dayLabelFor(ctx, it) }.orEmpty(),
            )
            else -> ctx.getString(
                if (stats.grain == InsightGrain.ALL) R.string.insx_finding_busiest_year else if (stats.grain == InsightGrain.YEAR) R.string.insx_finding_busiest_month else R.string.insx_finding_busiest_day,
                peak.date.format(DateTimeFormatter.ofPattern(detailPattern)), wordsLabel(ctx, peak.words, count(peak.words)),
            )
        }
    }
    Section(stringResource(R.string.insx_activity), tone = SectionTone.INSIGHTS, card = false, stackActionAtLargeText = true, action = {
        ListToggle(asList, stringResource(if (showCalendar) R.string.insy_chart_calendar else R.string.insy_chart_chart), "insight-activity-list") { asList = !asList }
    }, style = GroupStyle.Primary) {
        Column(Modifier.padding(top = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(finding, Modifier.testTag("insight-activity-summary"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            MutedText(hint)
        }
        if (calendarAvailable) {
            Row(Modifier.padding(top = Spacing.s8).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                InsightChip(stringResource(R.string.insx_bars), !calendar, "insight-view-bars") { calendar = false }
                InsightChip(stringResource(R.string.insx_calendar), calendar, "insight-view-calendar") { calendar = true }
            }
        }
        when {
            asList -> Column(Modifier.padding(top = Spacing.s8)) {
                val rows = if (showCalendar) stats.days.filter { it.words > 0 || it.takes > 0 } else points
                val pattern = if (showCalendar) "EEE d MMM" else detailPattern
                rows.forEach { row ->
                    ValueRow(
                        row.date.format(DateTimeFormatter.ofPattern(pattern)),
                        if (row.upcoming) stringResource(R.string.insx_upcoming) else wordsLabel(ctx, row.words, count(row.words)),
                        supporting = if (row.upcoming) null else takesLabel(ctx, row.takes),
                    )
                }
                if (rows.isEmpty()) MutedText(stringResource(R.string.insx_nothing_saved))
            }
            showCalendar -> Column(Modifier.padding(top = Spacing.s16)) { CalendarHeat(stats) }
            else -> {
                InsightsChart(
                    bars, selected, { selected = it },
                    description = stringResource(R.string.insx_chart_description, finding, point.date.toString(), wordsLabel(ctx, point.words, point.words.toString()), takesLabel(ctx, point.takes)),
                    modifier = Modifier.padding(top = Spacing.s16).testTag("insight-chart"),
                )
                Row(Modifier.fillMaxWidth().padding(top = Spacing.s8), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ selected-- }, enabled = selected > 0) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.insx_prev_activity)) }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            point.date.format(DateTimeFormatter.ofPattern(detailPattern)),
                            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
                        )
                        Text(
                            if (point.upcoming) stringResource(R.string.insx_upcoming) else "${wordsLabel(ctx, point.words, count(point.words))} · ${takesLabel(ctx, point.takes)}",
                            style = MaterialTheme.typography.bodyMedium.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton({ selected++ }, enabled = selected < points.lastIndex) { Icon(Icons.AutoMirrored.Rounded.ArrowForward, stringResource(R.string.insx_next_activity)) }
                }
            }
        }
    }
}

private fun dayLabelFor(c: Context, day: InsightBucket): String =
    c.getString(R.string.insx_day_with_words, day.date.format(DateTimeFormatter.ofPattern("d MMM")), wordsLabel(c, day.words, count(day.words)))

@Composable internal fun GoalSection(s: InsightStats, goal: Int, onEdit: () -> Unit) {
    val ctx = localizedContext()
    Section(stringResource(R.string.insx_weekly_goal), tone = SectionTone.INSIGHTS, stackActionAtLargeText = true, action = {
        TextButton(onEdit, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.insx_edit_goal), style = MaterialTheme.typography.labelLarge) }
    }) {
        Column(Modifier.padding(vertical = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            val current = s.offset == 0
            val figures = "${count(s.words)} / ${wordsLabel(ctx, goal.toLong(), count(goal.toLong()))}"
            Text(
                if (current) stringResource(R.string.insx_goal_this_week, figures) else stringResource(R.string.insights_goal_that_week, figures),
                style = MaterialTheme.typography.bodyLarge.tabular(), color = MaterialTheme.colorScheme.onSurface,
            )
            ProgressLine((s.words.toFloat() / goal.coerceAtLeast(1)).coerceIn(0f, 1f))
            val short = wordsLabel(ctx, (goal - s.words).coerceAtLeast(0), count((goal - s.words).coerceAtLeast(0)))
            MutedText(
                if (s.words >= goal) { if (current) stringResource(R.string.insx_goal_reached) else stringResource(R.string.insights_goal_reached_that_week) }
                else if (current) stringResource(R.string.insx_goal_remaining, short)
                else stringResource(R.string.insights_goal_short_that_week, short),
            )
        }
    }
}

/** A 2dp hairline track with an accent fill, as on Home. */
@Composable private fun ProgressLine(fraction: Float) {
    val percentText = stringResource(R.string.insx_goal_percent, (fraction * 100).toInt())
    Box(
        Modifier.fillMaxWidth().height(2.dp).background(BabbleScribe.colors.hairline).clipToBounds()
            .semantics { stateDescription = percentText },
    ) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(MaterialTheme.colorScheme.primary))
    }
}

@Composable private fun RhythmSection(s: InsightStats) {
    val ctx = localizedContext()
    Section(stringResource(R.string.insx_rhythm), tone = SectionTone.INSIGHTS, style = GroupStyle.Primary) {
        val streakNote = stringResource(if (s.filter.active) R.string.insx_streak_all_filtered else R.string.insx_streak_all, s.label)
        ValueRow(stringResource(R.string.insx_current_streak), daysLabel(ctx, s.currentStreak), supporting = streakNote)
        ValueRow(stringResource(R.string.insx_longest_streak), daysLabel(ctx, s.longestStreak), supporting = streakNote)
        ValueRow(stringResource(R.string.insx_active_days), count(s.activeDays.toLong()), tag = "insight-days")
        s.bestDay?.let { day ->
            ValueRow(stringResource(R.string.insx_best_day), wordsLabel(ctx, day.words, count(day.words)), supporting = day.date.format(DateTimeFormatter.ofPattern("d MMM yyyy")))
        }
        Note(stringResource(if (s.filter.active) R.string.insx_streak_note_filtered else R.string.insx_streak_note))
    }
}

@Composable private fun LanguagesSection(s: InsightStats) {
    val ctx = localizedContext()
    Section(stringResource(R.string.insx_languages), style = GroupStyle.Primary) {
        s.languages.forEach { row ->
            ValueRow(TranscriptWords.languageName(ctx, row.label), takesLabel(ctx, row.takes), supporting = stringResource(R.string.insx_percent_of_takes, percent(row.takes, s.takes)))
        }
        Note(stringResource(R.string.insx_lang_note))
        if (s.explicitLanguageReports > 0) {
            Note(stringResource(R.string.insx_lang_check, s.differentLanguageReports, s.explicitLanguageReports))
        }
    }
}

@Composable private fun SetupsSection(s: InsightStats) {
    val ctx = localizedContext()
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
    Section(stringResource(R.string.insx_setups), style = GroupStyle.Primary) {
        s.setups.take(8).forEach { setup ->
            val measured = if (setup.timedTakes > 0) " " + stringResource(R.string.insx_measured, setup.timedTakes) else ""
            ListRow(
                setup.provider,
                supporting = stringResource(R.string.insx_setup_supporting, setup.model, takesLabel(ctx, setup.takes), insightWait(ctx, setup.speechWaitMs), measured),
                // At large text the words total drops under the names and the details may use every line they need.
                supportingMaxLines = if (largeText) Int.MAX_VALUE else 3,
                trailingBelow = largeText,
                trailing = { TabularValue(wordsLabel(ctx, setup.words, count(setup.words))) },
            )
        }
        if (s.setups.size > 8) Note(stringResource(R.string.insx_setups_limit))
    }
}

@Composable private fun SourcesSection(s: InsightStats) {
    val ctx = localizedContext()
    Section(stringResource(R.string.insx_where_dictate), style = GroupStyle.Primary) {
        s.sources.forEach { row -> ValueRow(insightBreakdownText(ctx, row.label), takesLabel(ctx, row.takes), supporting = stringResource(R.string.insx_percent_of_takes, percent(row.takes, s.takes))) }
        s.modes.forEach { row -> ValueRow(insightBreakdownText(ctx, row.label), takesLabel(ctx, row.takes), supporting = stringResource(R.string.insx_percent_of_takes, percent(row.takes, s.takes))) }
        if (s.modes.any { it.label == "Not recorded" }) {
            Note(stringResource(R.string.insx_older_modes))
        }
    }
}

@Composable private fun ProcessingSection(s: InsightStats, typing: Int, onEditTyping: () -> Unit) {
    val ctx = localizedContext()
    Section(stringResource(R.string.insx_pace_processing), style = GroupStyle.Primary) {
        ValueRow(
            stringResource(R.string.insx_typical_speech_wait), insightWait(ctx, s.speechWaitMs),
            supporting = stringResource(R.string.insx_speech_measured, s.speechTimedTakes),
        )
        if (s.textTimedTakes > 0) {
            ValueRow(
                stringResource(R.string.insx_typical_text_wait), insightWait(ctx, s.textWaitMs),
                supporting = stringResource(R.string.insx_text_measured, s.textTimedTakes),
            )
        }
        // The typing figure itself leads the page (Typing time); only its caveat stays here, next to the control that changes it.
        if (typing > 0) Note(stringResource(R.string.insights_typing_estimate_hint, typing))
        if (s.speechTimedTakes == 0) Note(stringResource(R.string.insx_timings_new))
        TextButton(onEditTyping, Modifier.padding(top = Spacing.s8, bottom = Spacing.s8), contentPadding = PaddingValues(0.dp)) {
            Text(stringResource(if (typing > 0) R.string.insx_change_typing else R.string.insx_set_typing), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable private fun ShareSection(c: Context, s: InsightStats) {
    Section(stringResource(R.string.insx_share), style = GroupStyle.Primary) {
        ValueRow(
            stringResource(R.string.insx_edited_after), stringResource(R.string.insx_x_of_y, s.changedTakes, s.takes),
            supporting = stringResource(R.string.insx_edited_note),
        )
        // Side by side the two labels need a word each per line; at large text they stack so each keeps its whole width.
        if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f) {
            Column(Modifier.fillMaxWidth().padding(top = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                SecondaryButton(stringResource(R.string.insx_copy_summary), { TranscriptActions.copy(c, s.summary(c)) }, Modifier.fillMaxWidth())
                SecondaryButton(stringResource(R.string.insx_share_summary), { TranscriptActions.share(c, s.summary(c), c.getString(R.string.insx_share_subject)) }, Modifier.fillMaxWidth())
            }
        } else Row(Modifier.fillMaxWidth().padding(top = Spacing.s16), horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            SecondaryButton(stringResource(R.string.insx_copy_summary), { TranscriptActions.copy(c, s.summary(c)) }, Modifier.weight(1f))
            SecondaryButton(stringResource(R.string.insx_share_summary), { TranscriptActions.share(c, s.summary(c), c.getString(R.string.insx_share_subject)) }, Modifier.weight(1f))
        }
        Note(stringResource(R.string.insx_summary_note))
    }
}

// Small pieces --------------------------------------------------------------------------------------------------

/** A label on the left, a tabular value on the right, optional muted explanation underneath. */
@Composable internal fun ValueRow(title: String, value: String, supporting: String? = null, tag: String? = null) {
    val hairline = BabbleScribe.colors.hairline
    BoxWithConstraints(
        Modifier.fillMaxWidth()
    ) {
        val compact = maxWidth < 320.dp || androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
        Column(Modifier.fillMaxWidth().padding(vertical = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            if (compact) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                TabularValue(value, if (tag != null) Modifier.testTag(tag) else Modifier)
            } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Box(Modifier.weight(1f), contentAlignment = Alignment.TopEnd) { TabularValue(value, if (tag != null) Modifier.testTag(tag) else Modifier) }
            }
            if (supporting != null) Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    HorizontalDivider(color = hairline)
}

@Composable internal fun TabularValue(value: String, modifier: Modifier = Modifier) {
    Text(value, modifier, style = MaterialTheme.typography.bodyLarge.tabular(), color = MaterialTheme.colorScheme.onSurface)
}

/** A muted explanation under a block of rows. */
@Composable internal fun Note(text: String) {
    MutedText(text, Modifier.padding(top = Spacing.s12))
}
