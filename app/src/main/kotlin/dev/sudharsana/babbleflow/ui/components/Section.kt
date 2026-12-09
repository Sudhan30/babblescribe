package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.CardRadius
import dev.sudharsana.babbleflow.ui.theme.CardShape
import dev.sudharsana.babbleflow.ui.theme.CapsTracking
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Stable roles, shared across screens. Colour never depends on a section's wording or position. */
internal enum class SectionTone { NEUTRAL, CAPTURE, WRITING, INSIGHTS }

/**
 * How a [Section] groups its content. [Quiet] is the default: it drops the box and keeps the heading, for secondary and read only groups. A quiet
 * group never gets a fill colour (docs/UI-THEME.md, Grouping). [Primary] is the bordered card, for primary and tappable groups: ask for it by name.
 */
internal enum class GroupStyle { Quiet, Primary }

/**
 * Small-caps label above a card of grouped rows (surface fill, 1dp divider border, 14dp corners, no elevation).
 * The label is a heading for screen readers. Pass [card] = false for content that is free text or a chart.
 * The default [style] [GroupStyle.Quiet] draws no box and no rule under the heading, and the rows keep their own hairlines; [GroupStyle.Primary] draws the card.
 * [icon] picks the badge glyph; a badge shows when [icon] is set or [tone] is not neutral, and [tone] alone picks its colours.
 * [stackActionAtLargeText] puts the [action] on its own line under the heading above font scale 1.3; it is off by default so other screens keep their layout.
 * The label is upper cased in the phone's current language, so a Turkish dotted i stays correct.
 */
@Composable internal fun Section(
    label: String,
    modifier: Modifier = Modifier,
    action: (@Composable RowScope.() -> Unit)? = null,
    card: Boolean = true,
    tone: SectionTone = SectionTone.NEUTRAL,
    style: GroupStyle = GroupStyle.Quiet,
    icon: ImageVector? = null,
    stackActionAtLargeText: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(0.dp)) {
        // A blank label draws no heading row: a page whose title already names the group does not repeat it.
        val hasHeader = label.isNotBlank() || tone != SectionTone.NEUTRAL || icon != null || action != null
        // Opt in ([stackActionAtLargeText]): at large text a heading and its action no longer fit side by side on a narrow phone, so the action drops under the heading instead of squeezing it.
        val stacked = stackActionAtLargeText && action != null && label.isNotBlank() && LocalDensity.current.fontScale > 1.3f
        if (hasHeader) {
            val heading: @Composable RowScope.() -> Unit = {
                if (tone != SectionTone.NEUTRAL || icon != null) {
                    ToneBadge(tone, icon, Modifier.testTag("section-badge").padding(end = Spacing.s8))
                }
                if (label.isNotBlank()) {
                    Text(
                        label.uppercase(LocalConfiguration.current.locales[0]), Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = CapsTracking),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (stacked) {
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, content = heading)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { action.invoke(this) }
            } else Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                heading()
                action?.invoke(this)
            }
        }
        if (style == GroupStyle.Quiet) {
            content()
        } else if (card) {
            Card { content() }
        } else {
            HorizontalDivider(color = BabbleScribe.colors.hairline, thickness = 1.dp)
            content()
        }
    }
}

/**
 * The round tonal badge for a [tone]: a Settings board row's leading medallion and a [Section] heading's badge. The glyph is decorative,
 * because the row or heading beside it carries the words. A neutral tone with no [icon] falls back to the quiet container with a mic.
 */
@Composable internal fun ToneBadge(tone: SectionTone, icon: ImageVector?, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 28.dp) {
    val scheme = MaterialTheme.colorScheme
    val (fill, ink, toneIcon) = when (tone) {
        SectionTone.WRITING -> Triple(scheme.secondaryContainer, scheme.onSecondaryContainer, Icons.Rounded.AutoAwesome)
        SectionTone.INSIGHTS -> Triple(scheme.tertiaryContainer, scheme.onTertiaryContainer, Icons.Rounded.BarChart)
        SectionTone.CAPTURE -> Triple(scheme.primaryContainer, scheme.onPrimaryContainer, Icons.Rounded.Mic)
        // A neutral badge exists only when the caller names an icon; it uses the quiet container.
        SectionTone.NEUTRAL -> Triple(scheme.surfaceContainerHigh, scheme.onSurfaceVariant, Icons.Rounded.Mic)
    }
    Box(modifier.size(size).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
        Icon(icon ?: toneIcon, contentDescription = null, modifier = Modifier.size(size * 4 / 7), tint = ink)
    }
}

/**
 * The body of a [Card] that holds plain content (text, fields, buttons) instead of [ListRow]s. A card adds no vertical
 * padding of its own because rows pad themselves, so free content must pad itself: [Spacing.s16] above and below keeps
 * the last child off the border, and [spacing] separates the children. Use this, never a bare Column, inside a Card.
 */
@Composable internal fun CardBody(
    modifier: Modifier = Modifier,
    spacing: androidx.compose.ui.unit.Dp = Spacing.s12,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(vertical = Spacing.s16), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
}

/** Marks a [Card] in the semantics tree so layout tests can find every card on a screen. Carries no meaning for screen readers. */
internal val IsCardKey = androidx.compose.ui.semantics.SemanticsPropertyKey<Boolean>("IsCard")

/** Horizontal padding of the enclosing [Card]; rows bleed out by this much so ripples reach the card edge. */
internal val LocalCardInset = androidx.compose.runtime.compositionLocalOf { 0.dp }

/** Widens a row to the card edges and shifts it left, so its ripple and background fill the card; pad inside afterwards. */
internal fun Modifier.bleed(inset: androidx.compose.ui.unit.Dp): Modifier = if (inset == 0.dp) this else layout { m, c ->
    val extra = (inset * 2).roundToPx()
    val p = m.measure(c.copy(minWidth = (c.minWidth + extra).coerceAtLeast(0), maxWidth = if (c.hasBoundedWidth) c.maxWidth + extra else c.maxWidth))
    layout(p.width - extra, p.height) { p.place(-inset.roundToPx(), 0) }
}

/**
 * The grouped-rows container. Rows inside keep their own vertical padding and draw their own hairline; the border is
 * painted over the content so a last-row hairline disappears into it.
 */
@Composable internal fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val border = BabbleScribe.colors.hairline
    Column(
        modifier.fillMaxWidth()
            .semantics { this[IsCardKey] = true }
            .clip(CardShape).background(MaterialTheme.colorScheme.surface)
            .drawWithContent {
                drawContent()
                val half = 0.5.dp.toPx()
                drawRoundRect(border, Offset(half, half), Size(size.width - 2 * half, size.height - 2 * half), CornerRadius(CardRadius.toPx() - half), style = Stroke(1.dp.toPx()))
            }
            .padding(horizontal = Spacing.s16),
        content = { androidx.compose.runtime.CompositionLocalProvider(LocalCardInset provides Spacing.s16) { content() } },
    )
}

/**
 * One row's slice of a grouped card, for lazy lists that cannot wrap a whole group in one [Card]. Stacked slices ([first] on the top
 * one, [last] on the bottom one) look exactly like a [Card]: the outline is drawn as part of a taller rounded rectangle that the slice's
 * own clip cuts off, so only the outer sides and the end corners show.
 */
@Composable internal fun CardSlice(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val border = BabbleScribe.colors.hairline
    val radius = CardRadius
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(
        topStart = if (first) radius else 0.dp, topEnd = if (first) radius else 0.dp,
        bottomStart = if (last) radius else 0.dp, bottomEnd = if (last) radius else 0.dp,
    )
    Column(
        modifier.fillMaxWidth()
            .semantics { this[IsCardKey] = true }
            .clip(shape).background(MaterialTheme.colorScheme.surface)
            .drawWithContent {
                drawContent()
                val half = 0.5.dp.toPx()
                val reach = (radius * 2).toPx()
                val top = if (first) 0f else -reach
                val bottom = if (last) size.height else size.height + reach
                drawRoundRect(
                    border, Offset(half, top + half), Size(size.width - 2 * half, bottom - top - 2 * half),
                    CornerRadius(radius.toPx() - half), style = Stroke(1.dp.toPx()),
                )
            }
            .padding(horizontal = Spacing.s16),
        content = { androidx.compose.runtime.CompositionLocalProvider(LocalCardInset provides Spacing.s16) { content() } },
    )
}
