package dev.sudharsana.babbleflow

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.localizedContext
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Whole sentences for each period, because no language can build them by gluing a period onto a phrase. */
private enum class HeadlinePeriod(val saved: Int, val words: Int) {
    WEEK(R.string.insights_head_saved_week, R.plurals.insights_head_words_week),
    MONTH(R.string.insights_head_saved_month, R.plurals.insights_head_words_month),
    YEAR(R.string.insights_head_saved_year, R.plurals.insights_head_words_year),
    ALL(R.string.insights_head_saved_all, R.plurals.insights_head_words_all),
    PAST(R.string.insights_head_saved_past, R.plurals.insights_head_words_past),
}

private fun headlinePeriod(grain: InsightGrain, offset: Int): HeadlinePeriod = when {
    grain == InsightGrain.ALL -> HeadlinePeriod.ALL
    offset > 0 -> HeadlinePeriod.PAST
    grain == InsightGrain.WEEK -> HeadlinePeriod.WEEK
    grain == InsightGrain.MONTH -> HeadlinePeriod.MONTH
    else -> HeadlinePeriod.YEAR
}

/**
 * The page's answer in one sentence: the time saved estimate with the typing speed it assumes, or the words dictated when there is no honest
 * time to name (comparison off, nothing measured, or nothing saved). The current streak sits under it.
 */
@Composable internal fun InsightsHeadline(s: InsightStats, typing: Int, onEditTyping: () -> Unit) {
    val ctx = localizedContext()
    val period = headlinePeriod(s.grain, s.offset)
    val saved = s.timeSavedMs(typing)?.takeIf { it >= 1000 }
    // A note with no letters or digits still counts as a note, and "0 words" would be a zero headline.
    val title = when {
        saved != null -> ctx.getString(period.saved, insightDuration(ctx, saved))
        s.words > 0 -> ctx.resources.getQuantityString(period.words, s.words.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), count(s.words))
        else -> null
    }
    val style = if (LocalDensity.current.fontScale > 1.3f) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineLarge
    val changePace = stringResource(R.string.insx_change_typing)
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        if (title != null) Column(
            Modifier.fillMaxWidth()
                .then(if (saved != null) Modifier.clickable(onClickLabel = changePace, role = Role.Button, onClick = onEditTyping) else Modifier)
                // The heading is on the merged node, which is what a screen reader focuses.
                .testTag("insight-headline").semantics(mergeDescendants = true) { heading() },
            verticalArrangement = Arrangement.spacedBy(Spacing.s4),
        ) {
            Text(title, style = style, color = MaterialTheme.colorScheme.onSurface)
            if (saved != null) MutedText(stringResource(R.string.insights_saved_note, typing), Modifier.testTag("insight-saved-note"))
        }
        if (s.currentStreak > 0) CurrentStreakLine(s)
    }
}

/** The streak as it stands now, whatever period is on screen. */
@Composable internal fun CurrentStreakLine(s: InsightStats) {
    val ctx = localizedContext()
    Text(
        ctx.getString(
            if (s.filter.active) R.string.insights_streak_current_filtered else R.string.insights_streak_current,
            ctx.resources.getQuantityString(R.plurals.insx_days, s.currentStreak, s.currentStreak),
        ),
        Modifier.testTag("insight-streak"), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
    )
}
