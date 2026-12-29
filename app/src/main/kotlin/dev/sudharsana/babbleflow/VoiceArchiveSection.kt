@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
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
 * The voice archive run and everything it has to remember. It belongs to the activity, so a rotation or leaving the Backup screen keeps the
 * progress, the result and the question whether to keep a key. A run is not tied to the screen that started it.
 */
internal class VoiceArchiveViewModel : ViewModel() {
    /** The key typed for the restore whose file picker is open. Cleared when the run ends or the picker is cancelled. */
    var restoreKey by mutableStateOf("")
    /** The key a finished restore used when it differs from the stored one: asked about, never silently kept. */
    var offerKey by mutableStateOf("")
    var offerCount by mutableStateOf(0)
    var busy by mutableStateOf(false)
        private set
    /** What the last run said, put into words by the screen that shows it, so it follows the current language. */
    var message by mutableStateOf<((Context) -> String)?>(null)

    fun clearAll() { restoreKey = ""; offerKey = ""; offerCount = 0 }

    /** The screen was left. A run in progress keeps everything; otherwise no typed key or old result stays in memory. */
    fun screenLeft() {
        if (busy) return
        clearAll()
        message = null
    }

    /** [work] must hold only the application context: it can outlive the screen. */
    fun perform(work: suspend () -> (Context) -> String) {
        if (busy) {
            restoreKey = ""
            return
        }
        busy = true
        viewModelScope.launch {
            try {
                message = work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                message = when (e) {
                    is ArchivePartTooLarge -> partTooLarge(e.createdAt)
                    is RestoreEndedByDeleteAll -> { _ -> "" }
                    else -> { c -> e.userProblem(c, R.string.archive_file_problem) }
                }
            } finally {
                restoreKey = ""
                busy = false
            }
        }
    }
}

/** Names the recording by when it was made, as Notes does, in the language of the screen that shows it. */
private fun partTooLarge(createdAt: Long): (Context) -> String = { c ->
    val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, c.resources.configuration.locales[0])
    c.getString(R.string.archive_part_too_large, format.format(java.util.Date(createdAt)))
}

/** Runs [write]. However it ends short, the unfinished file cannot be restored, so [remove] takes it away. */
internal fun orRemove(remove: () -> Unit, write: () -> Unit) {
    var done = false
    try { write(); done = true } finally { if (!done) runCatching(remove) }
}

/** Writes the archive to what [open] gives. An export that ends short leaves no file behind ([remove]). */
internal fun exportArchive(store: VoiceRecordingStore, key: String, remove: () -> Unit, open: () -> java.io.OutputStream) =
    orRemove(remove) { open().use { VoiceArchive.export(store, it, key) } }

private fun said(id: Int, vararg args: Any): (Context) -> String = { it.getString(id, *args) }

/**
 * [hasKey] is whether the backup file card above has stored a key, so this card reads it again when that changes. A new key is made by that card:
 * [onCreateKey] opens its dialog, where the key is stored only once the person says it is saved, and is false when the stored key cannot be read.
 */
@Composable internal fun VoiceArchiveSection(c: Context, keys: BackupKeyStore = remember { AndroidBackupKeyStore(c) }, hasKey: Boolean = false, onCreateKey: () -> Boolean = { true }) {
    val activity = c as? ComponentActivity
    val state: VoiceArchiveViewModel = viewModel(viewModelStoreOwner = activity ?: checkNotNull(LocalViewModelStoreOwner.current))
    ClearCopiedKeyOnReturn(c)
    DisposableEffect(state) { onDispose { if (activity?.isChangingConfigurations != true) state.screenLeft() } }
    val app = c.applicationContext
    val store = remember { VoiceRecordingStore.get(app) }
    var recovery by remember(hasKey) { mutableStateOf(keys.read()) }
    var confirmingKey by remember { mutableStateOf(false) }
    // What is typed in the key dialog. The stored key is not touched until a restore with it has worked, so a wrong paste never replaces it.
    var typedKey by remember { mutableStateOf("") }
    var keyError by remember { mutableStateOf("") }

    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) {
            // Read now, not when the card was drawn: the key may have changed since.
            val key = keys.read()
            state.perform {
                withContext(Dispatchers.IO) {
                    exportArchive(store, key, { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) }) {
                        app.contentResolver.openOutputStream(uri)!!
                    }
                }
                said(R.string.archive_saved)
            }
        }
    }
    val importArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            state.restoreKey = ""
        } else {
            // The typed key is used for this restore only. The stored key is the one the notes backups use too: it changes only if the person says so below.
            val typed = state.restoreKey
            val stored = keys.read()
            val model = state
            state.perform {
                val count = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)!!.use { VoiceArchive.restore(store, it, typed.ifBlank { stored }) }
                }
                if (typed.isNotBlank() && typed != stored) { model.offerKey = typed; model.offerCount = count }
                said(R.string.archive_restored, count)
            }
        }
    }

    Section(stringResource(R.string.archive_section), style = GroupStyle.Primary) {
        CardBody(spacing = Spacing.s12) {
            // Same order as the backup file card above: intro, status, full width actions, then the disclosure link last.
            Text(stringResource(R.string.archive_summary), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.busy) {
                AppProgress(Modifier.fillMaxWidth())
            }
            state.message?.let {
                Text(it(c), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (recovery.isBlank()) {
                SecondaryButton(
                    stringResource(R.string.archive_create_key),
                    {
                        // The read that drew the card may have failed for a moment: read again, so a stored key brings its buttons back.
                        if (onCreateKey()) recovery = keys.read() else state.message = said(R.string.recordings_action_failed)
                    },
                    Modifier.fillMaxWidth().testTag("archive-create-key"),
                )
            } else {
                SecondaryButton(
                    stringResource(R.string.archive_export_button),
                    { exportArchive.launch("BabbleScribe-voices.babbleflowvoice") },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy,
                )
                TextAction({
                    // Read now: another window may have changed the key since the card was drawn.
                    recovery = keys.read().ifBlank { recovery }
                    typedKey = recovery; keyError = ""; confirmingKey = true
                }) { Text(stringResource(R.string.archive_key_and_restore)) }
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
                        .onSuccess { recovery = newKey; state.message = said(R.string.archive_key_now_used) }
                        .onFailure { state.message = said(R.string.archive_restored_key_failed, n) }
                }) { Text(stringResource(R.string.archive_use_key_yes)) }
            },
            dismissButton = { TextButton({ state.clearAll() }) { Text(stringResource(R.string.archive_use_key_no)) } }, protectTaps = true
        )
    }

    if (confirmingKey) {
        DisposableEffect(Unit) { onDispose { SensitiveClip.clearPending(c, onlyExpired = false) } }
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
                TextButton(enabled = !state.busy, onClick = {
                    runCatching { BackupRecoveryKey.normalize(typedKey) }
                        .onSuccess { normalized ->
                            state.restoreKey = normalized
                            confirmingKey = false
                            importArchive.launch(arrayOf("*/*"))
                        }
                        .onFailure { keyError = it.userProblem(c, R.string.archive_key_invalid) }
                }) { Text(stringResource(R.string.archive_choose_restore)) }
            },
            dismissButton = { TextButton({ confirmingKey = false }) { Text(stringResource(R.string.cancel)) } }, protectTaps = true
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
    DisposableEffect(lifecycle, view) {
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
