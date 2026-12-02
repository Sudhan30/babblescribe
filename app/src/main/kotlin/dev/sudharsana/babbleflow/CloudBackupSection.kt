@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.FlowRow

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.FormField
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.StatusKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The "Google account backup" section of the backup screen (ADR-008 section 10): connect and disconnect. It reads local state only,
 * so opening the screen never touches the network. Backup, restore and the password come in later PRs.
 */
@Composable internal fun CloudBackupSection(cloud: CloudBackup, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    val ui by cloud.ui.collectAsState()
    val status by cloud.backup.collectAsState()
    val restore by cloud.restore.collectAsState()
    var confirmDisconnect by remember { mutableStateOf(false) }
    var passwordDialog by remember { mutableStateOf(false) }
    var changeDialog by remember { mutableStateOf(false) }
    var startOverDialog by remember { mutableStateOf(false) }
    var deleteDialog by remember { mutableStateOf(false) }
    var alsoDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // A dialog closes when its work finished (a failure keeps it open with the message).
    var doneSeen by remember { mutableStateOf(status.adminDone) }
    LaunchedEffect(status.adminDone) {
        if (status.adminDone != doneSeen) { doneSeen = status.adminDone; changeDialog = false; startOverDialog = false; deleteDialog = false }
    }
    Section(stringResource(R.string.l10n_bk_google_section), style = GroupStyle.Primary) {
        CardBody(spacing = Spacing.s12) {
            if (BuildConfig.OWNER_BACKUP_VALIDATION) {
                DialogText(androidx.compose.ui.res.stringResource(R.string.google_backup_owner_validation))
                cloud.performanceCheck?.let { flow ->
                    val check by flow.collectAsState()
                    SecondaryButton(
                        androidx.compose.ui.res.stringResource(if (check.running) R.string.google_backup_check_running else R.string.google_backup_check_speed),
                        { cloud.checkBackupPerformance() }, Modifier.fillMaxWidth(), enabled = !check.running,
                    )
                    check.medianMs?.let { ms ->
                        Text(androidx.compose.ui.res.stringResource(if (check.passed) R.string.google_backup_check_passed else R.string.google_backup_check_slow, ms),
                            color = if (check.passed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                    }
                    if (check.failed) Text(androidx.compose.ui.res.stringResource(R.string.google_backup_check_failed), color = MaterialTheme.colorScheme.error)
                }
            }
            when (ui.mode) {
                CloudBackupMode.NEEDS_PLAY_SERVICES -> Text(
                    stringResource(R.string.l10n_bk_needs_play),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CloudBackupMode.OFF, CloudBackupMode.CONNECTING -> {
                    Text(
                        stringResource(R.string.l10n_bk_google_intro),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PrimaryButton(stringResource(R.string.l10n_bk_connect), onConnect, Modifier.fillMaxWidth(), enabled = ui.mode == CloudBackupMode.OFF)
                    if (ui.mode == CloudBackupMode.CONNECTING) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                CloudBackupMode.ON -> {
                    Text(
                        stringResource(R.string.l10n_bk_connected_as, ui.email.orEmpty()),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (status.available) {
                        BackupControls(cloud, status, onTurnOn = { passwordDialog = true }, onChange = { changeDialog = true }, onStartOver = { startOverDialog = true }, onDelete = { deleteDialog = true })
                        RestoreControls(cloud, status, restore, scope)
                    }
                    SecondaryButton(stringResource(R.string.l10n_bk_disconnect), { confirmDisconnect = true }, Modifier.fillMaxWidth(), enabled = !status.running && !status.settingUp && !status.adminBusy)
                }
                CloudBackupMode.DISCONNECTING -> {
                    Text(
                        stringResource(R.string.l10n_bk_disconnecting),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            InlineStatus(cloudText(ui.message).orEmpty())
        }
    }
    if (passwordDialog) {
        BackupPasswordDialog(
            cloud, ui.email.orEmpty().substringBefore('@'), settingUp = status.settingUp, message = status.message,
            onDismiss = { passwordDialog = false },
            onConfirm = { password ->
                cloud.setUpBackup(scope, password, status.includeVersions, status.includeSettings)
            },
        )
        // The dialog closes by itself once the keys exist.
        LaunchedEffect(status.setUp, status.settingUp) { if (status.setUp && !status.settingUp) passwordDialog = false }
    }
    if (restore.stage == RestoreStage.NEEDS_PASSWORD) {
        RestorePasswordDialog(restore.message, onDismiss = { cloud.dismissRestore() }, onConfirm = { password -> cloud.findBackups(scope, password) })
    }
    if (confirmDisconnect) {
        EditorialDialog(
            stringResource(R.string.l10n_bk_disconnect_title), onDismiss = { confirmDisconnect = false },
            confirmText = stringResource(R.string.l10n_bk_disconnect), onConfirm = {
                confirmDisconnect = false
                if (alsoDelete && status.setUp) cloud.disconnect(scope, alsoDeleteBackups = true) else onDisconnect()
                alsoDelete = false
            },
            onDismissClick = { confirmDisconnect = false },
        ) {
            DialogText(stringResource(R.string.l10n_bk_disconnect_body, ui.email.orEmpty()))
            if (status.setUp) ToggleRow(stringResource(R.string.l10n_bk_also_delete), alsoDelete, true) { alsoDelete = it }
        }
    }
    if (changeDialog) {
        ChangePasswordDialog(
            cloud, ui.email.orEmpty().substringBefore('@'), busy = status.adminBusy, message = status.message,
            onDismiss = { changeDialog = false }, onConfirm = { old, new -> cloud.changePassword(scope, old, new) },
        )
    }
    if (startOverDialog) {
        StartOverDialog(
            cloud, ui.email.orEmpty().substringBefore('@'), busy = status.adminBusy, message = status.message,
            onDismiss = { startOverDialog = false }, onConfirm = { new -> cloud.startOver(scope, new) },
        )
    }
    if (deleteDialog) {
        EditorialDialog(
            stringResource(R.string.l10n_bk_delete_title), onDismiss = { if (!status.adminBusy) deleteDialog = false },
            confirmText = if (status.adminBusy) stringResource(R.string.l10n_bk_working) else stringResource(R.string.l10n_bk_delete_confirm), onConfirm = { cloud.deleteBackups(scope) },
            confirmEnabled = !status.adminBusy, dismissEnabled = !status.adminBusy, onDismissClick = { deleteDialog = false },
        ) {
            DialogText(stringResource(R.string.l10n_bk_delete_body, ui.email.orEmpty()))
            if (status.adminBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            InlineStatus(cloudText(status.message).orEmpty(), kind = StatusKind.Problem)
        }
    }
}

/** The line for a Settings backup that is not today's, or null. The snippets file on this phone could not be read, so the new backup did not replace the Settings. */
internal fun settingsNoteText(c: Context, note: String?): String? {
    if (note == null) return null
    val why = c.getString(if (note.endsWith("/unfit")) R.string.l10n_bk_why_unfit else R.string.l10n_bk_why_unread)
    val kind = note.removeSuffix("/unfit")
    return when {
        kind == "left_out" -> c.getString(R.string.l10n_bk_note_left_out, why)
        kind.startsWith("frozen:") -> kind.removePrefix("frozen:").toLongOrNull()?.let {
            c.getString(R.string.l10n_bk_note_frozen, Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd MMM yyyy")), why)
        }
        else -> null
    }
}

/** "Recordings (56 · 2.3 GB)": what is on this phone, from file sizes only. */
internal fun recordingsLabel(c: Context, status: CloudBackupStatus): String =
    if (status.recordingCount == 0) c.getString(R.string.l10n_bk_recordings) else c.getString(R.string.l10n_bk_recordings_count, status.recordingCount, backupSize(status.recordingBytes))

internal fun backupSize(bytes: Long): String {
    val mb = bytes / (1024 * 1024)
    return if (mb >= 1024) String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0) else "$mb MB"
}

/** Notes and settings pickers, then Turn on backup or Back up now. Only built when [CloudBackupStatus.available]. */
@Composable private fun BackupControls(
    cloud: CloudBackup, status: CloudBackupStatus, onTurnOn: () -> Unit, onChange: () -> Unit = {}, onStartOver: () -> Unit = {}, onDelete: () -> Unit = {},
) {
    val deviceCheck = cloud.performanceCheck?.collectAsState()?.value
    if (!BuildConfig.OWNER_BACKUP_VALIDATION) Text(
        stringResource(R.string.l10n_bk_debug_only),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error,
    )
    Text(stringResource(R.string.l10n_bk_what_to_back_up), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
    Text(stringResource(R.string.l10n_bk_notes), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    ToggleRow(stringResource(R.string.l10n_bk_include_versions), status.includeVersions, !status.running && !status.settingUp) { cloud.setComponents(it, status.includeSettings, status.includeRecordings) }
    ToggleRow(stringResource(R.string.l10n_bk_settings), status.includeSettings, !status.running && !status.settingUp) { cloud.setComponents(status.includeVersions, it, status.includeRecordings) }
    ToggleRow(stringResource(R.string.l10n_bk_routing), status.includeRouting, !status.running && !status.settingUp) { cloud.setIncludeRouting(it) }
    if (status.includeRouting) {
        Text(
            stringResource(R.string.l10n_bk_routing_note),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // A connection that a backup cannot hold is named, with the way to fix it, not dropped without a word.
        val context = androidx.compose.ui.platform.LocalContext.current
        val leftOut = remember(status) { runCatching { RoutingBackup.leftOutLine(RoutingBackup.leftOut(Connections.all(context)))?.let { FinalText.show(context, it) } }.getOrNull() }
        if (leftOut != null) Text(leftOut, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    ToggleRow(recordingsLabel(androidx.compose.ui.platform.LocalContext.current, status), status.includeRecordings, !status.running && !status.settingUp) { cloud.setComponents(status.includeVersions, status.includeSettings, it) }
    if (status.includeRecordings) {
        Text(
            stringResource(R.string.l10n_bk_recordings_note),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (status.recordingsLeft > 0) {
            Text(pluralStringResource(R.plurals.l10n_bk_recordings_left, status.recordingsLeft, status.recordingsLeft), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (!status.setUp) {
        PrimaryButton(stringResource(R.string.l10n_bk_turn_on), onTurnOn, Modifier.fillMaxWidth(), enabled = !status.settingUp && deviceCheck?.passed != false)
    } else {
        PrimaryButton(if (status.running) stringResource(R.string.l10n_bk_backing_up) else stringResource(R.string.l10n_bk_back_up_now), { cloud.backUpNow() }, Modifier.fillMaxWidth(), enabled = !status.running && status.paused == null)
        status.paused?.let {
            Text(
                if (it == "start_over") stringResource(R.string.l10n_bk_paused_start_over)
                else stringResource(R.string.l10n_bk_paused_delete),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            )
        }
        if (status.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        val last = status.lastBackupAt
        Text(
            if (last == null) stringResource(R.string.l10n_bk_no_backup)
            else stringResource(R.string.l10n_bk_last_backup, Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm"))) +
                (status.lastNotes?.let { " · " + pluralStringResource(R.plurals.l10n_bk_n_notes, it, it) } ?: ""),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        settingsNoteText(androidx.compose.ui.platform.LocalContext.current, status.settingsNote)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        ScheduleControls(cloud, status)
        status.lastResult?.let { code ->
            val at = status.lastRunAt?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm")) }
            Text(
                if (at == null) stringResource(if (code == "OK") R.string.l10n_bk_last_run_ok else R.string.l10n_bk_last_run)
                else stringResource(if (code == "OK") R.string.l10n_bk_last_run_at_ok else R.string.l10n_bk_last_run_at, at),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        status.lastResult?.takeIf { it != "OK" }?.let {
            // CONTINUE is not a problem: the run used its time and the rest of the recordings follows on Wi-Fi.
            val problem = it != "CONTINUE"
            Text(
                stringResource(RESULT_TEXT[it] ?: R.string.l10n_bk_result_default), style = MaterialTheme.typography.bodyMedium,
                color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (status.setUp) {
        val idle = !status.running && !status.settingUp && !status.adminBusy
        SecondaryButton(stringResource(R.string.l10n_bk_change_password), onChange, Modifier.fillMaxWidth(), enabled = idle)
        SecondaryButton(stringResource(R.string.l10n_bk_start_over_button), onStartOver, Modifier.fillMaxWidth(), enabled = idle)
        SecondaryButton(stringResource(R.string.l10n_bk_delete_button), onDelete, Modifier.fillMaxWidth(), enabled = idle)
    }
    InlineStatus(cloudText(status.message).orEmpty(), kind = StatusKind.Problem)
}

/** "Back up automatically": off, daily or weekly (at about 02:00), with the two conditions. Shown once a password is set. */
@Composable private fun ScheduleControls(cloud: CloudBackup, status: CloudBackupStatus) {
    Text(stringResource(R.string.l10n_bk_schedule_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
    for ((mode, label) in listOf("off" to R.string.l10n_bk_sched_off, "daily" to R.string.l10n_bk_sched_daily, "weekly" to R.string.l10n_bk_sched_weekly)) {
        // Exactly one of three: a radio, so a screen reader says so and unticking is not a thing to try.
        RadioRow(stringResource(label), status.schedule == mode, !status.running) { cloud.setSchedule(mode, status.wifiOnly, status.chargingOnly) }
    }
    if (status.schedule != "off") {
        ToggleRow(stringResource(R.string.l10n_bk_only_wifi), status.wifiOnly, !status.running) { cloud.setSchedule(status.schedule, it, status.chargingOnly) }
        ToggleRow(stringResource(R.string.l10n_bk_only_charging), status.chargingOnly, !status.running) { cloud.setSchedule(status.schedule, status.wifiOnly, it) }
        Text(
            stringResource(R.string.l10n_bk_schedule_note),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val RESULT_TEXT = mapOf(
    "AUTH" to R.string.l10n_bk_result_auth,
    "QUOTA" to R.string.l10n_bk_result_quota,
    "NETWORK" to R.string.l10n_bk_result_network,
    "SERVER" to R.string.l10n_bk_result_server,
    "KEY_CHANGED" to R.string.l10n_bk_result_key_changed,
    "NOT_SET_UP" to R.string.l10n_bk_result_not_set_up,
    "TOO_LARGE" to R.string.l10n_bk_result_too_large,
    "CONTINUE" to R.string.l10n_bk_result_continue,
    "LOCAL" to R.string.l10n_bk_result_local,
    "INTERNAL" to R.string.l10n_bk_result_internal,
)

@Composable private fun RadioRow(label: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, null, enabled = enabled)
        Text(label, Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, null, enabled = enabled)
        Text(label, Modifier.padding(start = Spacing.s12), style = MaterialTheme.typography.bodyMedium)
    }
}

/** The typed password, its confirmation and the acknowledgement. Lives while the dialog is open and is wiped when it closes. */
internal class PasswordFormState {
    var password by mutableStateOf("")
    var confirm by mutableStateOf("")
    var understood by mutableStateOf(false)

    fun problem(rules: PasswordRules, emailName: String): String? = if (password.isEmpty()) null else rules.problem(password, emailName)
    val matches get() = password == confirm

    /** Turn on backup is allowed: a password the rules accept, typed twice the same, and the acknowledgement ticked. */
    fun ready(rules: PasswordRules, emailName: String, settingUp: Boolean): Boolean =
        password.isNotEmpty() && problem(rules, emailName) == null && matches && understood && !settingUp

    fun wipe() { password = ""; confirm = ""; understood = false }
}

/**
 * The dialog that creates the backup password (ADR-008 section 10). The play build's rules decide what is accepted. The typed text lives
 * in [PasswordFormState] only and is wiped when the dialog closes.
 */
@Composable internal fun BackupPasswordDialog(
    cloud: CloudBackup, emailName: String, settingUp: Boolean, message: String?, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit,
) {
    val rules = cloud.passwordRules ?: return
    val form = remember { PasswordFormState() }
    DisposableEffect(Unit) { onDispose { form.wipe() } }
    EditorialDialog(
        stringResource(R.string.l10n_bk_pw_create_title), onDismiss = { form.wipe(); onDismiss() },
        confirmText = if (settingUp) stringResource(R.string.l10n_bk_working) else stringResource(R.string.l10n_bk_turn_on),
        onConfirm = { onConfirm(form.password.toCharArray()) }, confirmEnabled = form.ready(rules, emailName, settingUp),
        dismissEnabled = !settingUp, onDismissClick = { form.wipe(); onDismiss() },
    ) {
        BackupPasswordFields(form, rules, emailName, settingUp, message)
    }
}

/** The fields of the password dialog: password, strength, confirmation, suggestion and copy, and the acknowledgement. */
@Composable internal fun BackupPasswordFields(form: PasswordFormState, rules: PasswordRules, emailName: String, settingUp: Boolean, message: String?) {
    val context = LocalContext.current
    // A copied password is taken back when the dialog closes, and when the app returns to the front after the minute is up: the timer
    // cannot read the clipboard while the app is in the background.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(lifecycle, view) {
        // Android 10 and later let an app read the clipboard only while its window has focus, which can come after ON_RESUME.
        val focus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (hasFocus) SensitiveClip.clearPending(context, onlyExpired = true) }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) SensitiveClip.clearPending(context, onlyExpired = true)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            SensitiveClip.clearPending(context, onlyExpired = false)
        }
    }
    val problem = form.problem(rules, emailName)
    DialogText(stringResource(R.string.l10n_bk_pw_explain))
    val pwCopied = stringResource(R.string.l10n_bk_pw_copied)
    FormField(stringResource(R.string.l10n_bk_pw_password), form.password, { if (!settingUp) form.password = it.take(200) }, secret = true, enabled = !settingUp, isError = problem != null)
    if (form.password.isNotEmpty()) {
        Text(
            stringResource(R.string.l10n_bk_pw_strength, cloudStrength(rules.strength(form.password, emailName))),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        problem?.let { InlineStatus(cloudText(it).orEmpty(), kind = StatusKind.Problem) }
    }
    FormField(stringResource(R.string.l10n_bk_pw_confirm), form.confirm, { if (!settingUp) form.confirm = it.take(200) }, secret = true, enabled = !settingUp, isError = form.confirm.isNotEmpty() && !form.matches)
    if (form.confirm.isNotEmpty() && !form.matches) InlineStatus(stringResource(R.string.l10n_bk_pw_mismatch), kind = StatusKind.Problem)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        TextButton({
            val suggestion = rules.suggest()
            form.password = String(suggestion); form.confirm = form.password
            suggestion.fill('\u0000')
        }, enabled = !settingUp) { Text(stringResource(R.string.l10n_bk_pw_suggest)) }
        TextButton({
            SensitiveClip.copy(context, SensitiveClip.PASSWORD_LABEL, form.password)
            context.notice(pwCopied)
        }, enabled = !settingUp && form.password.isNotEmpty()) { Text(stringResource(R.string.l10n_bk_pw_copy)) }
    }
    ToggleRow(
        stringResource(R.string.l10n_bk_pw_understand),
        form.understood, !settingUp,
    ) { form.understood = it }
    if (settingUp) LinearProgressIndicator(Modifier.fillMaxWidth())
    InlineStatus(cloudText(message).orEmpty(), kind = StatusKind.Problem)
}

/** "Restore from Google account": find the backups, choose one, restore it. Only built when [CloudBackupStatus.available]. */
@Composable private fun RestoreControls(cloud: CloudBackup, status: CloudBackupStatus, restore: CloudRestoreUi, scope: kotlinx.coroutines.CoroutineScope) {
    var notes by remember { mutableStateOf(true) }
    var settings by remember { mutableStateOf(true) }
    var recordings by remember { mutableStateOf(false) }
    var routing by remember { mutableStateOf(false) }
    // The backup whose recordings the user agreed to restore over mobile data.
    var agreedMobile by remember { mutableStateOf<String?>(null) }
    when (restore.stage) {
        RestoreStage.IDLE, RestoreStage.NEEDS_PASSWORD -> {
            SecondaryButton(stringResource(R.string.l10n_bk_restore_google), { cloud.findBackups(scope, null) }, Modifier.fillMaxWidth(), enabled = !status.running && !status.settingUp)
        }
        RestoreStage.WORKING -> {
            Text(stringResource(R.string.l10n_bk_working), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator(Modifier.fillMaxWidth())
            // Cancel ends the listing or restore and wipes the keys it holds. What a restore already added stays; running it again continues.
            TextButton({ cloud.dismissRestore() }) { Text(stringResource(R.string.l10n_bk_cancel)) }
        }
        RestoreStage.LISTED -> {
            Text(stringResource(R.string.l10n_bk_choose_backup), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            if (restore.warning) {
                Text(stringResource(R.string.l10n_bk_missing_warning), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            if (restore.skipped > 0) {
                Text(pluralStringResource(R.plurals.l10n_bk_skipped, restore.skipped, restore.skipped), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            ToggleRow(stringResource(R.string.l10n_bk_notes), notes, true) { notes = it }
            ToggleRow(stringResource(R.string.l10n_bk_settings), settings, true) { settings = it }
            ToggleRow(stringResource(R.string.l10n_bk_recordings), recordings, true) { recordings = it }
            ToggleRow(stringResource(R.string.l10n_bk_routing), routing, true) { routing = it }
            val format = DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm")
            for (choice in restore.choices) {
                val label = "${choice.device} · ${Instant.ofEpochMilli(choice.atMillis).atZone(ZoneId.systemDefault()).format(format)}" +
                    (choice.notes?.let { " · " + pluralStringResource(R.plurals.l10n_bk_n_notes, it, it) } ?: "") + (if (choice.hasSettings) " · " + stringResource(R.string.l10n_bk_part_settings) else "") +
                    (if (choice.recordings > 0) " · " + pluralStringResource(R.plurals.l10n_bk_n_recordings_size, choice.recordings, choice.recordings, backupSize(choice.recordingBytes)) else "") +
                    (if (choice.hasRouting) " · " + stringResource(R.string.l10n_bk_part_routing) else "")
                Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                val wantsRecordings = recordings && choice.recordings > 0
                val askFirst = wantsRecordings && agreedMobile != choice.id && cloud.onMeteredNetwork()
                if (askFirst) {
                    Text(
                        stringResource(R.string.l10n_bk_mobile_warning, backupSize(choice.recordingBytes)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    )
                }
                SecondaryButton(
                    if (askFirst) stringResource(R.string.l10n_bk_restore_mobile) else stringResource(R.string.l10n_bk_restore_this),
                    {
                        if (askFirst) agreedMobile = choice.id
                        else cloud.restoreBackup(scope, choice.id, notes && choice.notes != null, settings && choice.hasSettings, wantsRecordings, allowMobileData = agreedMobile == choice.id, routing = routing && choice.hasRouting)
                    },
                    Modifier.fillMaxWidth(), enabled = (notes && choice.notes != null) || (settings && choice.hasSettings) || (recordings && choice.recordings > 0) || (routing && choice.hasRouting),
                )
            }
            TextButton({ cloud.dismissRestore() }) { Text(stringResource(R.string.l10n_bk_close)) }
        }
        RestoreStage.DONE -> {
            Text(cloudText(restore.result).orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            TextButton({ cloud.dismissRestore() }) { Text(stringResource(R.string.l10n_bk_done)) }
        }
    }
    InlineStatus(cloudText(restore.message).orEmpty(), kind = StatusKind.Problem)
}

/** The typed backup password for a restore. Lives while the dialog is open. */
internal class RestorePasswordState {
    var password by mutableStateOf("")
    fun ready(working: Boolean) = password.isNotEmpty() && !working
    fun wipe() { password = "" }
}

/** Asks for the backup password before the backups can be listed (a phone that does not hold the key yet). */
@Composable internal fun RestorePasswordDialog(message: String?, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    val form = remember { RestorePasswordState() }
    DisposableEffect(Unit) { onDispose { form.wipe() } }
    EditorialDialog(
        stringResource(R.string.l10n_bk_rp_title), onDismiss = { form.wipe(); onDismiss() },
        confirmText = stringResource(R.string.l10n_bk_rp_confirm), onConfirm = { onConfirm(form.password.toCharArray()); form.wipe() }, confirmEnabled = form.ready(false),
        onDismissClick = { form.wipe(); onDismiss() },
    ) { RestorePasswordFields(form, message) }
}

@Composable internal fun RestorePasswordFields(form: RestorePasswordState, message: String?) {
    DialogText(stringResource(R.string.l10n_bk_rp_explain))
    FormField(stringResource(R.string.l10n_bk_rp_field), form.password, { form.password = it.take(200) }, secret = true)
    InlineStatus(cloudText(message).orEmpty(), kind = StatusKind.Problem)
}

/** What shows the user may change the password: the old one typed, or the phone's screen lock confirmed. */
internal class OldProofState {
    var old by mutableStateOf("")
    var screenLockOk by mutableStateOf(false)
    val ready get() = old.isNotEmpty() || screenLockOk
    fun wipe() { old = ""; screenLockOk = false }
}

/**
 * The old password field, and the phone's screen lock as the other way in (Android's own confirm credential screen, so no new permission). The
 * screen lock button only shows when the phone has one set. A forgotten password is recoverable while the user still has this phone.
 */
@Composable internal fun OldProofFields(proof: OldProofState, busy: Boolean) {
    val context = LocalContext.current
    val keyguard = remember { context.getSystemService(android.app.KeyguardManager::class.java) }
    val changeTitle = stringResource(R.string.l10n_bk_change_title); val confirmYou = stringResource(R.string.l10n_bk_confirm_you)
    val intent = remember(changeTitle, confirmYou) { keyguard?.takeIf { it.isDeviceSecure }?.createConfirmDeviceCredentialIntent(changeTitle, confirmYou) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == android.app.Activity.RESULT_OK) { proof.screenLockOk = true; proof.old = "" }
    }
    DialogText(stringResource(R.string.l10n_bk_old_explain))
    if (!proof.screenLockOk) {
        FormField(stringResource(R.string.l10n_bk_old_field), proof.old, { if (!busy) proof.old = it.take(200) }, secret = true, enabled = !busy)
        if (intent != null) TextButton({ launcher.launch(intent) }, enabled = !busy) { Text(stringResource(R.string.l10n_bk_use_lock)) }
    } else {
        Text(stringResource(R.string.l10n_bk_lock_ok), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable internal fun ChangePasswordDialog(
    cloud: CloudBackup, emailName: String, busy: Boolean, message: String?, onDismiss: () -> Unit, onConfirm: (old: CharArray?, new: CharArray) -> Unit,
) {
    val rules = cloud.passwordRules ?: return
    val form = remember { PasswordFormState() }
    val proof = remember { OldProofState() }
    DisposableEffect(Unit) { onDispose { form.wipe(); proof.wipe() } }
    EditorialDialog(
        stringResource(R.string.l10n_bk_change_title), onDismiss = { if (!busy) { form.wipe(); proof.wipe(); onDismiss() } },
        confirmText = if (busy) stringResource(R.string.l10n_bk_working) else stringResource(R.string.l10n_bk_change_confirm),
        onConfirm = { onConfirm(if (proof.screenLockOk) null else proof.old.toCharArray(), form.password.toCharArray()) },
        confirmEnabled = proof.ready && form.ready(rules, emailName, busy), dismissEnabled = !busy, onDismissClick = { form.wipe(); proof.wipe(); onDismiss() },
    ) {
        OldProofFields(proof, busy)
        BackupPasswordFields(form, rules, emailName, busy, message)
    }
}

@Composable internal fun StartOverDialog(
    cloud: CloudBackup, emailName: String, busy: Boolean, message: String?, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit,
) {
    val rules = cloud.passwordRules ?: return
    val form = remember { PasswordFormState() }
    DisposableEffect(Unit) { onDispose { form.wipe() } }
    EditorialDialog(
        stringResource(R.string.l10n_bk_start_over_title), onDismiss = { if (!busy) { form.wipe(); onDismiss() } },
        confirmText = if (busy) stringResource(R.string.l10n_bk_working) else stringResource(R.string.l10n_bk_start_over_confirm),
        onConfirm = { onConfirm(form.password.toCharArray()) }, confirmEnabled = form.ready(rules, emailName, busy),
        dismissEnabled = !busy, onDismissClick = { form.wipe(); onDismiss() },
    ) {
        DialogText(stringResource(R.string.l10n_bk_start_over_body))
        BackupPasswordFields(form, rules, emailName, busy, message)
    }
}

@androidx.compose.runtime.Composable private fun cloudStrength(label: String): String = FinalText.strength(androidx.compose.ui.platform.LocalContext.current, label)
