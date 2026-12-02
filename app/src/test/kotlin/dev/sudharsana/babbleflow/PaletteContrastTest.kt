package dev.sudharsana.babbleflow

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowColors
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.DarkExtras
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightExtras
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** WCAG 2.x contrast for every text, icon and status pair the app draws. */
class PaletteContrastTest {
    private fun channel(v: Float): Double {
        val c = v.toDouble()
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(c: Color) = 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)

    private fun ratio(a: Color, b: Color): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun check(mode: String, scheme: ColorScheme, extras: BabbleFlowColors) {
        // Body text needs 4.5:1.
        val text = listOf(
            "onBackground/background" to (scheme.onBackground to scheme.background),
            "onSurface/surface" to (scheme.onSurface to scheme.surface),
            "secondary text/background" to (scheme.onSurfaceVariant to scheme.background),
            "secondary text/surface" to (scheme.onSurfaceVariant to scheme.surface),
            "secondary text/surfaceVariant" to (scheme.onSurfaceVariant to scheme.surfaceVariant),
            "primary/surface" to (scheme.primary to scheme.surface),
            "primary/background" to (scheme.primary to scheme.background),
            "selected icon/primaryContainer" to (scheme.primary to scheme.primaryContainer),
            "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
            "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "secondary/surface" to (scheme.secondary to scheme.surface),
            "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
            "tertiary/surface" to (scheme.tertiary to scheme.surface),
            "onTertiary/tertiary" to (scheme.onTertiary to scheme.tertiary),
            "onTertiaryContainer/tertiaryContainer" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
            "status text/hero" to (scheme.onSurfaceVariant to scheme.primaryContainer),
            "onSecondaryContainer/secondaryContainer" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "onError/error" to (scheme.onError to scheme.error),
            "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
            "recording/surface" to (extras.recording to scheme.surface),
            "recording/background" to (extras.recording to scheme.background),
            "error/surface" to (scheme.error to scheme.surface),
            "error/background" to (scheme.error to scheme.background),
            "onRecording/recording" to (extras.onRecording to extras.recording),
            "inverseOnSurface/inverseSurface" to (scheme.inverseOnSurface to scheme.inverseSurface),
        )
        for ((name, pair) in text) {
            val r = ratio(pair.first, pair.second)
            assertTrue("$mode $name is %.2f, needs 4.5".format(r), r >= 4.5)
        }
        // Dividers are decorative; the outline separates controls and must stay visible against its surface.
        assertTrue("$mode hairline must differ from background", ratio(extras.hairline, scheme.background) > 1.1)
        assertTrue("$mode hairline must differ from surface", ratio(extras.hairline, scheme.surface) > 1.1)
        assertTrue("$mode outline/surface", ratio(scheme.outline, scheme.surface) >= 1.5)
    }

    @Test fun lightPairsPass() = check("light", LightColorScheme, LightExtras)

    @Test fun darkPairsPass() = check("dark", DarkColorScheme, DarkExtras)

    @Test fun dividerUsesSpecToken() {
        assertEquals(0xFFDCE2D9.toInt(), LightColorScheme.outlineVariant.toArgb())
        assertEquals(LightColorScheme.outlineVariant.toArgb(), LightExtras.hairline.toArgb())
        assertEquals(DarkColorScheme.outlineVariant.toArgb(), DarkExtras.hairline.toArgb())
    }
}
