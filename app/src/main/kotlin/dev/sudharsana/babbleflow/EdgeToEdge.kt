package dev.sudharsana.babbleflow

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * Draws an activity behind the system bars on every Android version, as Android 15 and newer do on their own. The bars are clear, with no contrast
 * shade from Android, so each shows the colour the app draws there, and the icons follow the app's Appearance choice, which can differ from the
 * phone's theme. Call it from `onCreate`. An activity that stays alive when the phone switches between light and dark calls it again then.
 */
internal fun ComponentActivity.drawBehindSystemBars() {
    val style = if (AppearanceMode.isDark(this, AppearanceMode.read(this))) SystemBarStyle.dark(Color.TRANSPARENT)
        else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
}
