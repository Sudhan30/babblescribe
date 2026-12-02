@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The encrypted voice archive: export every saved recording to a file, restore one with its recovery key. It lives on the Backup
 * screen (it was Library's "Audio backup" section). The archive format, [VoiceArchive], and its recovery key are unchanged.
 */
/**
 * What a restore needs to remember across a rotation while the file picker is open: the key typed for it, and, once it worked with a key other than
 * the stored one, the question whether to keep that key. A ViewModel, so a recreated screen neither falls back to the stored key nor loses the question.
 */
internal class VoiceArchiveViewModel : androidx.lifecycle.ViewModel() {
    var restoreKey by mutableStateOf("")
    /** The key a finished restore used when it differs from the stored one: asked about, never silently kept. */
    var offerKey by mutableStateOf("")
    var offerCount by mutableStateOf(0)
    fun clearAll() { restoreKey = ""; offerKey = ""; offerCount = 0 }
}

@Composable internal fun VoiceArchiveSection(c: Context, keys: BackupKeyStore = remember { AndroidBackupKeyStore(c) }) {
    val state: VoiceArchiveViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    ClearCopiedKeyOnReturn(c)
    val store = remember { VoiceRecordingStore.get(c) }
    var recovery by remember { mutableStateOf(keys.read()) }
    var confirmingKey by remember { mutableStateOf(false) }
    // What is typed in the key dialog. The stored key is not touched until a restore with it has worked, so a wrong paste never replaces it.
    var typedKey by remember { mutableStateOf("") }
    var keyError by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun perform(work: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                message = e.userProblem(c, R.string.archive_file_problem)
            } finally {
                busy = false
            }
        }
    }

    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            perform {
                withContext(Dispatchers.IO) { c.contentResolver.openOutputStream(uri)!!.use { VoiceArchive.export(store, it, recovery) } }
                c.getString(R.string.archive_saved)
            }
        }
    }
    val importArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            perform {
                // The typed key is used for this restore only. The stored key is the one the notes backups use too: it changes only if the person says so below.
                val typed = state.restoreKey
                val count = try {
                    withContext(Dispatchers.IO) {
                        c.contentResolver.openInputStream(uri)!!.use { VoiceArchive.restore(store, it, typed.ifBlank { recovery }) }
                    }
                } finally {
                    state.restoreKey = ""
                }
                if (typed.isNotBlank() && typed != recovery) { state.offerKey = typed; state.offerCount = count }
                state.restoreKey = ""
                c.getString(R.string.archive_restored, count)
            }
        }
    }

    Section(stringResource(R.string.archive_section), style = GroupStyle.Primary) {
        CardBody(spacing = Spacing.s12) {
            // Same order as the backup file card above: intro, status, full width actions, then the disclosure link last.
            Text(stringResource(R.string.archive_summary), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline)
            }
            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (recovery.isBlank()) {
                SecondaryButton(
                    stringResource(R.string.archive_create_key),
                    {
                        recovery = BackupRecoveryKey.generate()
                        keys.write(recovery)
                        typedKey = recovery; keyError = ""
                        confirmingKey = true
                    },
                    Modifier.fillMaxWidth().testTag("archive-create-key"),
                )
            } else {
                SecondaryButton(
                    stringResource(R.string.archive_export_button),
                    { exportArchive.launch("BabbleScribe-voices.babbleflowvoice") },
                    Modifier.fillMaxWidth(),
                    enabled = !busy,
                )
                TextAction({ typedKey = recovery; keyError = ""; confirmingKey = true }) { Text(stringResource(R.string.archive_key_and_restore)) }
            }
            LearnMoreSettings(stringResource(R.string.archive_detail), Modifier.testTag("archive-learn-more"))
        }
    }

    if (state.offerKey.isNotEmpty()) {
        AdaptiveAlertDialog(
            onDismissRequest = { state.clearAll() },
            title = { Text(stringResource(R.string.archive_use_key_title)) },
            text = { Text(stringResource(R.string.archive_use_key_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            confirmButton = {
                TextButton({
                    val newKey = state.offerKey; val n = state.offerCount
                    state.clearAll()
                    runCatching { keys.write(newKey) }
                        .onSuccess { recovery = newKey; message = c.getString(R.string.archive_key_now_used) }
                        .onFailure { message = c.getString(R.string.archive_restored_key_failed, n) }
                }) { Text(stringResource(R.string.archive_use_key_yes)) }
            },
            dismissButton = { TextButton({ state.clearAll() }) { Text(stringResource(R.string.archive_use_key_no)) } },
        )
    }

    if (confirmingKey) {
        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { SensitiveClip.clearPending(c, onlyExpired = false) } }
        AdaptiveAlertDialog(
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOff),
            onDismissRequest = { confirmingKey = false },
            title = { Text(stringResource(R.string.archive_key_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                    Text(
                        stringResource(R.string.archive_key_body),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Masked like every key field; the eye shows it. A problem with the key is said here, in front of the field, not on the card behind.
                    FormField(
                        stringResource(R.string.archive_key_field, BackupNames.RECOVERY_KEY_PREFIX, LegacyFormat.LEGACY_RECOVERY_KEY_PREFIX),
                        typedKey, { typedKey = it; keyError = "" }, Modifier.testTag("archive-key-field"), secret = true,
                    )
                    InlineStatus(keyError, Modifier.testTag("archive-key-error"), kind = StatusKind.Problem)
                    // The dialog stays open after a copy, and a copied key is taken back from the clipboard when the dialog closes.
                    TextAction({ SecureClipFor.copyKey(c, recovery) }, Modifier.testTag("archive-key-copy")) { Text(stringResource(R.string.archive_copy_key)) }
                }
            },
            confirmButton = {
                TextButton({
                    runCatching { BackupRecoveryKey.normalize(typedKey) }
                        .onSuccess { normalized ->
                            state.restoreKey = normalized
                            confirmingKey = false
                            importArchive.launch(arrayOf("*/*"))
                        }
                        .onFailure { keyError = it.userProblem(c, R.string.archive_key_invalid) }
                }) { Text(stringResource(R.string.archive_choose_restore)) }
            },
            dismissButton = { TextButton({ confirmingKey = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** The voice archive key on the clipboard through [SensitiveClip]: marked sensitive, cleared after a minute, and said out loud. */
internal object SecureClipFor {
    const val ARCHIVE_KEY_LABEL = "BabbleScribe voice archive key"
    fun copyKey(c: Context, key: String) {
        if (key.isBlank()) return
        SensitiveClip.copy(c, ARCHIVE_KEY_LABEL, key)
        c.notice(c.getString(R.string.l10n_bk_key_copied))
    }
}

/**
 * A copied key is taken back when the app returns to the front after the minute is up (the timer cannot read the clipboard while the app is in the
 * background), and when the window regains focus (Android 10 and later let an app read the clipboard only then).
 */
@Composable internal fun ClearCopiedKeyOnReturn(c: Context) {
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(lifecycle, view) {
        val focus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (hasFocus) SensitiveClip.clearPending(c, onlyExpired = true) }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event -> if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) SensitiveClip.clearPending(c, onlyExpired = true) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
        }
    }
}
