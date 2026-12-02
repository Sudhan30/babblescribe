package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** A list row whose trailing control is a switch. The switch carries the title as its accessible name. */
@Composable internal fun NoteSwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    divider: Boolean = true,
) {
    // One switch row for the whole app: the whole row toggles, with the same colours, and it reads as one switch.
    SwitchRow(title, supporting, checked, onChange, modifier, divider, enabled)
}

/**
 * A text action that lines up with the page gutter: no side padding, at least 48dp tall. Dialog buttons keep TextButton.
 * It uses the small rounded rectangle, not Material's full pill: with no side padding, a label that wraps at large text sizes grows tall,
 * and a pill's circular ends would slice through the first letters on the left edge.
 */
@Composable internal fun TextAction(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    TextButton(
        onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 12.dp), content = content,
    )
}

/** The page frame Home uses: scrolling column, 24dp gutters, 32dp between sections. */
@Composable internal fun NotesPage(modifier: Modifier = Modifier, lifts: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    // A page under its own top bar tells the bar when it has scrolled; Home keeps its flat bar.
    Column(
        modifier.let { if (lifts) it.topBarLift(scroll) else it }.fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = Spacing.gutter).padding(top = Spacing.s16, bottom = Spacing.s24),
        verticalArrangement = Arrangement.spacedBy(Spacing.section),
        content = content,
    )
}

/** The reading size for note text: Inter 16sp on a 26sp line. */
@Composable internal fun documentBodyStyle(): TextStyle =
    MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp, color = MaterialTheme.colorScheme.onSurface)

/** Borderless editable text that looks like a page: no box, accent cursor, optional placeholder. */
@Composable internal fun DocumentField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = documentBodyStyle(),
    placeholder: String? = null,
    singleLine: Boolean = false,
) {
    BasicTextField(
        value, onValueChange, modifier.fillMaxWidth(), enabled = enabled, singleLine = singleLine,
        textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { inner ->
            Box {
                if (value.isEmpty() && placeholder != null) {
                    Text(placeholder, style = textStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                inner()
            }
        },
    )
}

/** Centers its content in a column no wider than [maxWidth], so long text keeps a readable measure. */
@Composable internal fun DocumentColumn(
    modifier: Modifier = Modifier,
    maxWidth: Dp = 640.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = maxWidth).fillMaxWidth(), content = content)
    }
}
