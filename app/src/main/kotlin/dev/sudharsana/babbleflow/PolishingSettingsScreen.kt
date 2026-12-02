package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.components.SwitchRow
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * Settings, Polishing: what runs on every take. The "Polish my dictation" switch lives only here
 * (one copy, see PolishSwitchOnePlaceTest; owner decision 2026-11-23); this screen holds the switch, the style and the flow, each showing its current choice.
 * The Polishing flow screen keeps the steps.
 */
@Composable internal fun PolishingSettingsScreen(c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit) {
    var version by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    val polish = remember(revision, version) { PolishFlows.load(c) }
    val polishText = remember(revision, version) { polishFlowSummary(c, polish, Connections.all(c)) }
    val style = remember(revision, version) { PolishStyles.read(c) }
    val styleText = remember(revision, version) { PolishStyleCopy.summary(c, PolishStyles.storedId(c), style) }
    val fillersOnly = style.id == PolishStyles.FILLERS
    SettingsColumn {
        // The page title already says Polishing, so the group carries no heading of its own.
        Section(label = "", style = GroupStyle.Quiet) {
            SwitchRow(
                c.getString(R.string.settings_polishing_switch_title), stringResource(if (polish.enabled) R.string.polishing_switch_summary else R.string.polishing_switch_summary_off), polish.enabled,
                { on -> message = setPolishing(c, on); version++ },
            )
            if (message.isNotBlank()) InlineStatus(message, Modifier.padding(bottom = Spacing.s12), StatusKind.Problem)
            NavRow(c.getString(R.string.settings_polishing_style_title), styleText, { navigate(Routes.POLISH_STYLE) })
            NavRow(
                c.getString(R.string.settings_polishing_flow_title),
                // One line here; the full explanation for Remove fillers only sits on this page, under the rows.
                if (fillersOnly) c.getString(R.string.settings_polishing_flow_fillers) else polishText,
                { navigate(Routes.POLISH_FLOW) }, divider = false,
            )
            if (polish.steps.any { it.enabled && it.held }) {
                Text(
                    stringResource(R.string.settings_polishing_held),
                    Modifier.padding(top = Spacing.s12), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                )
            }
            if (fillersOnly) {
                Text(
                    PolishStyleCopy.fillersOnPhone(c), Modifier.padding(top = Spacing.s12),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LearnMoreSettings(c.getString(R.string.settings_polishing_learn_more))
        }
    }
}
