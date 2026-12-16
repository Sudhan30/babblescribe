package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Settings, Advanced: expert routing, models, speaker labels, writing, connections and usage. */
@Composable internal fun AdvancedSettingsScreen(
    c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit,
) {
    var version by remember { mutableIntStateOf(0) }
    var switchMessage by remember { mutableStateOf("") }
    var speedOn by remember(revision) { mutableStateOf(SpeedFlags.enabled(prefs)) }
    val summary = remember(revision, version) { settingsSummary(c, prefs) }
    val flow = remember(revision, version) { SpeechFlows.load(c) }
    val speakers = remember(revision) { speakerFlowSummary(c, SpeakerFlows.load(c), Connections.all(c), SpeakerPack.isInstalled(c)) }
    val polishFlow = remember(revision) {
        val polish = PolishFlows.load(c)
        if (PolishStyles.read(c).id == PolishStyles.FILLERS) c.getString(R.string.settings_polishing_flow_fillers)
        else polishFlowSummary(c, polish, Connections.all(c))
    }
    val phoneOnly by PhoneOnly.state.collectAsState()

    SettingsColumn {
        Section(c.getString(R.string.routes_title_speech), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_speech_flow_title), summary.speechFlow, { navigate(Routes.FLOW) })
            NavRow(c.getString(R.string.settings_speech_models_title), summary.speechModels, { navigate(Routes.MODELS) })
            NavRow(c.getString(R.string.settings_speech_speakers_title), speakers, { navigate(Routes.SPEAKER_FLOW) })
            SwitchRow(
                c.getString(R.string.settings_more_speed_title), c.getString(R.string.settings_more_speed_summary),
                speedOn, { speedOn = it; prefs.edit().putBoolean(SpeedFlags.PREF, it).apply() },
                Modifier.testTag("settings-speed-on-phone"),
            )
            SwitchRow(
                c.getString(R.string.flowscr_phone_only_title), c.getString(R.string.flowscr_phone_only_body),
                !flow.cloudAllowed, { phoneOnlyOn ->
                    switchMessage = if (SpeechFlows.setCloudAllowed(c, !phoneOnlyOn)) String() else c.getString(R.string.l10n_fin_c_bk_save_change)
                    version++
                }, divider = false,
            )
            InlineStatus(switchMessage, kind = StatusKind.Problem)
            Text(
                if (phoneOnly) c.getString(R.string.flowscr_phone_only_override, c.getString(R.string.tdy_relationship))
                else c.getString(R.string.tdy_relationship),
                Modifier.padding(top = Spacing.s8).testTag("flow-phone-only-note"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                c.getString(R.string.flowscr_https_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Section(c.getString(R.string.routes_title_polishing), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_polishing_flow_title), polishFlow, { navigate(Routes.POLISH_FLOW) }, divider = false)
        }

        Section(c.getString(R.string.routes_title_writing), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.routes_title_writing), summary.writing, { navigate(Routes.WRITING) }, divider = false)
        }

        Section(c.getString(R.string.settings_more_setup_title), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_more_connections_title), summary.providers, { navigate(Routes.PROVIDERS) })
            NavRow(c.getString(R.string.settings_more_server_title), summary.server, { navigate(Routes.SERVER) })
            NavRow(
                c.getString(R.string.settings_more_usage_title), c.getString(R.string.settings_more_usage_summary),
                { navigate(Routes.USAGE) }, divider = !Distribution.personalVoice,
            )
            if (Distribution.personalVoice) {
                NavRow(
                    c.getString(R.string.routes_title_personal_voice), c.getString(R.string.personal_voice_summary),
                    { navigate(Routes.PERSONAL_VOICE) }, Modifier.testTag("settings-personal-voice"), divider = false,
                )
            }
        }
    }
}
