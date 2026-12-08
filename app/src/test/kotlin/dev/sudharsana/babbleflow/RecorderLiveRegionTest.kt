package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * A screen reader hears a change to the Recorder or Home headline, a Recorder error and the Recorder's message line without exploring the screen again.
 * Polite on purpose: it waits for the reader to finish speaking and never interrupts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderLiveRegionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel

    private class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { onLevel(.5f, 1000) }
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "live-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.appPrefs().edit().putBoolean("use_local", false).commit()
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello.", language = "en") }, { route }, { true })
    }

    private fun liveRegion(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion)

    @Test fun `the Recorder headline is a polite live region before and after recording starts`() {
        compose.setContent { BabbleFlowApp(compose.activity, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("studio-headline").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("studio-headline").assertTextEquals("Ready to record.")
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
        compose.runOnUiThread { studio.start() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING && compose.onAllNodesWithTag("studio-headline").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("studio-headline").assertTextEquals(studioHeadline(compose.activity, studio.state.value, true))
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
    }

    @Test fun `a Recorder error is announced as one polite message`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                RecorderControl(StudioState(phase = StudioPhase.ERROR, message = "Could not reach the speech server."), true, {}, {}, {}, {}, {}, {})
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("error-message").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(LiveRegionMode.Polite, liveRegion("error-message"))
        // Merged, so the reader announces the words of the message, not an unlabelled icon.
        compose.onNodeWithTag("error-message").assertTextContains("Could not reach the speech server.")
    }

    @Test fun `the plain message line under the controls is a polite live region`() {
        compose.setContent {
            BabbleFlowTheme(false) { RecorderControl(StudioState(phase = StudioPhase.READY, message = "Copied."), true, {}, {}, {}, {}, {}, {}) }
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("studio-message").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-message"))
    }

    @Test fun `Home headline is a polite live region and only the arriving line carries it while the old one fades`() {
        var ui by mutableStateOf(HomeUiState(speech = "Whisper Base", language = "English"))
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme(false) { HomeContent(ui) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-headline").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))

        compose.runOnUiThread { ui = ui.copy(studio = StudioState(phase = StudioPhase.RECORDING)) }
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(48)
        // Mid fade: the old and the new line are both in the tree, and exactly one of them speaks.
        val nodes = compose.onAllNodesWithTag("home-headline").fetchSemanticsNodes()
        assertEquals("both lines exist during the fade", 2, nodes.size)
        val speaking = nodes.filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
        assertEquals("only one line is a live region", 1, speaking.size)
        assertEquals(ui.headline(compose.activity), speaking.single().config[SemanticsProperties.Text].joinToString { it.text })
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(1, compose.onAllNodesWithTag("home-headline").fetchSemanticsNodes().size)
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))
    }
}
