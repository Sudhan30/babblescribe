package dev.sudharsana.babbleflow

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge

/**
 * Draws an activity behind the system bars on every Android version, as Android 15 and newer do on their own. The bar icons follow the app's
 * Appearance choice, which can differ from the phone's theme. Behind three button navigation Android keeps its own contrast shade.
 * Call it from `onCreate`.
 */
internal fun ComponentActivity.drawBehindSystemBars() {
    val appearance = AppearanceMode.read(this)
    val dark = { resources: Resources ->
        appearance == "Dark" || (appearance != "Light" && resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    }
    // The scrim colours only apply below Android 10, which this app does not run on.
    val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT, dark)
    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
}
