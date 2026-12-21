package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The few things worth knowing at a glance: the streak, the records of the period, the usual time and the next word milestone. */
@Suppress("NonObservableLocale")
@Composable internal fun HighlightsSection(s: InsightStats, navigate: (String) -> Unit) {
    val ctx = localizedContext()
    val largeText = LocalDensity.current.fontScale > 1.3f
    fun days(n: Int) = ctx.resources.getQuantityString(R.plurals.insx_days, n, n)
    fun words(n: Long) = wordsLabel(ctx, n, count(n))
    fun date(day: java.time.LocalDate) = day.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault()))
    Section(stringResource(R.string.insights_highlights), tone = SectionTone.INSIGHTS, style = GroupStyle.Primary) {
        ValueRow(
            stringResource(R.string.insx_current_streak), days(s.currentStreak),
            supporting = ctx.getString(R.string.insights_streak_supporting, days(s.longestStreak), s.activeDays), tag = "insight-streak",
        )
        // Week and Month already name the busiest day over the chart.
        if (s.grain == InsightGrain.YEAR || s.grain == InsightGrain.ALL) {
            s.bestDay?.let { ValueRow(stringResource(R.string.insx_best_day), words(it.words), supporting = date(it.date), tag = "insight-best-day") }
        }
        s.heatmap.busiest?.let { (day, block) ->
            ValueRow(
                stringResource(R.string.insights_busiest_time),
                ctx.getString(R.string.insy_day_block, InsightHeatmap.dayName(day), InsightHeatmap.blockRange(ctx, block)), tag = "insight-busiest-time",
            )
        }
        s.length.longest?.let { longest ->
            ListRow(
                stringResource(R.string.insy_longest_note),
                supporting = buildString {
                    append(words(longest.words.toLong()))
                    if (longest.durationMs > 0) append(" · ${recordingTime(longest.durationMs)}")
                    append(" · ${date(longest.date)}")
                },
                supportingMaxLines = if (largeText) Int.MAX_VALUE else 3,
                trailingBelow = largeText,
                onClick = { OpenNote.request(longest.id); navigate("history") },
                trailing = { Text(stringResource(R.string.insy_open), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) },
                modifier = Modifier.testTag("insight-longest"),
            )
        }
        // A milestone counts everything saved, so it would mislead beside a filtered or a past view.
        if (!s.filter.active && s.offset == 0 && s.lifetimeWords > 0) Milestone(s.lifetimeWords)
    }
}

@Composable private fun Milestone(total: Long) {
    val ctx = localizedContext()
    val next = InsightHighlights.nextMilestone(total)
    Column(
        Modifier.padding(vertical = Spacing.s12).testTag("insight-milestone").semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(Spacing.s8),
    ) {
        Text(
            ctx.getString(R.string.insights_words_saved, wordsLabel(ctx, total, count(total))),
            style = MaterialTheme.typography.bodyLarge.tabular(), color = MaterialTheme.colorScheme.onSurface,
        )
        ProgressLine((total.toFloat() / next).coerceIn(0f, 1f))
        MutedText(ctx.getString(R.string.insights_next_milestone, wordsLabel(ctx, next, count(next)), count(next - total)))
    }
}
