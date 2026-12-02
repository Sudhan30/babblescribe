@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.FlowRow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.KeyBlock
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** The number of the Google consent flow that is waiting for its answer, kept in the screen's saved state. 0 when none. */
@Composable internal fun rememberConsentFlow() = rememberSaveable { mutableStateOf(0L) }

@Composable internal fun BackupScreen(
    activity: ComponentActivity, controller: BackupViewModel,
    /** The Google account backup of this build. Null in the GitHub build, where the section never appears. */
    cloud: CloudBackup? = remember(activity) { cloudBackup(activity) },
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    // Saved with the screen's state: after a rotation or a process death the consent result still arrives with its flow number.
    var consentFlow by rememberConsentFlow()
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val flow = consentFlow
        consentFlow = 0
        cloud?.resolutionResult(scope, if (result.resultCode == Activity.RESULT_OK) result.data else null, flow)
    }
    LaunchedEffect(cloud) { cloud?.refresh() }
    var recoveryInput by remember { mutableStateOf("") }
    var keySaved by remember(state.shownKey) { mutableStateOf(false) }
    var restoreSettings by remember(state.preview) { mutableStateOf(false) }
    LaunchedEffect(state.unlock) { if (!state.unlock) recoveryInput = "" }
    DisposableEffect(Unit) {
        onDispose {
            controller.dismissKey()
            controller.dismissRestore()
        }
    }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) controller.exportFile(uri)
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            recoveryInput = ""
            controller.selectFile(uri)
        }
    }

    fun createFile() {
        create.launch("BabbleScribe-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss"))}.babbleflow")
    }

    val lastFileBackup = activity.appPrefs().getLong("last_file_backup", 0)

    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(
                stringResource(R.string.l10n_bk_headline),
                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.l10n_bk_intro),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = Spacing.s8))
            InlineStatus(state.message, Modifier.padding(top = Spacing.s8), kind = if (state.problem) StatusKind.Problem else StatusKind.Neutral)
        }

        cloud?.let { google ->
            CloudBackupSection(
                google,
                onConnect = { google.connect(scope) { sender, flow -> consentFlow = flow; consent.launch(IntentSenderRequest.Builder(sender).build()) } },
                onDisconnect = { google.disconnect(scope) },
            )
        }

        Section(stringResource(R.string.l10n_bk_file_section), style = GroupStyle.Primary) {
            CardBody(spacing = Spacing.s12) {
                Text(
                    // The local wording leaves the file extension out: at large text sizes the long token breaks mid word in a narrow card.
                    if (cloud != null) stringResource(R.string.l10n_bk_file_intro, BackupNames.BACKUP_EXTENSION) else stringResource(R.string.l10n_bk_file_intro_local),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(state.includeVersions, enabled = !state.busy, role = Role.Checkbox) { controller.setIncludeVersions(it) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(state.includeVersions, null, enabled = !state.busy)
                    Text(
                        stringResource(R.string.l10n_bk_include_versions),
                        Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium,
                    )
                }
                PrimaryButton(
                    stringResource(R.string.l10n_bk_create),
                    { if (state.hasKey) createFile() else controller.showKey("file") },
                    Modifier.fillMaxWidth(), enabled = !state.busy,
                )
                SecondaryButton(stringResource(R.string.l10n_bk_restore_file), { open.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), enabled = !state.busy)
            }
            if (state.hasKey) {
                NavRow(stringResource(R.string.l10n_bk_recovery_key), stringResource(R.string.l10n_bk_recovery_key_sub), { if (!state.busy) controller.showKey() }, Modifier.padding(top = Spacing.s8))
            }
            if (lastFileBackup > 0) {
                val stamp = Instant.ofEpochMilli(lastFileBackup).atZone(ZoneId.systemDefault()).toLocalDateTime()
                    .format(DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm"))
                Text(
                    stringResource(R.string.l10n_bk_last_file, stamp),
                    Modifier.padding(top = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LearnMoreSettings(
                stringResource(if (cloud != null) R.string.l10n_bk_file_learn else R.string.l10n_bk_file_learn_local),
            )
        }

        VoiceArchiveSection(activity)

        Column {
            Text(
                stringResource(R.string.l10n_bk_key_note),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LearnMoreSettings(
                stringResource(R.string.l10n_bk_includes_body),
                label = stringResource(R.string.l10n_bk_includes_label),
            )
        }
    }

    state.shownKey?.let { key -> RecoveryKeyDialog(activity, controller, key, state, keySaved, ::createFile) { keySaved = it } }

    if (state.unlock) {
        EditorialDialog(
            stringResource(R.string.l10n_bk_unlock_title), onDismiss = controller::dismissRestore,
            confirmText = stringResource(R.string.l10n_bk_unlock_confirm), onConfirm = { controller.unlock(recoveryInput) },
            confirmEnabled = !state.busy && recoveryInput.isNotBlank(),
            dismissEnabled = !state.busy, onDismissClick = controller::dismissRestore,
        ) {
            DialogText(stringResource(R.string.l10n_bk_unlock_paste, BackupNames.RECOVERY_KEY_PREFIX))
            LearnMoreSettings(stringResource(R.string.l10n_bk_unlock_legacy, LegacyFormat.LEGACY_RECOVERY_KEY_PREFIX))
            FormField(
                stringResource(R.string.l10n_bk_recovery_key), recoveryInput, { if (!state.busy) recoveryInput = it.take(500) },
                secret = true, monospace = true,
            )
            if (state.hasKey) {
                TextButton({ recoveryInput = controller.existingKey() }, enabled = !state.busy) { Text(stringResource(R.string.l10n_bk_use_phone_key)) }
            }
            InlineStatus(state.message, kind = StatusKind.Problem)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }

    state.preview?.let { preview ->
        val created = Instant.ofEpochMilli(preview.createdAt).atZone(ZoneId.systemDefault()).toLocalDate()
        EditorialDialog(
            pluralStringResource(R.plurals.l10n_bk_restore_title, preview.notes, preview.notes), onDismiss = controller::dismissRestore,
            confirmText = stringResource(R.string.l10n_bk_restore_confirm), onConfirm = { controller.restore(restoreSettings) },
            confirmEnabled = !state.busy, dismissEnabled = !state.busy, onDismissClick = controller::dismissRestore,
        ) {
            DialogText(stringResource(R.string.l10n_bk_restore_created, created.toString()) +
                if (preview.versions > 0) " " + pluralStringResource(R.plurals.l10n_bk_versions_restored, preview.versions, preview.versions) else "")
            if (preview.polishing) DialogText(
                if (preview.customPrompt) stringResource(R.string.l10n_bk_includes_polish_prompt)
                else stringResource(R.string.l10n_bk_includes_polish))
            if (preview.snippets > 0) DialogText(
                pluralStringResource(R.plurals.l10n_bk_includes_snippets, preview.snippets, preview.snippets))
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(restoreSettings, enabled = !state.busy, role = Role.Checkbox) { restoreSettings = it },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(restoreSettings, null, enabled = !state.busy)
                Text(
                    restoreSettingsLabel(activity, preview),
                    Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

/** The restore box says everything it replaces: the polishing style (and your own prompt) are part of it when the file carries them. */
internal fun restoreSettingsLabel(c: Context, preview: BackupPreview): String = c.getString(when {
    preview.polishing && preview.customPrompt -> R.string.l10n_bk_restore_label_prompt
    preview.polishing -> R.string.l10n_bk_restore_label_polish
    else -> R.string.l10n_bk_restore_label_plain
})

/** The recovery key in a monospace block. A key you are only viewing starts masked; a new key must be seen to be saved. */
@Composable private fun RecoveryKeyDialog(
    activity: ComponentActivity, controller: BackupViewModel, key: String, state: BackupState,
    saved: Boolean, createFile: () -> Unit, onSaved: (Boolean) -> Unit,
) {
    var revealed by remember(key) { mutableStateOf(state.newKey) }
    EditorialDialog(
        if (state.newKey) stringResource(R.string.l10n_bk_key_title_new) else stringResource(R.string.l10n_bk_key_title_view), onDismiss = controller::dismissKey,
        confirmText = if (state.newKey) stringResource(R.string.l10n_bk_continue) else stringResource(R.string.l10n_bk_done),
        onConfirm = {
            when (controller.confirmKey()) {
                "file" -> createFile()
            }
        },
        confirmEnabled = !state.newKey || saved,
        onDismissClick = controller::dismissKey,
    ) {
        KeyBlock(key, masked = !revealed)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            TextButton({
                val clip = ClipData.newPlainText("BabbleScribe recovery key", key).apply {
                    description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                }
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                activity.notice(activity.getString(R.string.l10n_bk_key_copied))
            }) { Text(stringResource(R.string.l10n_bk_copy_key)) }
            TextButton({ revealed = !revealed }) { Text(if (revealed) stringResource(R.string.l10n_bk_hide_key) else stringResource(R.string.l10n_bk_show_key)) }
        }
        DialogText(stringResource(R.string.l10n_bk_key_outside))
        if (state.newKey) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(saved, role = Role.Checkbox) { onSaved(it) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(saved, null)
                Text(stringResource(R.string.l10n_bk_key_saved), Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium)
            }
        }
        InlineStatus(state.message, kind = StatusKind.Problem)
    }
}
