package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The Recorder says Stop in words under the orb while a take records, and the two discard dialogs (the bottom bar's and the Recorder's) say the same sentence.
 * The orb must not move between idle, recording and working, and a screen reader must not hear Stop twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderStopLabelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val c get() = compose.activity

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "stop-label-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
    }

    @After fun restore() { RuntimeEnvironment.setFontScale(1f) }

    private fun control(phase: StudioPhase, paused: Boolean = false) = compose.setContent {
        BabbleFlowTheme(false) { RecorderControl(StudioState(phase, level = .5f, durationMs = 5000, paused = paused), true, {}, {}, {}, {}, {}, {}) }
    }

    private val stopWord get() = c.getString(R.string.bar_mic_action_stop)
    private fun label() = compose.onNodeWithTag("stop-label", useUnmergedTree = true)

    @Test fun `a Stop label is visible under the orb while recording`() {
        control(StudioPhase.RECORDING)
        label().assertIsDisplayed().assertTextEquals(stopWord)
        val orb = compose.onNodeWithTag("stop-button").fetchSemanticsNode().boundsInRoot
        val text = label().fetchSemanticsNode().boundsInRoot
        assertTrue("the label sits under the orb: $text vs $orb", text.top >= orb.bottom - 1f)
        assertTrue("the label sits within one gap of the orb: $text vs $orb", text.top - orb.bottom < 48f * c.resources.displayMetrics.density)
        assertEquals("the label is centred under the orb", orb.center.x, text.center.x, 1f)
    }

    @Test fun `the label shows while paused`() {
        control(StudioPhase.RECORDING, paused = true)
        label().assertIsDisplayed()
    }

    private fun room() = compose.onNodeWithTag("stop-label-room", useUnmergedTree = true)

    private fun colours(node: SemanticsNodeInteraction): Set<Int> {
        val image = node.captureToImage().asAndroidBitmap()
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        return pixels.toSet()
    }

    @Test fun `idle and working draw no Stop label and leave an empty room`() {
        val phase = androidx.compose.runtime.mutableStateOf(StudioPhase.RECORDING)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(phase.value, level = .5f), true, {}, {}, {}, {}, {}, {}) } }
        compose.waitForIdle()
        // Control: while recording the label area holds the drawn word, so the picture can tell a drawn label from an empty room.
        room().assertDoesNotExist()
        assertTrue("the shown label draws more than one colour", colours(label()).size > 1)
        listOf(StudioPhase.IDLE, StudioPhase.PROCESSING).forEach { next ->
            compose.runOnIdle { phase.value = next }
            compose.waitForIdle()
            label().assertDoesNotExist()
            room().assertExists()
            assertEquals("the room under the orb in $next draws only background", 1, colours(room()).size)
        }
    }

    @Test fun `a screen reader hears Stop once`() {
        control(StudioPhase.RECORDING)
        // The merged tree is what TalkBack walks: the label adds no text node, and the orb still names the action.
        compose.onAllNodesWithText(stopWord).assertCountEquals(0)
        compose.onNodeWithTag("stop-button").assertContentDescriptionEquals(c.getString(R.string.l10n_st_orb_stop))
    }

    @Test fun `the orb sits in the same place idle recording and working`() = assertOrbStaysPut(1f)
    @Test fun `the orb sits in the same place at font scale 2`() = assertOrbStaysPut(2f)

    private fun assertOrbStaysPut(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val phase = androidx.compose.runtime.mutableStateOf(StudioPhase.IDLE)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(phase.value, level = .5f), true, {}, {}, {}, {}, {}, {}) } }
        compose.waitForIdle()
        val idle = compose.onNodeWithTag("record-button").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { phase.value = StudioPhase.RECORDING }
        compose.waitForIdle()
        val recording = compose.onNodeWithTag("stop-button").fetchSemanticsNode().boundsInRoot
        assertEquals("the orb moved from idle to recording", idle, recording)
        compose.runOnIdle { phase.value = StudioPhase.PROCESSING }
        compose.waitForIdle()
        val working = compose.onNodeWithTag("working-orb").fetchSemanticsNode().boundsInRoot
        assertEquals("the orb moved from recording to working", recording, working)
    }

    @Test fun `the row under the orb keeps its place when the label comes and goes`() {
        val phase = androidx.compose.runtime.mutableStateOf(StudioPhase.RECORDING)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(phase.value, level = .5f), true, {}, {}, {}, {}, {}, {}) } }
        compose.waitForIdle()
        val discard = compose.onNodeWithText(c.getString(R.string.l10n_st_discard_recording)).fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle { phase.value = StudioPhase.PROCESSING }
        compose.waitForIdle()
        val cancel = compose.onNodeWithText(c.getString(R.string.l10n_st_stop_transcription)).fetchSemanticsNode().boundsInRoot.top
        assertEquals("the action under the orb jumped when the label went", discard, cancel, 0.5f)
    }

    @Test fun `the bar discard dialog shows the shared body`() {
        // The bottom bar's dialog.
        compose.setContent { BabbleFlowApp(c, repository = history, studioController = studio) }
        compose.onNodeWithTag("quick-record-button").performTouchInput { down(center); advanceEventTime(100); up() }
        compose.onNodeWithTag("bar-discard").performClick()
        compose.onNodeWithText(c.getString(R.string.l10n_st_discard_body)).assertIsDisplayed()
        compose.onNodeWithText("Keep recording").performClick()
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun `the Recorder discard dialog shows the shared body`() {
        compose.setContent { BabbleFlowApp(c, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("record-button").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("record-button").performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        label().assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.l10n_st_discard_recording)).performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.l10n_st_discard_body)).assertIsDisplayed()
        assertEquals("The current recording will be removed. Choose Stop to keep its audio and words instead.", c.getString(R.string.l10n_st_discard_body))
        compose.onNodeWithText(c.getString(R.string.l10n_st_keep_recording)).performClick()
        compose.runOnIdle { studio.cancel() }
    }
}
