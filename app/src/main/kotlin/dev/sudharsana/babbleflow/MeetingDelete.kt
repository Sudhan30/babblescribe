package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch

/**
 * Delete from the Meeting view, the one place a meeting can be deleted on its own (Notes opens every meeting row there).
 * With a note it is exactly a note's delete: [NoteDeletion.delete], which refuses during a pass, keeps shared audio and cancels the reminder.
 * Without a note it is [NoteDeletion.deleteTake]. Both use the one dialog, with its server choice.
 */
@Composable internal fun MeetingDeleteDialog(
    c: Context, noteId: String, hasNote: Boolean, studio: StudioState? = null, onDeleted: () -> Unit, onDismiss: () -> Unit,
) {
    val facts by produceState<NoteDeletion.Facts?>(null, noteId, hasNote) {
        value = if (hasNote) NoteDeletion.facts(c, noteId) else NoteDeletion.takeFacts(c, noteId)
    }
    var alsoServer by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<DeleteRefusal?>(null) }
    var working by remember { mutableStateOf(false) }
    val phoneOnly = remember { PhoneOnly.isOn(c) }
    val scope = rememberCoroutineScope()
    val titleRes = if (hasNote) R.string.delete_note_title else R.string.notes_audio_delete_title
    val bodyRes = if (hasNote) R.string.delete_note_body else R.string.notes_audio_delete_body
    val keepRes = if (hasNote) R.string.delete_note_keep else R.string.notes_audio_delete_keep
    // The menu's Delete item sits where this dialog's button can land, so the confirm waits out the double tap timeout (as for a note).
    val armed = rememberArmedAfterTap()
    NoteDeleteDialog(
        offerServer = facts?.offerServer == true, alsoServer = alsoServer, refusal = refusal, enabled = facts != null && !working && armed, working = working,
        onAlsoServer = { if (armed) { alsoServer = it; refusal = null } },
        sharedAudio = facts?.shared == true, serverWaits = phoneOnly, uncheckedAudio = facts?.unchecked == true,
        titleRes = titleRes, bodyRes = bodyRes, keepRes = keepRes,
        onConfirm = {
            working = true
            scope.launch {
                val state = studio ?: RecordingRuntime.peek()?.state?.value
                runCatching { if (hasNote) NoteDeletion.delete(c, noteId, alsoServer, state) else NoteDeletion.deleteTake(c, noteId, alsoServer, state) }
                    .onSuccess { result -> if (result == null) onDeleted() else { refusal = result; working = false } }
                    .onFailure { working = false; onDismiss(); c.notice(c.getString(R.string.recordings_action_failed)) }
            }
        },
        onDismiss = onDismiss,
    )
}
