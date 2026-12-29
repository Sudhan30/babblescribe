@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AppProgress
import dev.sudharsana.babbleflow.ui.components.CheckboxRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.res.stringResource
import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import dev.sudharsana.babbleflow.ui.components.ListRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Writer
import java.time.Instant
import java.time.LocalDate

/**
 * "3 recordings have no note" with a line that they may be audio left by earlier deletes or takes saved with history off, and Delete them
 * (after a confirmation with the count) and Keep. Shows only while some such recording, made before this version first started, is one the user has not kept. [onResult] reports an outcome line and whether it is a problem. Hidden while [busy].
 */
@Composable internal fun LeftoverAudioRow(
    c: Context, noteCount: Int, studio: () -> StudioState?, busy: Boolean, saveHistory: Boolean,
    load: suspend () -> List<String> = { NoteDeletion.leftovers(c, studio()) },
    onResult: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    // The ids, and which of them are takes that were to be deleted. Notes hides those and Keep does not apply to them.
    val found by produceState(emptyList<String>() to emptySet<String>(), noteCount, refresh, busy, saveHistory) {
        // A load replaced by a newer one must not write its empty fallback over the newer list.
        val ids = runCatching { load() }.getOrElse { if (it is CancellationException) throw it else emptyList() }
        val marked = withContext(Dispatchers.IO) {
            val store = VoiceRecordingStore.get(c)
            ids.filter { runCatching { store.get(it).status == VoiceRecording.DISCARDED }.getOrDefault(false) }.toSet()
        }
        value = ids to marked
    }
    val (ids, marked) = found
    val others = ids.filterNot { it in marked }
    // Kept audio stays out of the row, and so out of its Delete, while the takes that were to be deleted stay in it.
    val older = if (NoteDeletion.showLeftovers(others, NoteDeletion.kept(c))) others else emptyList()
    val leftovers = ids.filter { it in marked || it in older }
    if (busy || leftovers.isEmpty()) return
    val explain = when {
        leftovers.none { it in marked } -> R.string.leftover_explain
        older.isEmpty() -> R.string.leftover_discarded_explain
        else -> R.string.leftover_mixed_explain
    }
    ListRow(
        pluralStringResource(R.plurals.leftover_recordings, leftovers.size, leftovers.size),
        Modifier.testTag("leftover-row"), supporting = stringResource(explain), supportingMaxLines = Int.MAX_VALUE, trailingBelow = true,
        trailing = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
                TextButton({ confirming = true }, Modifier.testTag("leftover-delete"), enabled = !working) { Text(stringResource(R.string.leftover_delete)) }
                if (older.isNotEmpty()) TextButton(
                    { scope.launch { withContext(Dispatchers.IO) { NoteDeletion.keep(c, leftovers) }; refresh++ } },
                    Modifier.testTag("leftover-keep"), enabled = !working,
                ) { Text(stringResource(R.string.leftover_keep)) }
            }
        },
    )
    if (confirming) {
        EditorialDialog(
            pluralStringResource(R.plurals.leftover_confirm_title, leftovers.size, leftovers.size), onDismiss = { confirming = false },
            confirmText = stringResource(R.string.leftover_delete), modifier = Modifier.testTag("leftover-confirm"),
            onConfirm = {
                confirming = false; working = true
                scope.launch {
                    runCatching { NoteDeletion.deleteLeftovers(c, leftovers, studio()) }
                        .onSuccess { result ->
                            if (result.failed) onResult(c.getString(R.string.leftover_delete_failed), true)
                            else if (result.copyMayRemain) onResult(c.getString(R.string.leftover_server_copy_stays), true)
                            else if (result.refusal != null) onResult(c.getString(R.string.delete_note_busy), true)
                            else onResult(c.resources.getQuantityString(R.plurals.leftover_deleted_count, result.deleted, result.deleted), false)
                        }
                        .onFailure { onResult(c.getString(R.string.leftover_delete_failed), true) }
                    refresh++; working = false
                }
            }, protectTaps = true
        ) { DialogText(stringResource(R.string.leftover_confirm_body)) }
    }
}

object HistoryExport {
    fun write(entries: List<TranscriptEntry>, out: Writer) {
        out.write("{\"version\":1,\"exported_at\":\"${Instant.now()}\",\"transcripts\":[")
        entries.forEachIndexed { index, entry ->
            if (index > 0) out.write(",")
            out.write(entry.json().toString())
        }
        out.write("]}")
    }
}

/**
 * The history rows of Settings: save toggle, weekly goal, export and delete. Emits rows (and their dialogs), so call
 * it inside a Section.
 */
@Composable internal fun HistorySettingsScreen(
    c: Context, prefs: SharedPreferences, repo: TranscriptRepository, entries: List<TranscriptEntry>,
    /** A backup handed in (a test, or a caller that already decided) is offered as is; null means "ask the live one", which is offered only while it is available and set up. */
    googleBackup: CloudBackup? = null,
    studio: () -> StudioState? = { RecordingRuntime.peek()?.state?.value },
) {
    val live = remember { if (googleBackup == null) cloudBackup(c) else null }
    // Read from the state flow, so a backup that is set up while this screen is open shows its checkbox without reopening it.
    val liveStatus by (live?.backup ?: NO_BACKUP_STATUS).collectAsState()
    val offered: CloudBackup? = googleBackup ?: live?.takeIf { liveStatus.available && liveStatus.setUp }
    val scope = rememberCoroutineScope()
    var saveHistory by remember { mutableStateOf(prefs.getBoolean("save_history", true)) }
    var clearing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var alsoGoogle by remember { mutableStateOf(false) }
    // Counted from the ids, so a note that cannot be read is counted too: Delete all removes it with the rest.
    val changes by repo.changes.collectAsState()
    val noteCount by produceState(entries.size, changes, entries) { value = withContext(Dispatchers.IO) { repo.ids().size } }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            runCatching {
                withContext(Dispatchers.IO) {
                    val snapshot = repo.entries()
                    val stream = c.contentResolver.openOutputStream(uri) ?: error("Could not open export")
                    stream.bufferedWriter().use { HistoryExport.write(snapshot, it) }
                }
            }.onSuccess {
                failed = false
                message = c.getString(R.string.settings_more_history_exported)
            }.onFailure {
                failed = true
                message = c.getString(R.string.settings_more_history_export_failed)
            }
            busy = false
        }
    }

    SwitchRow(
        stringResource(R.string.settings_more_history_save_title), stringResource(R.string.settings_more_history_save_summary), saveHistory,
        { saveHistory = it; prefs.edit().putBoolean("save_history", it).apply() },
    )
    NavRow(stringResource(R.string.settings_more_history_export_title), stringResource(R.string.settings_more_history_export_summary), { if (!busy) export.launch("BabbleScribe-transcripts-${LocalDate.now()}.json") })
    NavRow(stringResource(R.string.notes_delete_all), stringResource(R.string.notes_delete_all_summary, noteCount), { if (!busy) clearing = true })
    LeftoverAudioRow(c, entries.size, studio, busy, saveHistory) { text, problem -> message = text; failed = problem }
    if (busy) AppProgress(Modifier.fillMaxWidth())
    if (message.isNotBlank()) InlineStatus(message, Modifier.padding(top = Spacing.s12), if (failed) StatusKind.Problem else StatusKind.Success)
    LearnMoreSettings(stringResource(R.string.settings_more_history_learn))

    if (clearing) {
        EditorialDialog(
            stringResource(R.string.settings_more_history_delete_title), onDismiss = { if (!busy) clearing = false },
            confirmText = stringResource(R.string.notes_delete_all),
            onConfirm = {
                scope.launch {
                    busy = true
                    runCatching { NoteDeletion.deleteAll(c, studio, repo) }
                        .onSuccess { refusal ->
                            // The dialog closes first, so the message is not hidden behind it.
                            if (refusal != null) { failed = true; message = c.getString(if (refusal == DeleteRefusal.SharedFile) R.string.delete_all_shared_busy else R.string.delete_note_busy); clearing = false; busy = false; return@onSuccess }
                            failed = false; message = c.getString(R.string.notes_cleared); clearing = false
                            // The user asked for the Google backups to go too: the outcome is shown, never skipped silently.
                            if (alsoGoogle && offered != null) {
                                val problem = offered.deleteBackupsAndWait()
                                failed = problem != null
                                message = c.getString(R.string.notes_cleared_with_status, problem ?: c.getString(R.string.notes_google_backups_deleted))
                            }
                            alsoGoogle = false
                        }
                        .onFailure { failed = true; message = c.getString(R.string.notes_clear_failed) }
                    busy = false
                }
            },
            confirmEnabled = !busy, dismissEnabled = !busy, onDismissClick = { clearing = false }, protectTaps = true
        ) {
            DialogText(stringResource(R.string.settings_more_history_delete_body))
            DialogText(stringResource(R.string.delete_all_includes_audio))
            // The page indicator sits behind the dialog, so the dialog says it itself while the delete runs.
            if (busy) {
                AppProgress(Modifier.fillMaxWidth().testTag("delete-all-progress"))
                DialogText(stringResource(R.string.notes_deleting))
            }
            if (offered != null) {
                DialogText(stringResource(R.string.settings_more_history_google_body))
                CheckboxRow(
                    stringResource(R.string.settings_more_history_google_check), alsoGoogle, { alsoGoogle = it },
                    textStyle = androidx.compose.material3.LocalTextStyle.current,
                )
            }
        }
    }
}

private val NO_BACKUP_STATUS: kotlinx.coroutines.flow.StateFlow<CloudBackupStatus> = kotlinx.coroutines.flow.MutableStateFlow(CloudBackupStatus())
