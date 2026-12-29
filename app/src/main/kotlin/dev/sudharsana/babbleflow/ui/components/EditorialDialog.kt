package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.DiscoveredModel
import dev.sudharsana.babbleflow.PolishStepRow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.R
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The app's dialog: Inter title, Inter body, flat surface, text buttons in the accent. Content scrolls when
 * it is taller than the screen allows. Pass [dismissText] = null for a single "Close"-style button.
 */
@Composable internal fun EditorialDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    confirmEnabled: Boolean = true,
    dismissText: String? = stringResource(R.string.cancel),
    dismissEnabled: Boolean = true,
    onDismissClick: () -> Unit = onDismiss,
    /** Deletes or sends something, or holds a key or a consent ([CoveredTaps]). */
    protectTaps: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    QuietDialog(
        title = title, onDismiss = onDismiss, confirmLabel = confirmText, onConfirm = onConfirm,
        modifier = modifier, confirmEnabled = confirmEnabled, dismissLabel = dismissText,
        dismissEnabled = dismissEnabled, onDismissClick = onDismissClick, protectTaps = protectTaps, content = content,
    )
}

/** Muted body text for use inside [EditorialDialog]. */
@Composable internal fun DialogText(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The rows of a single choice list: [items] are id to label pairs. Choosing calls [onSelect] and nothing else, so a page can decide what comes next. */
@Composable internal fun ColumnScope.ChoiceListRows(items: List<Pair<String, String>>, selected: String, plain: Boolean = false, onSelect: (String) -> Unit) {
    for ((id, label) in items) {
        // A plain row is an action (it opens the next step), not a selection, so it has no radio circle and reads as a button.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = if (plain) Role.Button else Role.RadioButton) { onSelect(id) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!plain) RadioButton(selected == id, null)
            Text(label, Modifier.weight(1f).padding(start = if (plain) 0.dp else Spacing.s12), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Pick one of several options in a bottom sheet; choosing closes it. Swiping it away, tapping outside or Back close it with no choice. [items] are id to label pairs. */
@Composable internal fun ChoiceListDialog(
    title: String,
    items: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    onClose: () -> Unit,
    /** Rows that act (open the next step) instead of selecting: no radio circle. */
    plain: Boolean = false,
    /** Choosing decides where words are sent ([CoveredTaps]). */
    protectTaps: Boolean = false,
) {
    AppSheet(onClose, Modifier.testTag("choice-sheet"), title = title, protectTaps = protectTaps) {
        ChoiceListRows(items, selected, plain) { onSelect(it); onClose() }
    }
}

/** The second line of a picker row: the id as shown (provider text, so control and text direction characters go), or null when the first line already says it. */
internal fun modelIdLine(m: DiscoveredModel): String? = PolishStepRow.clean(m.id).takeIf { m.name != it }

/**
 * The body of the searchable model list for providers with hundreds of models. The list is lazy and takes the height the sheet leaves, so it
 * never sits in a fixed height box inside a scrolling column. Put it in a sheet with `scrollBody = false`. Choosing calls [onSelect]; the host closes the list.
 */
@Composable internal fun ColumnScope.ModelPickerBody(
    models: List<DiscoveredModel>,
    selected: String,
    onSelect: (String) -> Unit,
    /** Offers the typed text as a model id when it is not in the list, for models a provider does not list. */
    allowCustom: Boolean = false,
) {
    var query by remember { mutableStateOf("") }
    val shown = remember(models, query) {
        val q = query.trim()
        if (q.isEmpty()) models else models.filter { it.name.contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true) }
    }
    FormField(stringResource(R.string.ed_search), query, { query = it })
    val custom = query.trim().takeIf { allowCustom && it.isNotEmpty() && models.none { m -> m.id == it } }
    if (custom != null) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { onSelect(custom) },
            verticalAlignment = Alignment.CenterVertically,
        ) { Text(stringResource(R.string.ed_use_custom, custom), Modifier.padding(vertical = Spacing.s8), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
    }
    if (shown.isEmpty() && custom == null) DialogText(stringResource(R.string.ed_no_models), Modifier.padding(top = Spacing.s12))
    else LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
        items(shown, key = { it.id }) { m ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(role = Role.RadioButton) { onSelect(m.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected == m.id, null)
                Column(Modifier.weight(1f).padding(start = Spacing.s12, top = Spacing.s8, bottom = Spacing.s8)) {
                    Text(m.name, style = MaterialTheme.typography.bodyLarge)
                    val shownId = modelIdLine(m)
                    if (shownId != null) Text(shownId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
