package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalIsDark = staticCompositionLocalOf { false }
internal val LocalBabbleFlowColors = staticCompositionLocalOf { LightExtras }

/** Accessors for tokens outside MaterialTheme. */
internal object BabbleScribe {
    val isDark: Boolean @Composable @ReadOnlyComposable get() = LocalIsDark.current
    val colors: BabbleFlowColors @Composable @ReadOnlyComposable get() = LocalBabbleFlowColors.current
}

/** The saved `appearance` preference ("System", "Light", "Dark") resolved to a dark flag. */
@Composable internal fun appearanceIsDark(appearance: String): Boolean =
    appearance == "Dark" || (appearance != "Light" && isSystemInDarkTheme())

/** No dynamic colour: the palette is the brand. */
@Composable internal fun BabbleFlowTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalIsDark provides darkTheme,
        LocalBabbleFlowColors provides if (darkTheme) DarkExtras else LightExtras,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
            typography = BabbleFlowTypography,
            shapes = BabbleFlowShapes,
            content = content,
        )
    }
}
