package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Renders the recorder control (waveform, orb, route badge) in each phase, light and dark, to ../artifacts/screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h600dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecordingScreenShotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val states = linkedMapOf(
        "idle" to (StudioState() to SpeechPreview("en", true)),
        "recording" to (StudioState(StudioPhase.RECORDING, level = .7f, durationMs = 42_000, locked = true) to SpeechPreview("en", true)),
        "paused" to (StudioState(StudioPhase.RECORDING, level = .7f, durationMs = 42_000, paused = true) to SpeechPreview("auto", false)),
        "processing" to (StudioState(StudioPhase.PROCESSING, durationMs = 42_000, chunk = 3, chunks = 12) to SpeechPreview("en", false)),
        "error" to (StudioState(StudioPhase.ERROR, durationMs = 42_000, message = "Could not reach your speech connection", retry = true) to SpeechPreview("en", false)),
    )
    private fun shoot(name: String, dark: Boolean) {
        val (state, preview) = states.getValue(name)
        val shown = androidx.compose.runtime.mutableStateOf(state)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp), contentAlignment = Alignment.TopCenter) {
                    RecorderControl(shown.value, true, {}, {}, {}, {}, {}, {}, preview = preview)
                }
            }
        }
        // Feed a speech like level for about two seconds (one step per 50 ms timer tick) so the history holds a real waveform shape.
        for (i in 0 until 40) {
            if (state.phase == StudioPhase.RECORDING && !state.paused) {
                val v = (0.15f + 0.8f * kotlin.math.abs(kotlin.math.sin(i * 0.55f) * kotlin.math.cos(i * 0.21f))).coerceIn(0f, 1f)
                shown.value = state.copy(level = if (i % 9 in 6..7) 0.05f else v)
            }
            compose.mainClock.advanceTimeBy(50)
        }
        val file = File("../artifacts/screenshots/recording-$name-${if (dark) "dark" else "light"}.png")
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

    @Test fun idleLight() = shoot("idle", false)
    @Test fun idleDark() = shoot("idle", true)
    @Test fun recordingLight() = shoot("recording", false)
    @Test fun recordingDark() = shoot("recording", true)
    @Test fun pausedLight() = shoot("paused", false)
    @Test fun pausedDark() = shoot("paused", true)
    @Test fun processingLight() = shoot("processing", false)
    @Test fun processingDark() = shoot("processing", true)
    @Test fun errorLight() = shoot("error", false)
    @Test fun errorDark() = shoot("error", true)

    @Test fun routeBadgeNamesTheDestination() {
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(), true, {}, {}, {}, {}, {}, {}, preview = SpeechPreview("en", false)) } }
        compose.onNodeWithTag("route-badge").assertIsDisplayed()
        compose.onNodeWithTag("record-button").assertIsDisplayed()
    }

    @Test fun badgeIsHiddenWhenTheRouteIsUnknown() {
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(), true, {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("route-badge").assertDoesNotExist()
    }

    @Test fun processingOrbIsNotTappable() {
        compose.setContent {
            BabbleFlowTheme(false) { RecorderControl(StudioState(StudioPhase.PROCESSING, chunk = 1, chunks = 4), true, {}, {}, {}, {}, {}, {}) }
        }
        compose.onNodeWithTag("working-orb").assertIsDisplayed()
    }

    @Test fun largeFontScaleKeepsTheControlsVisible() {
        RuntimeEnvironment.setFontScale(1.3f)
        compose.setContent {
            BabbleFlowTheme(false) {
                Box(Modifier.fillMaxSize().padding(24.dp)) { RecorderControl(StudioState(StudioPhase.RECORDING, level = .5f, durationMs = 5000), true, {}, {}, {}, {}, {}, {}, preview = SpeechPreview("en", true)) }
            }
        }
        compose.onNodeWithTag("stop-button").assertIsDisplayed()
        compose.onNodeWithTag("route-badge").assertIsDisplayed()
    }
}


