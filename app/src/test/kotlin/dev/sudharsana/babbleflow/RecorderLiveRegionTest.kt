package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityRecord
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.ComposeView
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
import org.junit.Assert.assertTrue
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
 *
 * Some tests record the accessibility events Compose sends and check that the node named as the source of a content change is the live region:
 * a screen reader takes the live region from the source of the event, so a flag on a node that is never a source would stay silent.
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

    /** Content change events Compose sent to its parent view: (change types, semantics id of the source). */
    private class EventLog(c: Context) : FrameLayout(c) {
        val events = mutableListOf<Pair<Int, Int>>()
        override fun requestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                // The source id is hidden API; its high half is the virtual view id, which Compose sets to the semantics node id.
                val source = AccessibilityRecord::class.java.getDeclaredMethod("getSourceNodeId").apply { isAccessible = true }.invoke(event) as Long
                events += event.contentChangeTypes to (source shr 32).toInt()
            }
            return false
        }
    }

    private fun EventLog.from(id: Int, type: Int? = null) = events.count { it.second == id && (type == null || it.first and type != 0) }

    /** Shows [content] under a view that records accessibility events, with accessibility turned on as a touch exploring reader would. */
    private fun showRecorded(content: @androidx.compose.runtime.Composable () -> Unit): EventLog {
        val am = compose.activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(am).setEnabled(true); shadowOf(am).setTouchExplorationEnabled(true)
        val log = EventLog(compose.activity)
        compose.runOnUiThread {
            val view = ComposeView(compose.activity)
            view.setContent { BabbleFlowTheme(false) { Column { content() } } }
            log.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            compose.activity.setContentView(log)
            // Compose only sends events once accessibility is on; the test hook says so without a real service.
            val delegate = view.getChildAt(0).javaClass.getDeclaredField("composeAccessibilityDelegate").apply { isAccessible = true }.get(view.getChildAt(0))
            delegate.javaClass.methods.first { it.name.startsWith("setAccessibilityForceEnabledForTesting") }.invoke(delegate, true)
        }
        return log
    }

    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun node(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().single()
    private fun liveRegion(tag: String) = node(tag).config.getOrNull(SemanticsProperties.LiveRegion)
    private fun spoken(tag: String) = node(tag).config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()

    @Test fun `the Recorder headline is a polite live region that speaks the phase before and after recording starts`() {
        compose.setContent { BabbleFlowApp(compose.activity, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("studio-headline").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
        assertEquals("Ready to record.", spoken("studio-headline"))
        compose.runOnUiThread { studio.start() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING && compose.onAllNodesWithTag("studio-headline").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
        assertEquals(studioHeadline(compose.activity, studio.state.value, true), spoken("studio-headline"))
        // The words stay on the screen and in the tree for everyone else; the reader gets the one live node and skips the visible copy.
        val words = compose.onNodeWithTag("studio-headline", useUnmergedTree = true).onChildren().onFirst()
        words.assertTextEquals(spoken("studio-headline")!!)
        assertTrue("the visible words are hidden from the reader", words.fetchSemanticsNode().config.contains(SemanticsProperties.HideFromAccessibility))
    }

    @Test fun `the headline speaks the phase and never the step counter`() {
        val c = compose.activity
        val transcribing = StudioState(phase = StudioPhase.PROCESSING, chunk = 2, chunks = 5)
        assertEquals("Transcribing 2 of 5", studioHeadline(c, transcribing, true))
        assertEquals("Transcribing…", studioAnnouncement(c, transcribing, true))
        val polishing = StudioState(phase = StudioPhase.PROCESSING, stage = StudioStage.CLEANING, section = 3, sections = 4)
        assertEquals("Polishing 3 of 4", studioHeadline(c, polishing, true))
        assertEquals("Polishing…", studioAnnouncement(c, polishing, true))
        // Pause and failure are phase changes and still differ.
        assertEquals("Paused.", studioAnnouncement(c, StudioState(phase = StudioPhase.RECORDING, paused = true), true))
        assertEquals(studioHeadline(c, StudioState(phase = StudioPhase.ERROR), true), studioAnnouncement(c, StudioState(phase = StudioPhase.ERROR), true))
    }

    @Test fun `a Recorder error is announced as one polite message and it is the source of its change event`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.RECORDING))
        val log = showRecorded { RecorderControl(state, true, {}, {}, {}, {}, {}, {}) }
        settle()
        compose.runOnUiThread { state = StudioState(phase = StudioPhase.ERROR, message = "Could not reach the speech server.") }
        settle()
        assertEquals(LiveRegionMode.Polite, liveRegion("error-message"))
        // Merged, so the reader announces the words of the message, not an unlabelled icon.
        compose.onNodeWithTag("error-message").assertTextContains("Could not reach the speech server.")
        assertTrue("the error line itself is named as the source of a change", log.from(node("error-message").id) > 0)
    }

    @Test fun `the plain message line under the controls is a polite live region and the source of its change event`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.READY))
        val log = showRecorded { RecorderControl(state, true, {}, {}, {}, {}, {}, {}) }
        settle()
        compose.runOnUiThread { state = StudioState(phase = StudioPhase.READY, message = "Copied.") }
        settle()
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-message"))
        assertTrue("the message line itself is named as the source of a change", log.from(node("studio-message").id) > 0)
    }

    @Test fun `Home headline is one polite live region that changes in place and speaks once`() {
        var ui by mutableStateOf(HomeUiState(speech = "Whisper Base", language = "English"))
        val log = showRecorded { HomeContent(ui) }
        settle()
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))
        assertEquals("Ready to listen.", spoken("home-headline"))
        val id = node("home-headline").id
        log.events.clear()

        compose.runOnUiThread { ui = ui.copy(studio = StudioState(phase = StudioPhase.RECORDING)) }
        settle()
        // The same node, still the only one with that tag (the fading line is hidden from the reader), now saying the new line.
        assertEquals(id, node("home-headline").id)
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))
        assertEquals("Listening…", spoken("home-headline"))
        // Every visible line under it, including the one still fading out, is hidden from the reader, so none is read twice.
        val lines = compose.onAllNodesWithText("Listening…", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("the line is in the tree", lines.isNotEmpty())
        assertTrue( lines.all { it.config.contains(SemanticsProperties.HideFromAccessibility) })
        assertEquals("the live region is the source of exactly one description change", 1, log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION))
    }

    @Test fun `Home does not read out each step of a long take`() {
        var ui by mutableStateOf(HomeUiState(speech = "Whisper Base", language = "English", studio = StudioState(phase = StudioPhase.PROCESSING, chunk = 1, chunks = 4)))
        val log = showRecorded { HomeContent(ui) }
        settle()
        assertEquals("Transcribing…", spoken("home-headline"))
        compose.onNodeWithText("Transcribing 1 of 4", useUnmergedTree = true).assertExists()
        val id = node("home-headline").id
        log.events.clear()
        compose.runOnUiThread { ui = ui.copy(studio = ui.studio.copy(chunk = 2)) }
        settle()
        compose.onNodeWithText("Transcribing 2 of 4", useUnmergedTree = true).assertExists()
        assertEquals("the words on screen moved on", "Transcribing…", spoken("home-headline"))
        assertEquals("no description change, so nothing is spoken", 0, log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION))
    }
}
