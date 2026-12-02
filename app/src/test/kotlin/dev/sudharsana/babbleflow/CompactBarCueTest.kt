package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** In compact height (under 480 dp) the recording panel drops the waveform but keeps one line of text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w640dp-h360dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompactBarCueTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun compactHeightKeepsTheTextCueWhileRecording() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        BottomBar(Routes.HOME, StudioState(phase = StudioPhase.RECORDING), {}, { false }, {}, {})
                    }
                }
            }
        }
        compose.onNodeWithTag("bar-panel-cue", useUnmergedTree = true).assertExists()
    }

    private fun bar(state: StudioState) = compose.setContent {
        BabbleFlowTheme(false) {
            Surface(color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) { BottomBar(Routes.HOME, state, {}, { false }, {}, {}) }
            }
        }
    }

    @Test fun compactHeightDrawsNoWaveform() {
        bar(StudioState(phase = StudioPhase.RECORDING, level = 0.6f))
        compose.onNodeWithTag("bar-waveform", useUnmergedTree = true).assertDoesNotExist()
    }

    /** Tall screens show the shared waveform; a paused take reads level 0, so the timer stops and the test thread still goes idle (no endless animation). */
    @Test @Config(qualifiers = "w412dp-h892dp-xhdpi") fun tallScreenShowsTheSharedWaveformAndPausedIdles() {
        bar(StudioState(phase = StudioPhase.RECORDING, paused = true, level = 0.6f))
        compose.waitForIdle()
        compose.onNodeWithTag("bar-waveform", useUnmergedTree = true).assertExists()
    }

    @Test fun barLabelsNeverShrinkBelowNineSp() {
        assertTrue(BAR_LABEL_MIN_SP >= 9)
    }
}
