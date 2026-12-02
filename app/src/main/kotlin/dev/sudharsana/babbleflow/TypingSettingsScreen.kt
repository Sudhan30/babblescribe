package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.NavRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.SwitchRow

/** Settings, Typing: where words go outside the app (voice keyboard, floating mic, snippets, dictionary, voice commands). */
@Composable internal fun TypingSettingsScreen(c: Context, prefs: SharedPreferences, revision: Int, navigate: (String) -> Unit) {
    var dialog by remember { mutableStateOf("") }
    // The accessibility service can be switched in Android settings, so the status is read again whenever the screen comes back.
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumes++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var disclosure by remember { mutableStateOf(false) }
    val summary = remember(revision, resumes) { settingsSummary(c, prefs) }
    val serviceOn = remember(revision, resumes) { FloatingMicSetup.enabled(c) }
    SettingsColumn {
        // Neutral quiet groups: the board row already carries the page's one badge, so the sections add none.
        Section(c.getString(R.string.settings_typing_keyboard_title), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.settings_typing_keyboard_title), summary.voiceKeyboard, {
                if (ImeSetup.status(c) == ImeStatus.OFF) ImeSetup.openSettings(c) else ImeSetup.showPicker(c)
            })
            SwitchRow(c.getString(R.string.settings_typing_return_title), c.getString(R.string.settings_typing_return_summary),
                prefs.getBoolean("voice_keyboard_auto_return", true), { prefs.edit().putBoolean("voice_keyboard_auto_return", it).apply() })
            KeyboardPositionRow(prefs)
            LearnMoreSettings(c.getString(R.string.settings_typing_keyboard_learn))
        }

        Section(c.getString(R.string.settings_typing_floating_title), style = GroupStyle.Quiet) {
            if (serviceOn) {
                SwitchRow(c.getString(R.string.settings_typing_floating_title), summary.floatingMic, prefs.getBoolean("service_master_enabled", true), {
                    prefs.edit().putBoolean("service_master_enabled", it).apply()
                    DictationOverlayService.instance?.refreshMasterEnabled()
                    resumes++
                })
            } else {
                // The service is off in Android, so there is nothing to pause. Turning it on goes through the disclosure first (never straight to Android settings).
                NavRow(c.getString(R.string.settings_typing_floating_title), summary.floatingMic, { disclosure = true })
            }
            NavRow(c.getString(R.string.settings_typing_size_title), summary.bubble, { dialog = "bubble" }, divider = false)
            LearnMoreSettings(c.getString(R.string.settings_typing_floating_learn))
        }

        Section(c.getString(R.string.settings_typing_words_title), style = GroupStyle.Quiet) {
            NavRow(c.getString(R.string.snippets_title), c.getString(if (summary.snippetsOn) R.string.snippets_summary_on else R.string.snippets_summary_off), { navigate(Routes.SNIPPETS) })
            NavRow(c.getString(R.string.settings_typing_dictionary_title), summary.dictionary, { dialog = "dictionary" })
            NavRow(c.getString(R.string.settings_typing_commands_title), summary.commands, { dialog = "commands" }, divider = false)
        }
    }
    if (disclosure) AccessibilityDisclosureDialog(c, direct = true) { disclosure = false }
    if (dialog.isNotEmpty()) PreferencesDialog(c, prefs, dialog) { dialog = "" }
}
