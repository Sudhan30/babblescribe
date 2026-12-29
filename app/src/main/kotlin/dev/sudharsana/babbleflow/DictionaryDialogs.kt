package dev.sudharsana.babbleflow

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.StatusKind

/** Edits the whole personal dictionary, one entry per line. Opened from Settings. */
@Composable internal fun DictionaryEditorDialog(initial: List<String>, onSave: (List<String>) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial.joinToString("\n")) }
    var problem by remember { mutableStateOf<DictionaryRules.Check?>(null) }
    QuietDialog(
        title = stringResource(R.string.dictionary_editor_title),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.save),
        onConfirm = {
            // Only new or changed lines: an old or restored line that does nothing must not stop every other save.
            val kept = Dictionary.parseEntries(initial.joinToString("\n")).toSet()
            problem = DictionaryRules.unusable(Dictionary.parseEntries(text).filterNot { it in kept })
            if (problem == null) onSave(Dictionary.parse(text))
        }, protectTaps = true
    ) {
        Text(
            stringResource(R.string.dictionary_editor_helper),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FormField(stringResource(R.string.dictionary_editor_field), text, { text = it; problem = null }, singleLine = false, minLines = 5)
        problem?.let { InlineStatus(stringResource(CorrectionOffers.problemText(it), it.other.orEmpty()), Modifier.testTag("dictionary-problem"), StatusKind.Problem) }
    }
}

/** Confirms the text another app selected before it joins the dictionary. */
@Composable internal fun AddToDictionaryDialog(selected: String, onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    // Keyed on the selection: a new selection delivered to the open screen replaces the typed text.
    var text by remember(selected) { mutableStateOf(selected) }
    QuietDialog(
        title = stringResource(R.string.dictionary_add_title),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.dictionary_add_confirm),
        confirmEnabled = text.isNotBlank(),
        onConfirm = { onAdd(text) },
    ) {
        Text(
            stringResource(R.string.dictionary_add_helper),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FormField(stringResource(R.string.dictionary_add_field), text, { text = it })
    }
}
