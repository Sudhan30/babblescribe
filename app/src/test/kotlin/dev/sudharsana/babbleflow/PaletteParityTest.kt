package dev.sudharsana.babbleflow

import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.DarkExtras
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightExtras
import android.view.ContextThemeWrapper
import com.google.android.material.R as M3
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The XML tokens (windows, splash, floating overlay) and the Compose tokens must be the same colours. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PaletteParityTest {
    private fun xml(id: Int) = ContextCompat.getColor(ApplicationProvider.getApplicationContext(), id)

    @Test fun lightXmlMatchesComposeLight() {
        RuntimeEnvironment.setQualifiers("+notnight")
        assertEquals(LightColorScheme.background.toArgb(), xml(R.color.bf_background))
        assertEquals(LightColorScheme.surface.toArgb(), xml(R.color.bf_surface))
        assertEquals(LightColorScheme.onSurface.toArgb(), xml(R.color.bf_ink))
        assertEquals(LightColorScheme.onSurfaceVariant.toArgb(), xml(R.color.bf_muted))
        assertEquals(LightColorScheme.outlineVariant.toArgb(), xml(R.color.bf_hairline))
        assertEquals(LightColorScheme.outline.toArgb(), xml(R.color.bf_outline))
        assertEquals(LightColorScheme.primary.toArgb(), xml(R.color.bf_accent))
        assertEquals(LightColorScheme.onPrimary.toArgb(), xml(R.color.bf_on_accent))
        assertEquals(LightColorScheme.primaryContainer.toArgb(), xml(R.color.bf_accent_container))
        assertEquals(LightColorScheme.onPrimaryContainer.toArgb(), xml(R.color.bf_on_accent_container))
        assertEquals(LightColorScheme.secondary.toArgb(), xml(R.color.bf_secondary))
        assertEquals(LightColorScheme.secondaryContainer.toArgb(), xml(R.color.bf_secondary_container))
        assertEquals(LightColorScheme.onSecondaryContainer.toArgb(), xml(R.color.bf_on_secondary_container))
        assertEquals(LightColorScheme.tertiary.toArgb(), xml(R.color.bf_tertiary))
        assertEquals(LightColorScheme.tertiaryContainer.toArgb(), xml(R.color.bf_tertiary_container))
        assertEquals(LightColorScheme.onTertiaryContainer.toArgb(), xml(R.color.bf_on_tertiary_container))
        assertEquals(LightColorScheme.errorContainer.toArgb(), xml(R.color.bf_error_container))
        assertEquals(LightColorScheme.onErrorContainer.toArgb(), xml(R.color.bf_on_error_container))
        assertEquals(LightColorScheme.surfaceVariant.toArgb(), xml(R.color.bf_surface_variant))
        assertEquals(LightExtras.recording.toArgb(), xml(R.color.bf_recording))
        assertEquals(LightExtras.hairline.toArgb(), xml(R.color.bf_hairline))
        assertEquals(LightColorScheme.background.toArgb(), xml(R.color.splash_background))
        assertEquals(LightColorScheme.primary.toArgb(), xml(R.color.splash_mark))
        assertIdentityColours()
    }

    @Test fun darkXmlMatchesComposeDark() {
        RuntimeEnvironment.setQualifiers("+night")
        assertEquals(DarkColorScheme.background.toArgb(), xml(R.color.bf_background))
        assertEquals(DarkColorScheme.surface.toArgb(), xml(R.color.bf_surface))
        assertEquals(DarkColorScheme.onSurface.toArgb(), xml(R.color.bf_ink))
        assertEquals(DarkColorScheme.onSurfaceVariant.toArgb(), xml(R.color.bf_muted))
        assertEquals(DarkColorScheme.outlineVariant.toArgb(), xml(R.color.bf_hairline))
        assertEquals(DarkColorScheme.outline.toArgb(), xml(R.color.bf_outline))
        assertEquals(DarkColorScheme.primary.toArgb(), xml(R.color.bf_accent))
        assertEquals(DarkColorScheme.onPrimary.toArgb(), xml(R.color.bf_on_accent))
        assertEquals(DarkColorScheme.primaryContainer.toArgb(), xml(R.color.bf_accent_container))
        assertEquals(DarkColorScheme.onPrimaryContainer.toArgb(), xml(R.color.bf_on_accent_container))
        assertEquals(DarkColorScheme.secondary.toArgb(), xml(R.color.bf_secondary))
        assertEquals(DarkColorScheme.secondaryContainer.toArgb(), xml(R.color.bf_secondary_container))
        assertEquals(DarkColorScheme.onSecondaryContainer.toArgb(), xml(R.color.bf_on_secondary_container))
        assertEquals(DarkColorScheme.tertiary.toArgb(), xml(R.color.bf_tertiary))
        assertEquals(DarkColorScheme.tertiaryContainer.toArgb(), xml(R.color.bf_tertiary_container))
        assertEquals(DarkColorScheme.onTertiaryContainer.toArgb(), xml(R.color.bf_on_tertiary_container))
        assertEquals(DarkColorScheme.errorContainer.toArgb(), xml(R.color.bf_error_container))
        assertEquals(DarkColorScheme.onErrorContainer.toArgb(), xml(R.color.bf_on_error_container))
        assertEquals(DarkColorScheme.surfaceVariant.toArgb(), xml(R.color.bf_surface_variant))
        assertEquals(DarkExtras.recording.toArgb(), xml(R.color.bf_recording))
        assertEquals(DarkExtras.hairline.toArgb(), xml(R.color.bf_hairline))
        assertEquals(DarkColorScheme.background.toArgb(), xml(R.color.splash_background))
        assertEquals(DarkColorScheme.primary.toArgb(), xml(R.color.splash_mark))
        assertIdentityColours()
    }

    /** The always visible mic and launcher keep the same identity in either system mode. */
    private fun assertIdentityColours() {
        assertEquals(LightColorScheme.primary.toArgb(), xml(R.color.ic_launcher_background))
        assertEquals(LightColorScheme.primary.toArgb(), xml(R.color.overlay_button_fill))
        assertEquals(LightColorScheme.background.toArgb(), xml(R.color.overlay_button_mark))
    }

    /** The top bar hairline (outlineVariant) and the card border (the extras' hairline) are one colour, and the XML token matches both, in both modes. */
    @Test fun hairlinesAreOneColourInBothModes() {
        assertEquals(LightColorScheme.outlineVariant.toArgb(), LightExtras.hairline.toArgb())
        assertEquals(DarkColorScheme.outlineVariant.toArgb(), DarkExtras.hairline.toArgb())
        RuntimeEnvironment.setQualifiers("+notnight")
        assertEquals(LightColorScheme.outlineVariant.toArgb(), xml(R.color.bf_hairline))
        RuntimeEnvironment.setQualifiers("+night")
        assertEquals(DarkColorScheme.outlineVariant.toArgb(), xml(R.color.bf_hairline))
    }

    /** What system surfaces (splash, dialogs, widgets) read is the theme, not the colour files: every slot the theme sets must resolve to the Compose scheme. */
    private fun assertThemeMatches(scheme: androidx.compose.material3.ColorScheme, extras: dev.sudharsana.babbleflow.ui.theme.BabbleFlowColors) {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_BabbleScribe)
        fun attr(id: Int): Int = context.obtainStyledAttributes(intArrayOf(id)).let { a -> a.getColor(0, 0).also { a.recycle() } }
        assertEquals(scheme.onPrimary.toArgb(), attr(M3.attr.colorOnPrimary))
        assertEquals(scheme.secondary.toArgb(), attr(M3.attr.colorSecondary))
        assertEquals(scheme.onSecondary.toArgb(), attr(M3.attr.colorOnSecondary))
        assertEquals(scheme.secondaryContainer.toArgb(), attr(M3.attr.colorSecondaryContainer))
        assertEquals(scheme.onSecondaryContainer.toArgb(), attr(M3.attr.colorOnSecondaryContainer))
        assertEquals(scheme.tertiary.toArgb(), attr(M3.attr.colorTertiary))
        assertEquals(scheme.onTertiary.toArgb(), attr(M3.attr.colorOnTertiary))
        assertEquals(scheme.tertiaryContainer.toArgb(), attr(M3.attr.colorTertiaryContainer))
        assertEquals(scheme.onTertiaryContainer.toArgb(), attr(M3.attr.colorOnTertiaryContainer))
        assertEquals(scheme.onError.toArgb(), attr(M3.attr.colorOnError))
        assertEquals(scheme.errorContainer.toArgb(), attr(M3.attr.colorErrorContainer))
        assertEquals(scheme.onErrorContainer.toArgb(), attr(M3.attr.colorOnErrorContainer))
        assertEquals(scheme.surface.toArgb(), attr(M3.attr.colorSurface))
        assertEquals(scheme.onSurface.toArgb(), attr(M3.attr.colorOnSurface))
        assertEquals(scheme.surfaceVariant.toArgb(), attr(M3.attr.colorSurfaceVariant))
        assertEquals(scheme.onSurfaceVariant.toArgb(), attr(M3.attr.colorOnSurfaceVariant))
        assertEquals(scheme.outline.toArgb(), attr(M3.attr.colorOutline))
        assertEquals(extras.hairline.toArgb(), attr(M3.attr.colorOutlineVariant))
        assertEquals(scheme.onBackground.toArgb(), attr(M3.attr.colorOnBackground))
    }

    @Test fun lightThemeSlotsMatchComposeLight() { RuntimeEnvironment.setQualifiers("+notnight"); assertThemeMatches(LightColorScheme, LightExtras) }
    @Test fun darkThemeSlotsMatchComposeDark() { RuntimeEnvironment.setQualifiers("+night"); assertThemeMatches(DarkColorScheme, DarkExtras) }
}
