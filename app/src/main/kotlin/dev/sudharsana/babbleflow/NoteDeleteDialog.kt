package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog

/**
 * The dialog for deleting one note. It states what leaves the phone. The server checkbox shows only when [offerServer] is true (the
 * recording names the user's server). When [sharedAudio] is true another note uses the audio: the checkbox is hidden and a line says
 * the audio stays. When [uncheckedAudio] is true no readable note uses it but a note that could not be read might: the checkbox is hidden too and a line says it stays on this phone. [serverWaits] adds the line that a ticked server delete waits while On this phone only is on. [refusal] shows why the
 * last attempt deleted nothing. [enabled] is false until the recording facts have loaded; [working] blocks Keep and dismissal while a delete runs.
 */
@Composable internal fun NoteDeleteDialog(
    offerServer: Boolean, alsoServer: Boolean, refusal: DeleteRefusal?, enabled: Boolean,
    onAlsoServer: (Boolean) -> Unit, onConfirm: () -> Unit, onDismiss: () -> Unit,
    sharedAudio: Boolean = false, serverWaits: Boolean = false, uncheckedAudio: Boolean = false,
    working: Boolean = false,
    titleRes: Int = R.string.delete_note_title, bodyRes: Int = R.string.delete_note_body, keepRes: Int = R.string.delete_note_keep,
) {
    AdaptiveAlertDialog(
        // While a delete runs, a dismissal would cancel the dialog's own coroutine scope halfway, so it is ignored.
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(titleRes)) },
        text = {
            androidx.compose.foundation.layout.Column {
                Text(stringResource(bodyRes))
                if (sharedAudio) {
                    Text(stringResource(R.string.delete_note_shared_audio), Modifier.testTag("delete-shared-audio"), style = MaterialTheme.typography.bodySmall)
                } else if (uncheckedAudio) {
                    Text(stringResource(R.string.delete_note_unchecked_audio), Modifier.testTag("delete-unchecked-audio"), style = MaterialTheme.typography.bodySmall)
                } else if (offerServer) {
                    Row(
                        Modifier.fillMaxWidth().testTag("delete-also-server")
                            .toggleable(alsoServer, role = Role.Checkbox, onValueChange = onAlsoServer),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(alsoServer, null)
                        Text(stringResource(R.string.delete_note_also_server))
                    }
                    Text(stringResource(R.string.delete_note_server_profiles), style = MaterialTheme.typography.bodySmall)
                    if (alsoServer && serverWaits) {
                        Text(stringResource(R.string.delete_note_server_waits), Modifier.testTag("delete-server-waits"), style = MaterialTheme.typography.bodySmall)
                    }
                }
                when (refusal) {
                    DeleteRefusal.Busy -> Text(stringResource(R.string.delete_note_busy), Modifier.testTag("delete-refusal"), color = MaterialTheme.colorScheme.error)
                    DeleteRefusal.ServerNotPaired -> Text(stringResource(R.string.delete_server_not_paired), Modifier.testTag("delete-refusal"), color = MaterialTheme.colorScheme.error)
                    DeleteRefusal.InUse -> Text(stringResource(R.string.delete_take_in_use), Modifier.testTag("delete-refusal"), color = MaterialTheme.colorScheme.error)
                    null -> {}
                }
            }
        },
        confirmButton = {
            TextButton(onConfirm, enabled = enabled && !working, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = { TextButton(onDismiss, enabled = !working) { Text(stringResource(keepRes)) } },
    )
}
