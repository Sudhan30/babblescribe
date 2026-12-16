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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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

/** The last first-run step. Stateless: every button reports to the caller, and the disclosure dialog is the caller's. */
@Composable internal fun FloatingMicStepContent(
    on: Boolean,
    triedSettings: Boolean,
    restrictedHelp: Boolean,
    onTurnOn: () -> Unit,
    onNotNow: () -> Unit,
    onAppInfo: () -> Unit,
    onFinish: () -> Unit,
    onBack: () -> Unit,
) {
    SettingsColumn {
        StepHeader(
            SetupStage.FLOATING, stringResource(R.string.l10n_su_f_head),
            stringResource(R.string.l10n_su_f_body),
        )
        Text(stringResource(R.string.setup_floating_keyboard_note), Modifier.testTag("setup-floating-keyboard-note"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (on) {
            InlineStatus(stringResource(R.string.l10n_su_f_on), kind = StatusKind.Success)
            PrimaryButton(stringResource(R.string.l10n_su_f_finish), onFinish, Modifier.fillMaxWidth())
        } else {
            if (triedSettings) InlineStatus(stringResource(R.string.l10n_su_f_still_off), kind = StatusKind.Problem)
            else Text(
                stringResource(R.string.l10n_su_f_needs),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Android shows "Allow restricted settings" only after a blocked attempt, so the help waits for the first try.
            if (restrictedHelp && triedSettings) Card {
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
            PrimaryButton(stringResource(if (triedSettings) R.string.l10n_su_g_try_again else R.string.l10n_su_f_turn_on), onTurnOn, Modifier.fillMaxWidth())
            SecondaryButton(stringResource(R.string.l10n_su_f_not_now), onNotNow, Modifier.fillMaxWidth())
        }
        BackAction(onBack)
    }
}
