package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.components.ChoiceListDialog

/**
 * The writing connection chooser: the connection list, then that connection's model. It saves nothing itself; [onSave] gets the choice
 * (null for "GPU server, or choose later"), so Settings and the note screen share one chooser and each reports the save its own way.
 */
@Composable internal fun WritingConnectionChooser(
    c: Context, selectedId: String, selectedModel: String, onSave: (WritingChoice?) -> Unit, onDismiss: () -> Unit,
) {
    val connections = remember { Connections.all(c) }
    var listOpen by remember { mutableStateOf(true) }
    var modeling by remember { mutableStateOf<Connection?>(null) }
    if (listOpen) {
        // "GPU server" is only an answer when one is paired; otherwise the empty choice just means "not chosen yet".
        val paired = remember { Connections.get(c, PAIRED_SERVER_ID) != null }
        val options = listOf("" to if (paired) c.getString(R.string.l10n_su_w_paired_later) else c.getString(R.string.writing_choose_later)) +
            connections.filter { it.supports(Task.POLISH) && it.kind != ConnectionKind.PAIRED }.map { it.id to "${it.name} · ${connectionHost(it.baseUrl)}" }
        ChoiceListDialog(
            c.getString(R.string.l10n_su_w_title), options, selectedId,
            { id ->
                val picked = connections.firstOrNull { it.id == id }
                when {
                    id.isEmpty() -> onSave(null)
                    picked != null -> modeling = picked
                }
            },
            { listOpen = false; if (modeling == null) onDismiss() }, protectTaps = true
        )
    }
    modeling?.let { connection ->
        ModelStepDialog(
            c, connection, Task.POLISH, c.getString(R.string.l10n_su_w_pick_model, connection.name),
            if (selectedId == connection.id) selectedModel else defaultModel(connection, Task.POLISH), null, c.getString(R.string.l10n_su_w_use_model),
            onDismiss = { modeling = null; listOpen = true },
            onConfirm = { model, _ -> onSave(WritingChoice(1, connection.id, model.trim())); modeling = null; onDismiss() },
        )
    }
}
