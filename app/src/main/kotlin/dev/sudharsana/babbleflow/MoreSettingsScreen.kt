package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.SwitchRow

/** Settings, More: your data, backup, the GPU server, connections, permissions, appearance, advanced and About. */
@Composable internal fun MoreSettingsScreen(
    c: Context, prefs: SharedPreferences, revision: Int, history: TranscriptRepository, entries: List<TranscriptEntry>, navigate: (String) -> Unit,
) {
    var dialog by remember { mutableStateOf("") }
    // Saveable so the dialog (and the picker result it is waiting for) survives the activity being recreated.
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    val summary = remember(revision) { settingsSummary(c, prefs) }
    val version = remember { runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull().orEmpty() }

    SettingsColumn {
        // No badge here: its sibling sections draw none, and a lone badge reads as inconsistent.
        Section(c.getString(R.string.settings_more_data_title), style = GroupStyle.Quiet) {
            HistorySettingsScreen(c, prefs, history, entries)
            NavRow(c.getString(R.string.settings_more_usage_title), c.getString(R.string.settings_more_usage_summary), { navigate(Routes.USAGE) })
            NavRow(c.getString(R.string.settings_more_backup_title), summary.backup, { navigate(Routes.BACKUP) })
            NavRow(c.getString(R.string.settings_more_server_title), summary.server, { navigate(Routes.SERVER) }, divider = !Distribution.personalVoice)
            if (Distribution.personalVoice) {
                NavRow(
                    c.getString(R.string.routes_title_personal_voice), c.getString(R.string.personal_voice_summary),
                    { navigate(Routes.PERSONAL_VOICE) }, Modifier.testTag("settings-personal-voice"), divider = false,
                )
            }
        }

        Section(c.getString(R.string.settings_more_setup_title), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_more_connections_title), summary.providers, { navigate(Routes.PROVIDERS) })
            NavRow(c.getString(R.string.settings_more_permissions_title), summary.setup, { navigate(Routes.SETUP) }, divider = false)
        }

        Section(c.getString(R.string.settings_more_appearance_title), style = GroupStyle.Quiet) {
            AppearanceChooser(c, prefs)
        }

        Section(c.getString(R.string.settings_more_advanced_title), style = GroupStyle.Quiet) {
            SwitchRow(c.getString(R.string.settings_more_speed_title), c.getString(R.string.settings_more_speed_summary),
                SpeedFlags.enabled(prefs), { prefs.edit().putBoolean(SpeedFlags.PREF, it).apply() }, Modifier.testTag("settings-speed-on-phone"), divider = false)
        }

        Section(c.getString(R.string.settings_more_about_title), style = GroupStyle.Quiet) {
            ListRow(c.getString(R.string.app_name), supporting = if (version.isBlank()) null else c.getString(R.string.settings_more_version, version))
            NavRow(c.getString(R.string.settings_more_privacy_title), c.getString(R.string.settings_more_privacy_summary), { dialog = "privacy" })
            NavRow(c.getString(R.string.settings_more_policy_title), c.getString(R.string.settings_more_policy_summary), { if (!PolicyLinks.openPrivacy(c)) c.notice(c.getString(R.string.settings_more_no_browser)) })
            NavRow(c.getString(R.string.settings_more_diagnostics_title), c.getString(R.string.settings_more_diagnostics_summary), { diagnostics = true })
            NavRow(c.getString(R.string.settings_more_licences_title), c.getString(R.string.settings_more_licences_summary), { dialog = "licences" })
            NavRow(c.getString(R.string.settings_more_model_licences_title), c.getString(R.string.settings_more_model_licences_summary), { navigate(Routes.MODEL_LICENCES) }, Modifier.testTag("settings-model-licences"), divider = false)
        }
    }
    if (diagnostics) DiagnosticsDialog(c, entries, { c.notice(it) }, { diagnostics = false })
    if (dialog.isNotEmpty()) PreferencesDialog(c, prefs, dialog, openLicences = { dialog = ""; navigate(Routes.LICENCES) }) { dialog = "" }
}
