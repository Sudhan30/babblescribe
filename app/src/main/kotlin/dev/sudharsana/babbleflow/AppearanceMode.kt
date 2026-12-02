package dev.sudharsana.babbleflow

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate

/**
 * The in app Appearance choice ("System", "Light", "Dark") for everything that is not Compose content: the window background and system bars
 * (through AppCompat's night mode) and the floating mic's View colours (through a configuration context). Compose screens read the same
 * preference through `appearanceIsDark`.
 */
internal object AppearanceMode {
    const val KEY = "appearance"

    fun read(context: Context): String = context.appPrefs().getString(KEY, "System") ?: "System"

    /** AppCompat's night mode for a saved choice. An unknown value follows the system. */
    fun nightMode(appearance: String): Int = when (appearance) {
        "Dark" -> AppCompatDelegate.MODE_NIGHT_YES
        "Light" -> AppCompatDelegate.MODE_NIGHT_NO
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    /**
     * Sets the app wide night mode. Returns true when it changed. A change recreates the open AppCompat activity, the same way an OS dark mode
     * switch already does; recording lives in the process wide recorder, so it carries on. At process start nothing is open, so nothing recreates.
     */
    fun apply(appearance: String): Boolean {
        val mode = nightMode(appearance)
        if (AppCompatDelegate.getDefaultNightMode() == mode) return false
        AppCompatDelegate.setDefaultNightMode(mode)
        return true
    }

    /** Whether the choice is dark given the context's own night state when the choice is System. */
    fun isDark(context: Context, appearance: String): Boolean = when (appearance) {
        "Dark" -> true
        "Light" -> false
        else -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    /** A context whose resources resolve light or dark colours by the choice. System returns [base] unchanged. */
    fun themed(base: Context, appearance: String): Context {
        val night = when (appearance) {
            "Dark" -> Configuration.UI_MODE_NIGHT_YES
            "Light" -> Configuration.UI_MODE_NIGHT_NO
            else -> return base
        }
        val config = Configuration(base.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        return base.createConfigurationContext(config)
    }
}
