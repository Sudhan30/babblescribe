package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.sudharsana.babbleflow.ui.components.LearnMoreSettings
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SetupStep
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Where each setup step stands. [notificationsNeeded] is false below Android 13, where no permission exists. */
internal data class SetupProgress(
    val microphone: Boolean,
    val notifications: Boolean,
    val notificationsNeeded: Boolean,
    val accessibility: Boolean,
    val model: Boolean,
    val modelName: String,
    /** The voice keyboard is switched on in Android settings. */
    val voiceKeyboard: Boolean = false,
    /** Speech runs on this phone. False when the flow is Cloud or Server, which is set up on the Speech screen, not on Models. */
    val localSpeech: Boolean = true,
) {
    /** The required steps only: the optional "Dictate in other apps" step is neither counted as done nor in the total. */
    val total: Int get() = if (notificationsNeeded) 3 else 2
    val done: Int get() = listOf(microphone, notificationsNeeded && notifications, model).count { it }
    val otherApps: Boolean get() = accessibility || voiceKeyboard
}

internal fun setupProgress(c: Context, prefs: SharedPreferences, microphone: Boolean = micGranted(c)): SetupProgress {
    val needsNotifications = Build.VERSION.SDK_INT >= 33
    val notifications = !needsNotifications ||
        ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val local = prefs.getBoolean("use_local", true)
    val selected = MODEL_CATALOG.firstOrNull { it.archive == prefs.getString("model_name", "") }
    val remote = SpeechFlows.primaryProfile(c)
    val ready = if (local) {
        selected?.let { ModelDownloader.isInstalled(c, it) } == true
    } else {
        remote?.let { runCatching { it.validate(SecureKeyStorage.profileApiKey(c, it.id)) }.isSuccess } == true
    }
    val name = (if (local) selected?.name else remote?.name).orEmpty().substringBefore(" (")
    return SetupProgress(microphone, notifications, needsNotifications, FloatingMicSetup.enabled(c), ready, name, ImeSetup.status(c) != ImeStatus.OFF, localSpeech = local)
}

/** Where the Speech step goes: Models for a phone flow, the Speech screen (the flow and its connections) for Cloud and Server. */
internal fun setupSpeechRoute(progress: SetupProgress): String = if (progress.localSpeech) Routes.MODELS else Routes.SPEECH

/** Reconnects the floating mic, or asks first (the disclosure) before sending the user to Accessibility settings when the service is not connected. */
private fun refreshKeyboardMic(c: Context, askAccessibility: () -> Unit) {
    c.appPrefs().edit().putBoolean("service_master_enabled", true).apply()
    val service = DictationOverlayService.instance
    if (service != null) {
        service.refreshFloatingMic()
    } else {
        askAccessibility()
    }
}

@Composable private fun OtherAppsLine(title: String, status: String, button: @Composable () -> Unit) {
    Column(Modifier.padding(bottom = Spacing.s12), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        button()
    }
}

@Composable private fun LinkButton(text: String, onClick: () -> Unit) {
    TextButton(onClick, Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** A calm, ordered checklist. The first open step carries the filled button; later open steps stay quiet. */
@Composable internal fun SetupScreen(c: Context, revision: Int, requestMic: () -> Unit, navigate: (String) -> Unit) {
    val progress = remember(revision) { setupProgress(c, c.appPrefs()) }
    var disclosure by rememberSaveable { mutableStateOf(false) }
    var fromRefresh by rememberSaveable { mutableStateOf(false) }
    if (disclosure) {
        // Tell the user how to reconnect only after they agreed, on the refresh route.
        AccessibilityDisclosureDialog(c, afterAgree = { if (fromRefresh) c.notice(c.getString(R.string.l10n_su_reconnect_notice)) }) {
            disclosure = false; fromRefresh = false
        }
    }
    SetupContent(
        progress,
        onMicrophone = requestMic,
        onNotifications = { c.openSystem(Settings.ACTION_APP_NOTIFICATION_SETTINGS) },
        onAccessibility = { fromRefresh = false; disclosure = true },
        onKeyboard = { if (progress.voiceKeyboard) ImeSetup.showPicker(c) else ImeSetup.openSettings(c) },
        onModel = { navigate(setupSpeechRoute(progress)) },
        onAppInfo = { c.openSystem(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) },
        onSecurity = { c.openSystem(Settings.ACTION_SECURITY_SETTINGS) },
        onBattery = { c.openBatterySettings() },
        onRefresh = { refreshKeyboardMic(c) { fromRefresh = true; disclosure = true } },
        onRecord = { navigate("studio") },
    )
}

@Composable internal fun SetupContent(
    progress: SetupProgress,
    onMicrophone: () -> Unit = {}, onNotifications: () -> Unit = {}, onAccessibility: () -> Unit = {}, onKeyboard: () -> Unit = {}, onModel: () -> Unit = {},
    onAppInfo: () -> Unit = {}, onSecurity: () -> Unit = {}, onBattery: () -> Unit = {}, onRefresh: () -> Unit = {}, onRecord: () -> Unit = {},
) {
    val headline = if (progress.done >= progress.total) stringResource(R.string.l10n_su_headline_done) else stringResource(R.string.l10n_su_headline_count, progress.done, progress.total)
    // Only the first open required step gets the filled button, so there is always exactly one clear next move. The optional step never takes it.
    val open = listOf(
        "microphone" to !progress.microphone,
        "notifications" to (progress.notificationsNeeded && !progress.notifications),
        "model" to !progress.model,
    )
    val primary = open.firstOrNull { it.second }?.first
    @Composable fun action(step: String, label: String, onClick: () -> Unit) {
        when {
            open.first { it.first == step }.second.not() -> Unit
            step == primary -> PrimaryButton(label, onClick, Modifier.fillMaxWidth())
            else -> SecondaryButton(label, onClick, Modifier.fillMaxWidth())
        }
    }

    SettingsColumn {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Text(headline, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.l10n_su_intro),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Card {
            val modelNumber = if (progress.notificationsNeeded) 3 else 2
            SetupStep(
                1, stringResource(R.string.l10n_su_mic_title),
                stringResource(if (progress.microphone) R.string.l10n_su_allowed else R.string.l10n_su_mic_needed), progress.microphone,
            ) { action("microphone", stringResource(R.string.l10n_su_allow_mic), onMicrophone) }
            if (progress.notificationsNeeded) {
                SetupStep(
                    2, stringResource(R.string.l10n_su_notif_title),
                    stringResource(if (progress.notifications) R.string.l10n_su_allowed else R.string.l10n_su_notif_why), progress.notifications,
                ) { action("notifications", stringResource(R.string.l10n_su_allow_notif), onNotifications) }
            }
            SetupStep(
                modelNumber, stringResource(R.string.l10n_su_model_title),
                if (progress.model) stringResource(R.string.l10n_su_model_ready, progress.modelName.ifBlank { stringResource(R.string.l10n_su_speech_connection) }) else stringResource(R.string.l10n_su_model_todo),
                progress.model, divider = false,
            ) { action("model", stringResource(R.string.l10n_su_choose_model), onModel) }
        }
        // The numbered list above is the whole count ("0 of N steps done"). Dictating in other apps is not a step, so it sits apart, unnumbered.
        Section(stringResource(R.string.l10n_su_optional_heading), style = GroupStyle.Primary) {
            CardBody(spacing = Spacing.s8) {
                Text(stringResource(R.string.l10n_su_other_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(if (progress.otherApps) R.string.l10n_su_other_ready else R.string.l10n_su_other_pick),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OtherAppsLine(
                    stringResource(R.string.l10n_su_fmic_title),
                    when {
                        progress.accessibility -> stringResource(R.string.l10n_su_fmic_on)
                        // The voice keyboard finishes setup, so say plainly why no floating mic shows up.
                        progress.voiceKeyboard -> stringResource(R.string.l10n_su_fmic_kbd)
                        else -> stringResource(R.string.l10n_su_fmic_off)
                    },
                ) { if (!progress.accessibility) SecondaryButton(stringResource(R.string.l10n_su_open_a11y), onAccessibility, Modifier.fillMaxWidth()) }
                OtherAppsLine(
                    stringResource(R.string.l10n_su_kbd_title),
                    stringResource(if (progress.voiceKeyboard) R.string.l10n_su_kbd_on else R.string.l10n_su_kbd_off),
                ) {
                    val label = stringResource(if (progress.voiceKeyboard) R.string.l10n_su_choose_kbd else R.string.l10n_su_turn_on_kbd)
                    SecondaryButton(label, onKeyboard, Modifier.fillMaxWidth())
                }
            }
        }
        // Optional and collapsed; nothing is stored or downloaded until Download is tapped. Hidden while the feature is off.
        TwoLanguagesRow()
        LearnMoreSettings(label = stringResource(R.string.l10n_su_trouble)) {
            if (Build.VERSION.SDK_INT >= 33) {
                Text(
                    stringResource(R.string.l10n_su_help_restricted),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LinkButton(stringResource(R.string.l10n_su_open_appinfo), onAppInfo)
            }
            Text(
                stringResource(R.string.l10n_su_help_samsung),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LinkButton(stringResource(R.string.l10n_su_open_security), onSecurity)
            LinkButton(stringResource(R.string.l10n_su_refresh_kbd), onRefresh)
            Text(
                stringResource(R.string.help_overlay_undo),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.l10n_su_help_battery),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LinkButton(stringResource(R.string.l10n_su_battery_settings), onBattery)
            LinkButton(stringResource(R.string.l10n_su_record_without), onRecord)
        }
    }
}
