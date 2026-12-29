package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Shows the exact text first, then writes that same string to the file the user picks. The text is built once when the dialog
 * opens, so what is previewed is what is saved. Cancelling anywhere writes nothing.
 */
@Composable internal fun DiagnosticsDialog(c: Context, entries: List<TranscriptEntry>, notify: (String) -> Unit, onDismiss: () -> Unit) {
    // Built once, off the main thread (it reads the usage record), so what is previewed is what is saved.
    val built by produceState<String?>(null) { value = withContext(Dispatchers.IO) { Diagnostics.render(Diagnostics.collect(c, entries)) } }
    val text = built.orEmpty()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            saving = true
            var written = false
            try {
                // The picker can answer before the text is built (the activity was recreated), so wait for it rather than save an empty file.
                val body = snapshotFlow { built }.first { it != null }.orEmpty()
                val ok = withContext(Dispatchers.IO) { writeDiagnostics(c.contentResolver, uri, body) }
                written = true
                saving = false
                notify(c.getString(if (ok) R.string.l10n_su_d_saved else R.string.l10n_su_d_save_failed))
                if (ok) onDismiss()
            } finally {
                // Cancelled while waiting or writing: the picker already created the document, so remove it rather than leave an empty file.
                if (!written) withContext(NonCancellable) { saving = false;withContext(Dispatchers.IO) { runCatching { android.provider.DocumentsContract.deleteDocument(c.contentResolver, uri) } } }
            }
        }
    }
    EditorialDialog(
        stringResource(R.string.l10n_su_d_title), onDismiss = { if (!saving) onDismiss() }, confirmText = stringResource(R.string.l10n_su_d_save), confirmEnabled = !saving && built != null,
        onConfirm = { save.launch("BabbleScribe-diagnostics-${LocalDate.now()}.txt") },
    ) {
        if (built == null || saving) {
            AppProgress(Modifier.fillMaxWidth().testTag("diagnostics-progress"))
            Text(androidx.compose.ui.res.stringResource(if (saving) R.string.diagnostics_saving else R.string.diagnostics_preparing), style = MaterialTheme.typography.bodyMedium)
        }
        Text(stringResource(R.string.l10n_su_d_body), style = MaterialTheme.typography.bodyMedium)
        // The report holds no transcripts, audio, keys or addresses (see Diagnostics), so it may be selected and copied.
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp))
        }
    }
}
