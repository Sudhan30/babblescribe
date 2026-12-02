package dev.sudharsana.babbleflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.graphics.luminance
import androidx.test.core.app.ApplicationProvider
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.BabbleMotion
import androidx.compose.animation.core.SpringSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceUiPolishTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("dock-test", Context.MODE_PRIVATE).also { it.edit().clear().commit() }

    // Dock setting
    @Test fun dockRoundTripsThroughPreferences() {
        val p = prefs()
        assertEquals(KeyboardDock.CENTER, KeyboardDock.read(p))
        KeyboardDock.entries.forEach { dock -> KeyboardDock.write(p, dock); assertEquals(dock, KeyboardDock.read(p)) }
    }

    @Test fun unknownDockValueMeansCentre() {
        assertEquals(KeyboardDock.CENTER, KeyboardDock.parse("diagonal"))
        assertEquals(KeyboardDock.CENTER, KeyboardDock.parse(null))
        assertEquals(KeyboardDock.RIGHT, KeyboardDock.LEFT.opposite)
        assertEquals(KeyboardDock.CENTER, KeyboardDock.CENTER.opposite)
    }

    @Test fun settingsChipsSaveAndShowTheChoice() {
        val p = prefs()
        compose.setContent { BabbleFlowTheme(false) { KeyboardPositionRow(p) } }
        compose.onNodeWithTag("dock-center").assertIsSelected()
        compose.onNodeWithTag("dock-left").performClick()
        compose.onNodeWithTag("dock-left").assertIsSelected()
        assertEquals(KeyboardDock.LEFT, KeyboardDock.read(p))
        compose.onNodeWithTag("dock-right").performClick()
        assertEquals("right", p.getString(KeyboardDock.PREF, null))
    }

    @Test fun dockStripButtonsReportTheirTarget() {
        val seen = mutableListOf<KeyboardDock>()
        compose.setContent {
            BabbleFlowTheme(false) { VoiceKeyboardPanel(PanelUi(), PanelActions(dock = { seen += it }), SpeechPreview("en", true), KeyboardDock.LEFT) }
        }
        compose.onNodeWithTag("vk-dock-move").performClick()
        compose.onNodeWithTag("vk-dock-full").performClick()
        assertEquals(listOf(KeyboardDock.RIGHT, KeyboardDock.CENTER), seen)
    }

    private fun shoot(dock: KeyboardDock, dark: Boolean) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.BottomCenter) {
                    VoiceKeyboardPanel(PanelUi(), PanelActions(), SpeechPreview("en", true), dock)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-keyboard").assertIsDisplayed()
        val file = File("../artifacts/screenshots/keyboard-dock-${dock.wire}-${if (dark) "dark" else "light"}.png")
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.path, file.length() > 5_000)
    }

    @Test fun dockLeftLight() = shoot(KeyboardDock.LEFT, false)
    @Test fun dockLeftDark() = shoot(KeyboardDock.LEFT, true)
    @Test fun dockRightLight() = shoot(KeyboardDock.RIGHT, false)
    @Test fun dockRightDark() = shoot(KeyboardDock.RIGHT, true)
    @Test fun dockCenterLight() = shoot(KeyboardDock.CENTER, false)
    @Test fun dockCenterDark() = shoot(KeyboardDock.CENTER, true)

    // Haptic grammar
    @Test fun appHapticsFollowTheRecorderPhases() {
        assertEquals(AppHaptic.START, AppHaptics.cueFor(StudioPhase.IDLE, StudioState(StudioPhase.RECORDING)))
        assertEquals(AppHaptic.SILENCE, AppHaptics.cueFor(StudioPhase.RECORDING, StudioState(StudioPhase.ERROR)))
        assertEquals(AppHaptic.DONE, AppHaptics.cueFor(StudioPhase.PROCESSING, StudioState(StudioPhase.READY, text = StudioText("hi"))))
        assertNull(AppHaptics.cueFor(StudioPhase.PROCESSING, StudioState(StudioPhase.READY)))
        assertNull(AppHaptics.cueFor(StudioPhase.RECORDING, StudioState(StudioPhase.RECORDING)))
        assertNull(AppHaptics.cueFor(StudioPhase.RECORDING, StudioState(StudioPhase.PROCESSING)))
    }

    // Motion tokens
    @Test fun expressiveSpringsBounceForSpaceAndNeverForEffects() {
        val spatial = BabbleMotion.spatial<Float>() as SpringSpec<Float>
        val fast = BabbleMotion.fastSpatial<Float>() as SpringSpec<Float>
        val effects = BabbleMotion.effects<Float>() as SpringSpec<Float>
        assertTrue(spatial.dampingRatio < 1f && fast.dampingRatio < spatial.dampingRatio)
        assertEquals(1f, effects.dampingRatio, 0f)
        assertTrue(fast.stiffness > spatial.stiffness && BabbleMotion.slowSpatial<Float>().let { (it as SpringSpec<Float>).stiffness } < spatial.stiffness)
    }

    @Test fun reducedMotionGivesSnapNotASpring() {
        assertTrue(BabbleMotion.spatial<Float>(reduced = true) !is SpringSpec<*>)
        assertTrue(BabbleMotion.effects<Float>(reduced = true) !is SpringSpec<*>)
    }

    // The lavender privacy accent (secondary on its container, and on the keyboard surface) must read at 4.5 to 1 in both modes.
    private fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Float {
        val hi = maxOf(a.luminance(), b.luminance())
        val lo = minOf(a.luminance(), b.luminance())
        return (hi + 0.05f) / (lo + 0.05f)
    }

    @Test fun lavenderAccentMeetsContrastInBothModes() {
        for ((name, scheme) in listOf("light" to dev.sudharsana.babbleflow.ui.theme.LightColorScheme, "dark" to dev.sudharsana.babbleflow.ui.theme.DarkColorScheme)) {
            assertTrue("$name lavender on its container", contrast(scheme.secondary, scheme.secondaryContainer) >= 4.5f)
            assertTrue("$name lavender on the keyboard surface", contrast(scheme.secondary, scheme.surface) >= 4.5f)
            assertTrue("$name text on the lavender container", contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 4.5f)
        }
    }
}
