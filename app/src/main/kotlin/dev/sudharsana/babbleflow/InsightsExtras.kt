package dev.sudharsana.babbleflow

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.ChoiceChip
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.axisCount
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.ceil

/** Words typed into prefs by the owner: the hidden set lives on the phone only. */
internal const val HIDDEN_WORDS_KEY = "insights_hidden_words"

@Composable private fun heatColor(band: Int): Color =
    if (band == 0) BabbleScribe.colors.hairline
    else MaterialTheme.colorScheme.primary.copy(alpha = listOf(0f, .22f, .42f, .68f, .95f)[band])

/** The cell fill as the eye sees it: the translucent primary laid over the page colour. */
@Composable private fun heatFill(band: Int): Color =
    if (band == 0) BabbleScribe.colors.hairline else heatColor(band).compositeOver(MaterialTheme.colorScheme.background)

/** The count colour for a cell: whichever candidate reads best on the visible fill, so every band keeps WCAG AA. */
@Composable private fun heatTextColor(band: Int): Color =
    readableOn(heatFill(band), listOf(MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.onPrimary, Color.Black, Color.White))

/** Picks the candidate with the highest WCAG contrast against an opaque [background]. */
internal fun readableOn(background: Color, candidates: List<Color>): Color =
    candidates.maxBy { contrastRatio(it, background) }

internal fun contrastRatio(a: Color, b: Color): Double {
    val (hi, lo) = listOf(a.luminance(), b.luminance()).map { it.toDouble() }.sortedDescending()
    return (hi + 0.05) / (lo + 0.05)
}

/** The "Show as list" alternative every chart offers. */
@Composable internal fun ListToggle(asList: Boolean, chartName: String, tag: String, onToggle: () -> Unit) {
    TextButton(onToggle, Modifier.heightIn(min = 48.dp).testTag(tag), contentPadding = PaddingValues(0.dp)) {
        Text(if (asList) stringResource(R.string.insy_show_as, chartName) else stringResource(R.string.insy_show_list), style = MaterialTheme.typography.labelLarge)
    }
}

private const val WORDS_IN_VIEW = 5

// Your words ----------------------------------------------------------------------------------------------------

@Composable internal fun WordsSection(
    lists: InsightWordLists, hiddenCount: Int, onHide: (String) -> Unit, onManageHidden: () -> Unit,
) {
    val ctx = localizedContext()
    val hasEnglish = lists.english.tokens > 0
    val hasTamil = lists.tamil.tokens > 0
    var tab by rememberSaveable { mutableStateOf("en") }
    val showTamil = hasTamil && (tab == "ta" || !hasEnglish)
    val list = if (showTamil) lists.tamil else lists.english
    var showAll by rememberSaveable { mutableStateOf(false) }
    Section(stringResource(R.string.insy_your_words), stackActionAtLargeText = true, action = {
        if (hiddenCount > 0) {
            TextButton(onManageHidden, Modifier.heightIn(min = 48.dp).testTag("insight-hidden-words"), contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.insy_hidden_count, hiddenCount), style = MaterialTheme.typography.labelLarge)
            }
        }
    }) {
        CardBody(spacing = Spacing.s12) {
            if (!hasEnglish && !hasTamil) {
                MutedText(stringResource(R.string.insy_words_empty))
                return@CardBody
            }
            if (hasEnglish && hasTamil) {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                    ChoiceChip(stringResource(R.string.lang_latin_script), !showTamil, { tab = "en" }, Modifier.testTag("insight-words-tab-en"))
                    ChoiceChip(stringResource(R.string.insy_tab_other), showTamil, { tab = "ta" }, Modifier.testTag("insight-words-tab-ta"))
                }
            }
            val top = list.words.firstOrNull()
            Text(
                top?.let { pluralStringResource(R.plurals.insy_top_word, it.count, it.text, it.count) } ?: stringResource(R.string.insy_top_none),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("insight-words-summary"),
            )
            if (showTamil) {
                MutedText(stringResource(R.string.insy_other_note))
            }
            (if (showAll) list.words else list.words.take(WORDS_IN_VIEW)).forEach { WordRow(it, top?.count ?: 1, onHide) }
            if (showAll && list.phrases.isNotEmpty()) {
                Text(stringResource(R.string.insy_phrases), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.s8))
                list.phrases.forEach { WordRow(it, list.phrases.first().count, onHide) }
            }
            if (list.words.size > WORDS_IN_VIEW || list.phrases.isNotEmpty()) {
                TextButton({ showAll = !showAll }, Modifier.heightIn(min = 48.dp).testTag("insight-words-more"), contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(if (showAll) R.string.insights_words_fewer else R.string.insights_words_more), style = MaterialTheme.typography.labelLarge)
                }
            }
            MutedText(stringResource(R.string.insy_counted_note))
        }
    }
}

@Composable private fun WordRow(word: InsightWord, top: Int, onHide: (String) -> Unit) {
    val ctx = localizedContext()
    val spoken = ctx.resources.getQuantityString(if (word.fresh) R.plurals.insy_word_spoken_new else R.plurals.insy_word_spoken, word.count, word.text, word.count)
    val hideLabel = stringResource(R.string.insy_hide_word)
    val haptics = LocalHapticFeedback.current
    // A long press only: a tap does nothing, so the row has no click action and no ripple (a screen reader would announce "double tap to activate").
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("insight-word-${word.text}")
            .pointerInput(word.text) {
                detectTapGestures(onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onHide(word.text) })
            }
            .semantics(mergeDescendants = true) {
                contentDescription = spoken
                onLongClick(label = hideLabel) { onHide(word.text); true }
                customActions = listOf(CustomAccessibilityAction(hideLabel) { onHide(word.text); true })
            },
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(word.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (word.fresh) {
                Text(
                    stringResource(R.string.insy_new), Modifier.border(1.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small).padding(horizontal = 6.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                )
            }
            TabularValue(word.count.toString())
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(BabbleScribe.colors.hairline)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth((word.count.toFloat() / top.coerceAtLeast(1)).coerceIn(0f, 1f)).background(MaterialTheme.colorScheme.primary))
        }
    }
}

@Composable internal fun HiddenWordsDialog(hidden: Set<String>, onShow: (String) -> Unit, onDismiss: () -> Unit) {
    QuietDialog(stringResource(R.string.insy_hidden_title), onDismiss, confirmLabel = stringResource(R.string.insy_done), onConfirm = onDismiss, dismissLabel = null) {
        if (hidden.isEmpty()) MutedText(stringResource(R.string.insy_nothing_hidden))
        Column {
            hidden.sorted().forEach { word ->
                val showAgain = stringResource(R.string.insy_show_again, word)
                ListRow(word, trailing = {
                    TextButton({ onShow(word) }, Modifier.heightIn(min = 48.dp).semantics { contentDescription = showAgain }) { Text(stringResource(R.string.insy_show)) }
                })
            }
        }
        MutedText(stringResource(R.string.insy_hidden_note))
    }
}

// When you speak ------------------------------------------------------------------------------------------------

@Suppress("NonObservableLocale")
@Composable internal fun HeatmapSection(h: InsightHeatmap) {
    val ctx = localizedContext()
    var asList by rememberSaveable { mutableStateOf(false) }
    var selected by remember(h) { mutableStateOf(h.busiest) }
    val nonZero = remember(h) { h.cells.flatten().filter { it > 0 }.sorted() }
    Section(stringResource(R.string.insy_when_you_speak), card = false, stackActionAtLargeText = true, action = { if (h.total > 0) ListToggle(asList, stringResource(R.string.insy_chart_grid), "insight-heatmap-list") { asList = !asList } }, style = GroupStyle.Primary) {
        Column(Modifier.padding(top = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
            Text(h.sentence(ctx), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("insight-heatmap-summary"))
            if (h.total == 0L) return@Column
            if (asList) {
                Column {
                    h.ranked().forEach { (d, b, words) ->
                        ValueRow(ctx.getString(R.string.insy_day_block, InsightHeatmap.dayName(d), InsightHeatmap.blockRange(ctx, b)), wordsLabel(ctx, words, count(words)))
                    }
                }
            } else {
                val shape = MaterialTheme.shapes.small
                // The day names column is 37dp at normal text size and widens to the widest name when large text needs it, so a name never breaks in the middle.
                val dayStyle = MaterialTheme.typography.labelMedium
                val measurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val dayNames = remember { (1..7).map { DayOfWeek.of(it).getDisplayName(TextStyle.SHORT, Locale.getDefault()) } }
                val dayWidth = with(density) { maxOf(37.dp, ceil(dayNames.maxOf { measurer.measure(it, dayStyle).size.width.toFloat() }).toDp()) }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Spacer(Modifier.width(dayWidth + 3.dp))
                        (0 until InsightHeatmap.BLOCKS).forEach {
                            Text((it * 4).toString(), Modifier.weight(1f), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    (0 until 7).forEach { d ->
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                dayNames[d], Modifier.width(dayWidth),
                                style = dayStyle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            (0 until InsightHeatmap.BLOCKS).forEach { b ->
                                val words = h.cells[d][b]
                                val band = heatBand(words, nonZero)
                                val on = selected == (d to b)
                                Box(
                                    Modifier.weight(1f).heightIn(min = 48.dp).clip(shape).background(heatColor(band))
                                        .then(if (on) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, shape) else Modifier)
                                        .semantics { contentDescription = ctx.getString(R.string.insy_day_block_words, InsightHeatmap.dayName(d), InsightHeatmap.blockRange(ctx, b), wordsLabel(ctx, words, count(words))) }
                                        .clickable(role = Role.Button) { selected = d to b }
                                        .testTag("insight-heat-$d-$b"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (words > 0) HeatCount(axisCount(words), heatTextColor(band), Modifier.testTag("insight-heat-count-$d-$b"))
                                }
                            }
                        }
                    }
                }
                selected?.let { (d, b) ->
                    Text(
                        ctx.getString(R.string.insy_day_block_words_colon, InsightHeatmap.dayName(d), InsightHeatmap.blockRange(ctx, b), wordsLabel(ctx, h.cells[d][b], count(h.cells[d][b]))),
                        style = MaterialTheme.typography.bodyMedium.tabular(), color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            MutedText(stringResource(R.string.insy_heat_note))
        }
    }
}

/**
 * The count inside a heat cell. It keeps one line at the normal size; when large text makes it wider than the cell it shrinks just enough to fit, because a
 * number cannot wrap. The full count stays in the cell's description and in the line under the grid.
 */
@Composable private fun HeatCount(text: String, color: Color, modifier: Modifier) {
    val style = MaterialTheme.typography.labelSmall.tabular()
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val natural = measurer.measure(text, style, maxLines = 1, softWrap = false).size.width
        val fitted = if (natural > constraints.maxWidth && natural > 0) style.copy(fontSize = style.fontSize * (constraints.maxWidth * 0.97f / natural)) else style
        Text(text, modifier, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, style = fitted, color = color)
    }
}

// Calendar ------------------------------------------------------------------------------------------------------

/** A calendar of the period's days shaded by words, with the current streak outlined. Month shows numbered days, Year twelve small months. */
@Composable internal fun CalendarHeat(s: InsightStats) {
    val nonZero = remember(s.days) { s.days.map { it.words }.filter { it > 0 }.sorted() }
    val byDate = remember(s.days) { s.days.associateBy { it.date } }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        if (s.grain == InsightGrain.MONTH) MonthCalendar(s, byDate, nonZero) else YearCalendar(s, byDate, nonZero)
        MutedText(stringResource(R.string.insy_cal_note))
    }
}

@Suppress("NonObservableLocale")
@Composable private fun MonthCalendar(s: InsightStats, byDate: Map<LocalDate, InsightBucket>, nonZero: List<Long>) {
    val ctx = localizedContext()
    var picked by remember(s.days) { mutableStateOf<LocalDate?>(null) }
    val locale = Locale.getDefault()
    // Building a date format is not free, and every cell and every recomposition would build one.
    val dayLabels = remember(s.days, locale) { s.days.associate { it.date to localeDate(it.date, "MMMEd") } }
    val shape = MaterialTheme.shapes.small
    val cells: List<LocalDate?> = List(s.start.dayOfWeek.ordinal) { null } + s.days.map { it.date }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.testTag("insight-calendar")) {
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            DayOfWeek.entries.forEach {
                Text(
                    it.getDisplayName(TextStyle.NARROW, Locale.getDefault()), Modifier.weight(1f), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        cells.chunked(7).forEach { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                week.forEach { date ->
                    val bucket = date?.let { byDate[it] }
                    if (date == null || bucket == null) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        val band = heatBand(bucket.words, nonZero)
                        val streak = date in s.streakDays
                        Box(
                            Modifier.weight(1f).heightIn(min = 44.dp).clip(shape).background(heatColor(band))
                                .then(if (streak) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, shape) else Modifier)
                                .semantics {
                                    contentDescription = listOfNotNull(
                                        ctx.getString(R.string.insy_cal_day_words, dayLabels[date].orEmpty(), wordsLabel(ctx, bucket.words, count(bucket.words))),
                                        if (streak) ctx.getString(R.string.insy_in_streak) else null,
                                        if (bucket.upcoming) ctx.getString(R.string.insy_upcoming_lc) else null,
                                    ).joinToString(", ")
                                }
                                .then(if (bucket.upcoming) Modifier else Modifier.clickable(role = Role.Button) { picked = date })
                                .testTag("insight-day-$date"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                date.dayOfMonth.toString(), style = MaterialTheme.typography.labelSmall.tabular(),
                                fontWeight = if (picked == date) FontWeight.SemiBold else null,
                                color = if (bucket.upcoming) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .5f) else heatTextColor(band),
                            )
                        }
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        picked?.let { date ->
            val words = byDate[date]?.words ?: 0
            Text(ctx.getString(R.string.insy_cal_picked, dayLabels[date].orEmpty(), wordsLabel(ctx, words, count(words))), Modifier.padding(top = Spacing.s8), style = MaterialTheme.typography.bodyMedium.tabular(), color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable private fun YearCalendar(s: InsightStats, byDate: Map<LocalDate, InsightBucket>, nonZero: List<Long>) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), modifier = Modifier.testTag("insight-calendar")) {
        (0 until 12).chunked(3).forEach { months ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                months.forEach { m -> MiniMonth(s.start.plusMonths(m.toLong()), s.streakDays, byDate, nonZero, Modifier.weight(1f)) }
            }
        }
    }
}

/** The short month name over one month of the year calendar, as the phone's language abbreviates it. Cutting the full name made two French months alike. */
internal fun miniMonthLabel(first: LocalDate): String = localeDate(first, "MMM")

@Suppress("NonObservableLocale")
@Composable private fun MiniMonth(
    first: LocalDate, streak: Set<LocalDate>, byDate: Map<LocalDate, InsightBucket>, nonZero: List<Long>, modifier: Modifier,
) {
    val days = (1..first.lengthOfMonth()).map { first.withDayOfMonth(it) }
    val active = days.count { (byDate[it]?.words ?: 0) > 0 }
    val total = days.sumOf { byDate[it]?.words ?: 0 }
    val name = localeDate(first, "MMMM")
    val cells: List<LocalDate?> = List(first.dayOfWeek.ordinal) { null } + days
    val ctx = localizedContext()
    val description = ctx.getString(R.string.insy_month_desc, name, ctx.resources.getQuantityString(R.plurals.insx_active_days_count, active, active), wordsLabel(ctx, total, count(total)))
    Column(
        modifier.semantics(mergeDescendants = true) { contentDescription = description },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(miniMonthLabel(first), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        cells.chunked(7).forEach { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                week.forEach { date ->
                    val bucket = date?.let { byDate[it] }
                    val square = Modifier.weight(1f).aspectRatio(1f)
                    if (date == null || bucket == null) {
                        Spacer(square)
                    } else {
                        Box(
                            square.clip(MaterialTheme.shapes.extraSmall).background(heatColor(heatBand(bucket.words, nonZero)))
                                .alpha(if (bucket.upcoming) .35f else 1f)
                                .then(if (date in streak) Modifier.border(1.5.dp, MaterialTheme.colorScheme.onSurface, MaterialTheme.shapes.extraSmall) else Modifier),
                        )
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f).aspectRatio(1f)) }
            }
        }
    }
}

// What cleanup did ----------------------------------------------------------------------------------------------

@Composable internal fun CleanupSection(s: InsightStats) {
    val c = s.cleanup
    val ctx = localizedContext()
    Section(stringResource(R.string.insy_cleanup_title), style = GroupStyle.Primary) {
        Column(Modifier.padding(top = Spacing.s16, bottom = Spacing.s8)) {
            Text(
                if (c.ran == 0) stringResource(R.string.insy_cleanup_none, s.label)
                else ctx.resources.getQuantityString(R.plurals.insy_cleanup_ran, s.takes, c.ran, s.takes, wordsLabel(ctx, c.wordsRemoved, count(c.wordsRemoved))),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("insight-cleanup-summary"),
            )
        }
        ValueRow(stringResource(R.string.insy_cleanup_polished), takesLabel(ctx, c.cleaned))
        ValueRow(stringResource(R.string.insy_cl_partial), takesLabel(ctx, c.partial), supporting = stringResource(R.string.insy_cl_partial_sup))
        ValueRow(stringResource(R.string.insy_cl_kept), takesLabel(ctx, c.keptRaw), supporting = stringResource(R.string.insy_cl_kept_sup))
        ValueRow(stringResource(R.string.insy_cl_none), takesLabel(ctx, c.notRun), supporting = stringResource(R.string.insy_cl_none_sup))
        ValueRow(stringResource(R.string.insy_cl_hand), takesLabel(ctx, c.editedByHand), supporting = stringResource(R.string.insy_cl_hand_sup))
        ValueRow(stringResource(R.string.insy_cl_changed), takesLabel(ctx, c.changedAfterCleanup))
        Note(stringResource(R.string.insy_cl_note))
    }
}
