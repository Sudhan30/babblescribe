package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn

/** Settings, Speech: how the words are recognised. Today's rows regrouped; each opens the screen that owns the choice. */
@Composable internal fun SpeechSettingsScreen(c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit) {
    var dialog by remember { mutableStateOf("") }
    val summary = remember(revision) { settingsSummary(c, prefs) }
    // The row names the card the function marks, or the mixed title: the same answer the board and Home read.
    val chosen = remember(revision) { speechChoiceTitle(c, SpeechFlows.choice(c, LanguagePair.current(c)?.last)) }
    val speakers = remember(revision) { speakerFlowSummary(c, SpeakerFlows.load(c), Connections.all(c), SpeakerPack.isInstalled(c)) }
    SettingsColumn {
        // The page title already says Speech, so the group carries no heading of its own.
        Section(label = "", style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_speech_change_title), chosen, { navigate(Routes.WELCOME) })
            NavRow(c.getString(R.string.settings_speech_models_title), summary.speechModels, { navigate(Routes.MODELS) })
            NavRow(c.getString(R.string.settings_speech_languages_title), summary.languages, { dialog = "languages" })
            NavRow(c.getString(R.string.settings_speech_flow_title), summary.speechFlow, { navigate(Routes.FLOW) })
            NavRow(c.getString(R.string.settings_speech_speakers_title), speakers, { navigate(Routes.SPEAKER_FLOW) }, divider = false)
        }
    }
    if (dialog.isNotEmpty()) PreferencesDialog(c, prefs, dialog, openModels = { navigate(Routes.models(it)) }) { dialog = "" }
}
