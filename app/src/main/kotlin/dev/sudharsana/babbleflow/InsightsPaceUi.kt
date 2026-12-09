package dev.sudharsana.babbleflow

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InsightsLine
import dev.sudharsana.babbleflow.ui.components.LinePoint
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToLong

private fun perMinute(c: android.content.Context, value: Double): String = c.getString(R.string.insy_pace_words_min, count(value.roundToLong()))

// Pace and length ----------------------------------------------------------------------------------------------

@Composable internal fun PaceLengthSection(s: InsightStats, navigate: (String) -> Unit) {
    val ctx = localizedContext()
    val pace = s.pace
    var asList by rememberSaveable { mutableStateOf(false) }
    val axis = remember(pace) { DateTimeFormatter.ofPattern(if (pace.monthly) "MMM yy" else "d MMM") }
    val detail = remember(pace) { DateTimeFormatter.ofPattern(if (pace.monthly) "MMMM yyyy" else "d MMM yyyy") }
    val unit = androidx.compose.ui.res.stringResource(if (pace.monthly) R.string.insy_noun_month else R.string.insy_noun_week)
    val weekOf = { date: String -> if (pace.monthly) date else ctx.getString(R.string.insy_week_of, date) }
    val shown = pace.points.count { it.pace != null }
    var selected by remember(pace) { mutableIntStateOf(pace.points.indexOfLast { it.pace != null }.coerceAtLeast(0)) }
    val overall = s.wordsPerRecordedMinute
    val finding = when {
        overall == null -> ctx.getString(R.string.insy_pace_none, s.label)
        pace.median != null -> ctx.getString(R.string.insy_pace_with_median, s.label, perMinute(ctx, overall), perMinute(ctx, pace.median))
        else -> ctx.getString(R.string.insy_pace_plain, s.label, perMinute(ctx, overall))
    }
    Section(ctx.getString(R.string.insy_pace_title), card = false, stackActionAtLargeText = true, action = {
        if (shown > 0) ListToggle(asList, ctx.getString(R.string.insy_chart_chart), "insight-pace-list") { asList = !asList }
    }, style = GroupStyle.Primary) {
        Column(Modifier.padding(top = Spacing.s16), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(ctx.getString(R.string.insy_pace_chart_title, unit), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(finding, Modifier.testTag("insight-pace-summary"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            MutedText(ctx.getString(if (pace.median != null) R.string.insy_pace_note_median else R.string.insy_pace_note))
        }
        if (shown > 0) {
            val point = pace.points[selected.coerceIn(pace.points.indices)]
            if (asList) {
                Column(Modifier.padding(top = Spacing.s8)) {
                    pace.points.forEach { p ->
                        ValueRow(
                            weekOf(p.date.format(detail)),
                            p.pace?.let { perMinute(ctx, it) } ?: ctx.getString(R.string.insy_no_recordings), supporting = takesLabel(ctx, p.takes),
                        )
                    }
                }
            } else {
                InsightsLine(
                    pace.points.map { LinePoint(it.pace, it.date.format(axis)) }, selected, { selected = it },
                    description = ctx.getString(R.string.insy_pace_chart_desc, finding, point.date.format(detail), point.pace?.let { perMinute(ctx, it) } ?: ctx.getString(R.string.insy_no_recordings_lc)),
                    reference = pace.median, modifier = Modifier.padding(top = Spacing.s16).testTag("insight-pace-chart"),
                )
                Row(Modifier.fillMaxWidth().padding(top = Spacing.s8), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ selected-- }, enabled = selected > 0) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, ctx.getString(R.string.insy_prev_unit, unit)) }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            weekOf(point.date.format(detail)),
                            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
                        )
                        Text(
                            point.pace?.let { perMinute(ctx, it) } ?: ctx.getString(R.string.insy_no_recordings),
                            style = MaterialTheme.typography.bodyMedium.tabular(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton({ selected++ }, enabled = selected < pace.points.lastIndex) { Icon(Icons.AutoMirrored.Rounded.ArrowForward, ctx.getString(R.string.insy_next_unit, unit)) }
                }
            }
        }
        if (pace.bySource.isNotEmpty()) {
            pace.bySource.forEach { row -> ValueRow(insightBreakdownText(ctx, row.label), perMinute(ctx, row.pace), supporting = ctx.getString(R.string.insy_pace_source_sup, takesLabel(ctx, row.takes))) }
            Note(ctx.getString(R.string.insy_pace_source_note))
        }
        LengthBlock(s, navigate)
    }
}

@Suppress("NonObservableLocale")
@Composable private fun LengthBlock(s: InsightStats, navigate: (String) -> Unit) {
    val l = s.length
    val ctx = localizedContext()
    Column(Modifier.padding(top = Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        Text(ctx.getString(R.string.insy_note_length), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(
            l.longest?.let { ctx.getString(R.string.insy_length_summary, s.label, wordsLabel(ctx, Math.round(l.median ?: 0.0), count(Math.round(l.median ?: 0.0))), count(it.words.toLong())) }
                ?: ctx.getString(R.string.insy_length_none, s.label),
            Modifier.testTag("insight-length-summary"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
        )
    }
    l.longest?.let { longest ->
        ListRow(
            ctx.getString(R.string.insy_longest_note),
            supporting = buildString {
                append(wordsLabel(ctx, longest.words.toLong(), count(longest.words.toLong())))
                if (longest.durationMs > 0) append(" · ${recordingTime(longest.durationMs)}")
                append(" · ${longest.date.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault()))}")
            },
            supportingMaxLines = 2,
            onClick = { OpenNote.request(longest.id); navigate("history") },
            trailing = { Text(ctx.getString(R.string.insy_open), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) },
            modifier = Modifier.testTag("insight-longest"),
        )
    }
    val top = (l.buckets.maxOrNull() ?: 0).coerceAtLeast(1)
    Column(Modifier.padding(top = Spacing.s8)) {
        InsightLength.labels(ctx).forEachIndexed { i, label ->
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    TabularValue(takesLabel(ctx, l.buckets[i]))
                }
                Box(Modifier.fillMaxWidth().height(2.dp).background(BabbleScribe.colors.hairline)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(l.buckets[i].toFloat() / top).background(MaterialTheme.colorScheme.primary))
                }
            }
        }
    }
}

// Vocabulary ----------------------------------------------------------------------------------------------------

@Suppress("NonObservableLocale")
@Composable internal fun VocabularySection(lists: InsightWordLists) {
    val ctx = localizedContext()
    val rows = listOf(
        Triple(ctx.getString(R.string.insy_vocab_name_en), ctx.getString(R.string.insy_tab_en), lists.english),
        Triple(ctx.getString(R.string.insy_vocab_name_other), ctx.getString(R.string.insy_tab_other), lists.tamil),
    ).filter { it.third.vocabularyReady }
    if (rows.isEmpty()) return
    Section(ctx.getString(R.string.insy_vocab_title), style = GroupStyle.Primary) {
        Column(Modifier.padding(top = Spacing.s16, bottom = Spacing.s8)) {
            val (name, _, list) = rows.first()
            Text(
                ctx.getString(R.string.insy_vocab_summary, name, count(list.unique.toLong()), wordsLabel(ctx, list.tokens.toLong(), count(list.tokens.toLong()))),
                Modifier.testTag("insight-vocabulary-summary"), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
            )
        }
        rows.forEach { (_, name, list) ->
            ValueRow(
                name, ctx.getString(R.string.insy_vocab_row_value, count(list.unique.toLong())),
                supporting = ctx.getString(R.string.insy_vocab_variety, String.format(Locale.getDefault(), "%.2f", list.mattr ?: 0.0), wordsLabel(ctx, list.tokens.toLong(), count(list.tokens.toLong()))),
            )
        }
        Note(ctx.getString(R.string.insy_vocab_note))
    }
}

// Weekly recap --------------------------------------------------------------------------------------------------

@Suppress("NonObservableLocale")
@Composable internal fun RecapCard(recap: InsightRecap, onDismiss: () -> Unit, navigate: (String) -> Unit, onShare: (String) -> Unit) {
    val ctx = localizedContext()
    var includeWords by rememberSaveable { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.medium
    Column(
        Modifier.fillMaxWidth().border(1.dp, BabbleScribe.colors.hairline, shape).padding(Spacing.s16).testTag("insight-recap"),
        verticalArrangement = Arrangement.spacedBy(Spacing.s8),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
                Text(ctx.getString(R.string.insy_recap_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                MutedText(recap.label(ctx))
            }
            IconButton(onDismiss, Modifier.testTag("insight-recap-dismiss")) { Icon(Icons.Rounded.Close, ctx.getString(R.string.insy_recap_dismiss)) }
        }
        Text(recapSentence(ctx, recap), Modifier.testTag("insight-recap-summary"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        recap.busiest?.let {
            MutedText(ctx.getString(R.string.insy_recap_busiest, it.date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()), it.date.format(DateTimeFormatter.ofPattern("d MMM")), wordsLabel(ctx, it.words, count(it.words))))
        }
        if (recap.topWords.isNotEmpty()) MutedText(ctx.getString(R.string.insy_recap_top, recap.topWords.joinToString(", ")))
        recap.longest?.let { longest ->
            TextButton(
                { OpenNote.request(longest.id); navigate("history") }, Modifier.heightIn(min = 48.dp).testTag("insight-recap-longest"),
                contentPadding = PaddingValues(0.dp),
            ) { Text(ctx.getString(R.string.insy_recap_open_longest, wordsLabel(ctx, longest.words.toLong(), count(longest.words.toLong()))), style = MaterialTheme.typography.labelLarge) }
        }
        if (recap.topWords.isNotEmpty()) {
            SwitchRow(ctx.getString(R.string.insy_recap_include), ctx.getString(R.string.insy_recap_include_sup), includeWords, { includeWords = it }, divider = false)
        }
        TextButton({ onShare(recap.share(ctx, includeWords)) }, Modifier.heightIn(min = 48.dp).testTag("insight-recap-share"), contentPadding = PaddingValues(0.dp)) {
            Text(ctx.getString(R.string.insy_recap_share), style = MaterialTheme.typography.labelLarge)
        }
    }
}

internal fun recapSentence(c: android.content.Context, recap: InsightRecap): String {
    val words = wordsLabel(c, recap.words, count(recap.words))
    return when {
        recap.change > 0 -> c.getString(R.string.insy_recap_up, words, count(recap.change))
        recap.change < 0 -> c.getString(R.string.insy_recap_down, words, count(-recap.change))
        else -> c.getString(R.string.insy_recap_same, words)
    }
}
