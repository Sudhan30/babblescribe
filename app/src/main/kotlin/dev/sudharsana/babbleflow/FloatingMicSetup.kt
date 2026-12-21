package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Facts the last first-run step needs: is the service on, did the user decline, and does Android restrict the switch. */
internal object FloatingMicSetup {
    /** Holds "skipped" once the user chose Not now, so setup never asks again. */
    const val KEY = "setup_floating_mic"
    private const val PLAY_STORE = "com.android.vending"

    fun skipped(prefs: SharedPreferences) = prefs.getString(KEY, null) == "skipped"
    fun markSkipped(prefs: SharedPreferences) = prefs.edit().putString(KEY, "skipped").apply()

    /** The service is connected, or Android lists it as enabled (the list updates before the connection does). */
    fun enabled(c: Context): Boolean {
        if (DictationOverlayService.instance != null) return true
        val ours = ComponentName(c.packageName, DictationOverlayService::class.java.name)
        val list = runCatching { Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }.getOrNull().orEmpty()
        return list.split(':').any { ComponentName.unflattenFromString(it) == ours }
    }

    /** Who installed this app, or null when Android does not say. */
    internal var installer: (Context) -> String? = { c ->
        runCatching {
            if (Build.VERSION.SDK_INT >= 30) c.packageManager.getInstallSourceInfo(c.packageName).installingPackageName
            else @Suppress("DEPRECATION") c.packageManager.getInstallerPackageName(c.packageName)
        }.getOrNull()
    }

    /**
     * Android 13 and newer grey out the Accessibility switch of an app that did not come from a store, until the user allows
     * restricted settings in App info. Google Play installs are exempt, so only they skip the help.
     */
    fun restrictedHelpApplies(c: Context, sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= 33 && installer(c) != PLAY_STORE
}

/**
 * The last first-run step: the floating mic and the voice keyboard, both optional. Stateless: every button reports to the caller,
 * and the disclosure dialog is the caller's. Nothing here starts the microphone.
 */
@Composable internal fun FloatingMicStepContent(
    on: Boolean,
    triedSettings: Boolean,
    restrictedHelp: Boolean,
    onTurnOn: () -> Unit,
    onNotNow: () -> Unit,
    onAppInfo: () -> Unit,
    onFinish: () -> Unit,
    onBack: () -> Unit,
    keyboard: ImeStatus = ImeStatus.OFF,
    onKeyboard: () -> Unit = {},
) {
    SettingsColumn {
        StepHeader(
            SetupStage.FLOATING, stringResource(R.string.l10n_su_other_title),
            stringResource(R.string.setup_other_body),
        )
        OtherAppsOption(stringResource(R.string.settings_typing_floating_title), stringResource(R.string.l10n_su_f_body)) {
            if (on) InlineStatus(stringResource(R.string.l10n_su_f_on), kind = StatusKind.Success)
            else {
                if (triedSettings) InlineStatus(stringResource(R.string.l10n_su_f_still_off), kind = StatusKind.Problem)
                else Text(
                    stringResource(R.string.l10n_su_f_needs),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PrimaryButton(stringResource(if (triedSettings) R.string.l10n_su_g_try_again else R.string.l10n_su_f_turn_on), onTurnOn, Modifier.fillMaxWidth())
            }
        }
        // Android shows "Allow restricted settings" only after a blocked attempt, so the help waits for the first try.
        if (!on && restrictedHelp && triedSettings) Card {
            Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.s8)) {
                Text(stringResource(R.string.l10n_su_f_greyed), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.l10n_su_f_blocked),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.l10n_su_help_blocked),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SecondaryButton(stringResource(R.string.l10n_su_f_open_info), onAppInfo, Modifier.fillMaxWidth())
            }
        }
        OtherAppsOption(stringResource(R.string.l10n_su_kbd_title), stringResource(R.string.setup_kbd_line)) {
            if (keyboard != ImeStatus.OFF) InlineStatus(stringResource(R.string.l10n_su_kbd_on), kind = StatusKind.Success)
            SecondaryButton(
                stringResource(if (keyboard == ImeStatus.OFF) R.string.l10n_su_turn_on_kbd else R.string.l10n_su_choose_kbd),
                onKeyboard, Modifier.fillMaxWidth(),
            )
        }
        when {
            on -> PrimaryButton(stringResource(R.string.l10n_su_f_finish), onFinish, Modifier.fillMaxWidth())
            // Either way setup ends and the floating mic is not asked about again.
            else -> SecondaryButton(stringResource(if (keyboard == ImeStatus.OFF) R.string.l10n_su_f_not_now else R.string.l10n_su_f_finish), onNotNow, Modifier.fillMaxWidth())
        }
        BackAction(onBack)
    }
}

@Composable private fun OtherAppsOption(title: String, line: String, actions: @Composable () -> Unit) {
    Card {
        Column(Modifier.padding(vertical = Spacing.s12), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Spacing.s8)) {
            Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            actions()
        }
    }
}
