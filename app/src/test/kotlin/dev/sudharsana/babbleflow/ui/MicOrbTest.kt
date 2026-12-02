package dev.sudharsana.babbleflow.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Renders every [MicOrbState] light and dark to ../artifacts/screenshots and checks recomposition and semantics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w200dp-h200dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MicOrbTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun clearProbe() { micOrbCompositionProbe = null }

    private var shown by mutableStateOf(Triple(false, MicOrbState.READY, false))
    private var mounted = false

    private fun shoot(state: MicOrbState, dark: Boolean) {
        shown = Triple(dark, state, false)
        if (!mounted) {
            mounted = true
            compose.setContent {
                val (isDark, orbState, _) = shown
                BabbleFlowTheme(isDark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
                        MicOrb(
                            orbState, "Dictation", orbState.name.lowercase(), Modifier.testTag("orb"), size = 84.dp,
                            level = { 0.7f }, progress = { 0.4f }, reducedMotion = orbState == MicOrbState.PROCESSING,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val file = File("../artifacts/screenshots/micorb-${state.name.lowercase()}-${if (dark) "dark" else "light"}.png")
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.path, file.length() > 1_000)
    }

    @Test fun light() { MicOrbState.entries.forEach { shoot(it, false) } }
    @Test fun dark() { MicOrbState.entries.forEach { shoot(it, true) } }

    @Test fun levelUpdatesDoNotRecomposeTheOrb() {
        val level = mutableFloatStateOf(0f)
        var count = 0
        micOrbCompositionProbe = { count++ }
        compose.setContent {
            BabbleFlowTheme(false) {
                val read = remember { { level.floatValue } }
                MicOrb(MicOrbState.LISTENING, "Stop", "Listening", Modifier.testTag("orb"), level = read, reducedMotion = false)
            }
        }
        compose.waitForIdle()
        val settled = count
        assertTrue(settled >= 1)
        repeat(20) { i -> compose.runOnIdle { level.floatValue = (i % 5) / 5f }; compose.waitForIdle() }
        assertEquals(settled, count)
    }

    @Test fun semanticsExposeButtonRoleAndState() {
        compose.setContent {
            BabbleFlowTheme(false) { MicOrb(MicOrbState.LISTENING, "Stop dictation", "Listening", Modifier.testTag("orb"), onClick = {}) }
        }
        compose.onNodeWithTag("orb")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Stop dictation")))
    }

    @Test fun blockedOrbIsDisabled() {
        compose.setContent { BabbleFlowTheme(false) { MicOrb(MicOrbState.BLOCKED, "Start", "Blocked", Modifier.testTag("orb"), onClick = {}) } }
        compose.onNodeWithTag("orb").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
    }

    @Test fun reducedMotionProcessingSettlesWithoutALoop() {
        compose.setContent {
            BabbleFlowTheme(false) { Box(Modifier.size(120.dp)) { MicOrb(MicOrbState.PROCESSING, "Working", "Working", reducedMotion = true) } }
        }
        compose.waitForIdle() // would never return if an infinite transition were running
    }
}
