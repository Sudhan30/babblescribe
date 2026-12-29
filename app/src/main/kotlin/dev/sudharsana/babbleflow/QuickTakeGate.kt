package dev.sudharsana.babbleflow

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog

/**
 * Stops a bottom bar or Home Record from replacing text that is not saved. The fact is [StudioState.holdsUnsavedText], read from the controller,
 * so the tile and widget can read the same one. [guard] runs the start only when nothing would be lost; otherwise it asks and reports that nothing
 * started, so the bar's gesture ends cleanly (its finger down never became a take).
 */
internal class QuickTakeGate {
    var asking by mutableStateOf(false)
        private set
    /** What the question says would be lost. */
    var body = R.string.l10n_su_q_body
        private set

    /** Returns [begin]'s result, or false after opening the question when [state] holds unsaved text. */
    fun guard(state: StudioState, begin: () -> Boolean): Boolean {
        if (state.holdsUnsavedText) {
            // A saved take that only waits on a polishing retry loses no text, so the question says what can no longer be done instead.
            val saved = state.phase == StudioPhase.READY && state.entryId != null && !state.draftDirty && !state.saving && !state.copyPending
            body = if (saved) R.string.studio_new_retry_body else R.string.l10n_su_q_body
            asking = true
            return false
        }
        return begin()
    }

    fun dismiss() { asking = false }
}

/** The one "Start a new recording?" question, shared by the Recorder's New recording and the bar. */
@Composable internal fun NewRecordingConfirm(onStart: () -> Unit, onKeep: () -> Unit, body: Int = R.string.l10n_su_q_body) {
    AdaptiveAlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.l10n_su_q_title)) },
        text = { Text(stringResource(body)) },
        confirmButton = { TextButton(onStart, Modifier.testTag("new-recording-start")) { Text(stringResource(R.string.l10n_su_q_start)) } },
        dismissButton = { TextButton(onKeep, Modifier.testTag("new-recording-keep")) { Text(stringResource(R.string.l10n_su_q_keep)) } }, protectTaps = true
    )
}

/** Shows the gate's question. Start runs [begin] (which must start and lock the take, as no finger is down any more). */
@Composable internal fun QuickTakeGateDialog(gate: QuickTakeGate, begin: () -> Unit) {
    if (gate.asking) NewRecordingConfirm(onStart = { gate.dismiss(); begin() }, onKeep = gate::dismiss, body = gate.body)
}
