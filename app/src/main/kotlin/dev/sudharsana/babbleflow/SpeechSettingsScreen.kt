package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Settings, Speech: one question, three route cards, state rows and languages. */
@Composable internal fun SpeechSettingsScreen(
    c: Context,
    prefs: SharedPreferences,
    revision: Int,
    entries: List<TranscriptEntry> = emptyList(),
    navigate: (String) -> Unit,
) {
    var version by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf("") }
    var guidedPath by rememberSaveable { mutableStateOf("") }
    var switchOffNames by remember { mutableStateOf<List<String>?>(null) }
    var errorMessage by remember { mutableStateOf("") }
    var backupError by remember { mutableStateOf("") }

    val summary = remember(revision, version) { settingsSummary(c, prefs) }
    val out = remember(revision, version) { SpeechFlows.choice(c, LanguagePair.current(c)?.last) }
    val flow = remember(revision, version) { SpeechFlows.load(c) }
    val connections = remember(revision, version) { Connections.all(c) }
    val phoneReady = remember(revision, version) { SpeechFlows.phoneModelAvailable(c) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    val downloadStates by ModelDownloader.states.collectAsStateWithLifecycle()
    val sizeMb = remember(revision) { FirstRun.suggestedModel(prefs = prefs).sizeMb }

    fun openModels() = navigate(Routes.MODELS)
    fun openFlow() = navigate(Routes.FLOW)
    fun openServer() = navigate(Routes.SERVER)

    fun applyPhoneChoice() {
        runCatching { SpeechFlows.useFirst(c, PHONE_TARGET) }
            .onFailure { errorMessage = c.getString(R.string.l10n_fin_c_bk_save_change) }
            .onSuccess {
                // Setup's saved choice follows the route, so the phone model is suggested and the chooser names the card.
                FirstRun.choose(prefs, FirstRunChoice.PHONE)
                errorMessage = ""
                backupError = ""
                version++
                val after = SpeechFlows.choice(c, LanguagePair.current(c)?.last)
                if (!after.phoneRuns) openModels()
            }
    }

    fun choosePhone() {
        errorMessage = ""
        val names = SpeechFlows.switchedOffBy(c, PHONE_TARGET)
        if (names.isEmpty()) applyPhoneChoice() else switchOffNames = names
    }

    fun addBackup() {
        runCatching { SpeechFlows.usePhone(c) }
            .onFailure { backupError = c.getString(R.string.flowscr_err_add) }
            .onSuccess { backupError = ""; version++ }
    }

    switchOffNames?.let { names ->
        EditorialDialog(
            stringResource(R.string.first_run_phone_only_title),
            onDismiss = { switchOffNames = null },
            confirmText = stringResource(R.string.first_run_phone_only_confirm),
            onConfirm = { switchOffNames = null; applyPhoneChoice() }, protectTaps = true
        ) {
            DialogText(stringResource(R.string.speech_use_switches_off, names.joinToString(", ")))
        }
    }

    fun serviceStepStatus(step: FlowStep): String {
        val conn = connections.firstOrNull { it.id == step.target }
        val profile = conn?.takeIf { it.supports(Task.SPEECH) }?.let { speechProfile(it, step) }
        val key = conn?.let { SecureKeyStorage.profileApiKey(c, it.id) }.orEmpty()
        return stepStatus(
            c, step, profile, key, flow.cloudAllowed, phoneReady,
            lastFailureFor(out.firstName, entries, profile?.model), phoneOnly, out.phoneSupported,
        ).first
    }

    @Composable fun BackupBlock(name: String) {
        if (out.phoneBackup) {
            Text(
                stringResource(R.string.speech_backup_line, name),
                Modifier.padding(top = Spacing.s4, bottom = Spacing.s8),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (out.backupAction == BackupAction.ADD) {
            TextButton({ addBackup() }) {
                Text(stringResource(R.string.speech_backup_add))
            }
            if (backupError.isNotBlank()) InlineStatus(backupError, Modifier.padding(bottom = Spacing.s8), kind = StatusKind.Problem)
        }
    }

    SettingsColumn {
        Text(
            stringResource(R.string.first_run_title),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (out.status == SpeechStatus.NOTHING_RUNS) {
            InlineStatus(stringResource(R.string.speech_nothing_runs), kind = StatusKind.Problem)
        }
        if (errorMessage.isNotBlank()) {
            InlineStatus(errorMessage, kind = StatusKind.Problem)
        }

        SpeechChoiceCards(
            selectedCard = out.card,
            phoneSupported = out.phoneSupported,
            sizeMb = sizeMb,
            cloudEnabled = !out.lockedByPhoneOnly && !out.cloudOff,
            cloudLine = when {
                out.lockedByPhoneOnly -> stringResource(R.string.po_stays)
                out.cloudOff -> stringResource(R.string.speech_cloud_off_line)
                else -> stringResource(R.string.first_run_cloud_line)
            },
            serverEnabled = !out.lockedByPhoneOnly,
            serverLine = if (out.lockedByPhoneOnly) stringResource(R.string.po_stays) else stringResource(R.string.first_run_server_line),
            onPhone = { choosePhone() },
            onCloud = { guidedPath = "cloud" },
            onServer = { guidedPath = "server" },
            phoneContent = if (out.card == SpeechCard.PHONE && out.phoneSupported) {
                {
                    Column {
                        HorizontalDivider()
                        val phoneArchive = out.first?.model?.takeIf { it.isNotBlank() } ?: prefs.getString("model_name", "").orEmpty()
                        val dl = downloadStates[phoneArchive] as? DownloadState.Downloading
                        val statusLine = when {
                            out.status == SpeechStatus.READY -> c.getString(
                                if (out.lockedByPhoneOnly) R.string.settings_speech_on_phone_only else R.string.settings_speech_on_phone,
                                out.firstName.substringBefore(" ("),
                            )
                            dl != null -> c.getString(R.string.phone_model_downloading, (dl.progress * 100).toInt().coerceIn(0, 99))
                            out.firstName.isBlank() -> c.getString(R.string.settings_speech_model_none)
                            else -> "${out.firstName.substringBefore(" (")} · ${c.getString(R.string.phone_status_needs_model)}"
                        }
                        NavRow(
                            c.getString(R.string.settings_speech_models_title),
                            if (out.status == SpeechStatus.READY) statusLine else null,
                            { openModels() },
                            divider = false,
                        )
                        if (out.status != SpeechStatus.READY) {
                            InlineStatus(
                                statusLine,
                                Modifier.padding(bottom = Spacing.s8),
                                kind = if (dl != null) StatusKind.Neutral else StatusKind.Problem,
                            )
                        }
                    }
                }
            } else null,
            cloudContent = if (out.card == SpeechCard.CLOUD) {
                {
                    Column {
                        HorizontalDivider()
                        val statusText = out.first?.let { serviceStepStatus(it) }.orEmpty()
                        ListRow(
                            out.firstName,
                            supporting = statusText,
                            trailing = {
                                TextButton({ guidedPath = "cloud" }) {
                                    Text(stringResource(R.string.tt_change))
                                }
                            },
                            divider = false,
                        )
                        if (out.privateSkip) {
                            Text(
                                stringResource(R.string.speech_use_private_skip),
                                Modifier.padding(bottom = Spacing.s4),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        BackupBlock(out.firstName)
                    }
                }
            } else null,
            serverContent = if (out.card == SpeechCard.SERVER) {
                {
                    Column {
                        HorizontalDivider()
                        val serverModel = out.first?.model?.takeIf { it.isNotBlank() } ?: PAIRED_DEFAULT_MODEL
                        val title = c.getString(R.string.settings_more_server_paired, friendlyModelName(serverModel))
                        val statusText = out.first?.let { serviceStepStatus(it) }.orEmpty()
                        NavRow(title, statusText, { openServer() }, divider = false)
                        BackupBlock(out.firstName.ifBlank { c.getString(R.string.settings_speech_choice_server) })
                    }
                }
            } else null,
        )

        if (out.card == null && out.first != null) {
            Section(label = "", style = GroupStyle.Quiet) {
                NavRow(
                    speechMixedTitle(c, out),
                    flowSummary(c, flow, connections, phoneReady),
                    { openFlow() },
                    divider = false,
                )
                if (out.status != SpeechStatus.READY) {
                    speechProblemLine(c, out)?.let {
                        InlineStatus(it, Modifier.padding(bottom = Spacing.s8), kind = StatusKind.Problem)
                    }
                }
            }
        }

        if (out.heldStep) {
            Section(label = "", style = GroupStyle.Quiet) {
                NavRow(
                    c.getString(R.string.settings_speech_choice_needs_ok),
                    c.getString(R.string.speech_held_line, out.heldNames.joinToString(", ")),
                    { openFlow() },
                    divider = false,
                )
            }
        }

        Section(label = "", style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_speech_languages_title), summary.languages, { dialog = "languages" }, divider = false)
        }
    }

    if (dialog.isNotEmpty()) PreferencesDialog(c, prefs, dialog, openModels = { navigate(Routes.models(it)) }) { dialog = "" }
    if (guidedPath == "cloud") {
        GuidedCloudPath(
            c = c,
            prefs = prefs,
            selectedCloudId = if (out.card == SpeechCard.CLOUD) out.first?.target else null,
            inFirstRun = false,
            onConfirmed = { guidedPath = ""; version++ },
            onClose = { guidedPath = "" },
        )
    }
    if (guidedPath == "server") {
        GuidedServerPath(
            c = c,
            prefs = prefs,
            onByHand = { guidedPath = ""; openServer() },
            onConfirmed = { guidedPath = ""; version++ },
            onClose = { guidedPath = "" },
        )
    }
}
