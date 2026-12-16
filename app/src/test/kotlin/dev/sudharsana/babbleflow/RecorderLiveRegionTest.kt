package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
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
import org.junit.Assert.assertFalse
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
 * The headline has two readings that must stay apart: touching the visible words reads them in full, step counter included, and a change of phase
 * (start, pause, fail) is announced once as the phase alone. A tick of the step counter is announced by nothing.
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
        lateinit var composeView: View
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
            log.composeView = view.getChildAt(0)
            // Compose only sends events once accessibility is on; the test hook says so without a real service.
            val delegate = view.getChildAt(0).javaClass.getDeclaredField("composeAccessibilityDelegate").apply { isAccessible = true }.get(view.getChildAt(0))
            delegate.javaClass.methods.first { it.name.startsWith("setAccessibilityForceEnabledForTesting") }.invoke(delegate, true)
        }
        return log
    }

    private fun hasTag(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun node(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().single()
    private fun liveRegion(tag: String) = node(tag).config.getOrNull(SemanticsProperties.LiveRegion)
    private fun spoken(tag: String) = node(tag).config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()

    /** The node as a screen reader is handed it: what the platform provider builds from the semantics node with this id. */
    private fun EventLog.info(id: Int): AccessibilityNodeInfo = composeView.accessibilityNodeProvider.createAccessibilityNodeInfo(id)!!

    /** The id of the one visible node showing exactly [text], hidden or not. */
    private fun textNodeId(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().single().id

    /** Lets a screen reader's batch of change events flush. A check that nothing was sent can only run after the time a send would take. */
    private fun flushEvents() {
        compose.mainClock.advanceTimeBy(1_000)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    /**
     * A tick changes nothing the live box says: it gets no description or text change. Compose also sends every ancestor a bare "something below changed" (subtree)
     * event when a child is laid out again, with the same words as before; that is not a change of what the box says.
     */
    private fun assertNoAnnouncement(log: EventLog, liveId: Int) {
        val said = AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION or AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        assertEquals("a counter tick sends the live box no description or text change", 0, log.from(liveId, said))
        assertTrue("whatever else it sends the live box is only a subtree event", log.events.filter { it.second == liveId }.all { it.first == AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE })
    }

    @Test fun `the Recorder headline is a polite live region that speaks the phase before and after recording starts`() {
        compose.setContent { BabbleFlowApp(compose.activity, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { hasTag("studio-headline") }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
        assertEquals("Ready to record.", spoken("studio-headline"))
        compose.runOnUiThread { studio.start() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING && hasTag("studio-headline") }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-headline"))
        assertEquals(studioAnnouncement(compose.activity, studio.state.value, true), spoken("studio-headline"))
        // The visible words stay in the tree for everyone: not hidden, and not a live region themselves.
        val words = compose.onNodeWithTag("studio-headline", useUnmergedTree = true).onChildren().onFirst()
        words.assertTextEquals(studioHeadline(compose.activity, studio.state.value, true))
        assertFalse("the visible words are in the reader's tree", words.fetchSemanticsNode().config.contains(SemanticsProperties.HideFromAccessibility))
        assertEquals("the visible words are not a live region", null, words.fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test fun `the headline announces the phase and never the step counter`() {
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

    @Test fun `touching the Recorder headline reads the full words with the step counter and the live box is not a second stop`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.PROCESSING, chunk = 2, chunks = 5))
        val log = showRecorded { StudioHeadline(state, true) }
        compose.waitUntilIdling { hasTag("studio-headline") }
        val box = log.info(node("studio-headline").id)
        val words = log.info(textNodeId("Transcribing 2 of 5"))
        // What a reader lands on and speaks when the person touches the headline: the full line.
        assertEquals("Transcribing 2 of 5", words.text.toString())
        assertTrue("the words are a stop", words.isScreenReaderFocusable)
        assertFalse("the words are not hidden from the reader", compose.onAllNodesWithText("Transcribing 2 of 5", useUnmergedTree = true).fetchSemanticsNodes().single().config.contains(SemanticsProperties.HideFromAccessibility))
        // The live box says the phase alone, and swiping does not stop on it: that would read the same words twice in a row.
        assertEquals("Transcribing…", box.contentDescription.toString())
        assertFalse("the live box is not a second stop", box.isScreenReaderFocusable)
    }

    @Test fun `a Recorder state change is announced once and a step counter tick announces nothing`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.READY))
        val log = showRecorded { StudioHeadline(state, true) }
        compose.waitUntilIdling { hasTag("studio-headline") }
        val id = node("studio-headline").id
        fun change(next: StudioState, spoken: String) {
            log.events.clear()
            compose.runOnUiThread { state = next }
            compose.waitUntilIdling { spoken("studio-headline") == spoken && log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION) > 0 }
            assertEquals("$spoken: the live box is the source of exactly one description change", 1, log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION))
        }
        change(StudioState(phase = StudioPhase.RECORDING), "Listening…")
        change(StudioState(phase = StudioPhase.RECORDING, paused = true), "Paused.")
        change(StudioState(phase = StudioPhase.PROCESSING, chunk = 1, chunks = 5), "Transcribing…")
        change(StudioState(phase = StudioPhase.ERROR), studioAnnouncement(compose.activity, StudioState(phase = StudioPhase.ERROR), true))

        change(StudioState(phase = StudioPhase.PROCESSING, chunk = 1, chunks = 5), "Transcribing…")
        log.events.clear()
        compose.runOnUiThread { state = state.copy(chunk = 2) }
        compose.waitUntilIdling { compose.onAllNodesWithText("Transcribing 2 of 5", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The zero events check needs the accessibility event batch to flush, so this one waits a fixed time.
        flushEvents()
        assertEquals("the words on screen moved on", "Transcribing 2 of 5", log.info(textNodeId("Transcribing 2 of 5")).text.toString())
        assertEquals("the phase did not change", "Transcribing…", spoken("studio-headline"))
        assertNoAnnouncement(log, id)
    }

    @Test fun `a Recorder error is announced as one polite message and it is the source of its change event`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.RECORDING))
        val log = showRecorded { RecorderControl(state, true, {}, {}, {}, {}, {}, {}) }
        compose.waitUntilIdling { hasTag("stop-button") }
        compose.runOnUiThread { state = StudioState(phase = StudioPhase.ERROR, message = "Could not reach the speech server.") }
        compose.waitUntilIdling { hasTag("error-message") && log.from(node("error-message").id) > 0 }
        assertEquals(LiveRegionMode.Polite, liveRegion("error-message"))
        // Merged, so the reader announces the words of the message, not an unlabelled icon.
        compose.onNodeWithTag("error-message").assertTextContains("Could not reach the speech server.")
        assertTrue("the error line itself is named as the source of a change", log.from(node("error-message").id) > 0)
    }

    @Test fun `the plain message line under the controls is a polite live region and the source of its change event`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.READY))
        val log = showRecorded { RecorderControl(state, true, {}, {}, {}, {}, {}, {}) }
        compose.waitUntilIdling { compose.onAllNodesWithText("0:00", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnUiThread { state = StudioState(phase = StudioPhase.READY, message = "Copied.") }
        compose.waitUntilIdling { hasTag("studio-message") && log.from(node("studio-message").id) > 0 }
        assertEquals(LiveRegionMode.Polite, liveRegion("studio-message"))
        assertTrue("the message line itself is named as the source of a change", log.from(node("studio-message").id) > 0)
    }

    @Test fun `Home headline is one polite live region that changes in place and announces once`() {
        var ui by mutableStateOf(HomeUiState(speech = "Whisper Base", language = "English"))
        val log = showRecorded { HomeContent(ui) }
        compose.waitUntilIdling { hasTag("home-headline") }
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))
        assertEquals("Ready to listen.", spoken("home-headline"))
        val id = node("home-headline").id
        log.events.clear()

        compose.runOnUiThread { ui = ui.copy(studio = StudioState(phase = StudioPhase.RECORDING)) }
        compose.waitUntilIdling { spoken("home-headline") == "Listening…" && log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION) > 0 }
        // The same node, still the only one with that tag, now saying the new line.
        assertEquals(id, node("home-headline").id)
        assertEquals(LiveRegionMode.Polite, liveRegion("home-headline"))
        assertEquals("the live region is the source of exactly one description change", 1, log.from(id, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION))
        // Once the fade is done the line under it is the only one in the tree, in the reader's hands and not a live region.
        compose.waitUntilIdling { compose.onAllNodesWithText("Ready to listen.", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        val line = compose.onAllNodesWithText("Listening…", useUnmergedTree = true).fetchSemanticsNodes().single()
        assertFalse(line.config.contains(SemanticsProperties.HideFromAccessibility))
        assertEquals(null, line.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test fun `Home reads the full headline with the step counter on touch and announces no tick`() {
        var ui by mutableStateOf(HomeUiState(speech = "Whisper Base", language = "English", studio = StudioState(phase = StudioPhase.PROCESSING, chunk = 1, chunks = 4)))
        val log = showRecorded { HomeContent(ui) }
        compose.waitUntilIdling { hasTag("home-headline") && compose.onAllNodesWithText("Transcribing 1 of 4", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Transcribing…", spoken("home-headline"))
        val id = node("home-headline").id
        // Touching the headline: the plain words with the counter, a stop; the live box around them is not.
        val first = log.info(textNodeId("Transcribing 1 of 4"))
        assertEquals("Transcribing 1 of 4", first.text.toString())
        assertTrue("the words are a stop", first.isScreenReaderFocusable)
        assertFalse("the live box is not a second stop", log.info(id).isScreenReaderFocusable)
        log.events.clear()
        // Step the clock a frame at a time through the fade, so the old line can be looked at while it is still in the tree: it must be hidden from the reader, so only the new line is ever read.
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { ui = ui.copy(studio = ui.studio.copy(chunk = 2)) }
        fun oldLine() = compose.onAllNodesWithText("Transcribing 1 of 4", useUnmergedTree = true).fetchSemanticsNodes()
        fun newLine() = compose.onAllNodesWithText("Transcribing 2 of 4", useUnmergedTree = true).fetchSemanticsNodes()
        fun frameUntil(what: String, done: () -> Boolean) {
            var frames = 0
            while (!done()) {
                assertTrue("never reached: $what", frames++ < 40)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                compose.mainClock.advanceTimeByFrame()
            }
        }
        frameUntil("the new line is on screen") { newLine().isNotEmpty() }
        frameUntil("the old line is still fading out and is hidden from the reader") { oldLine().let { it.isNotEmpty() && it.all { n -> n.config.contains(SemanticsProperties.HideFromAccessibility) } } }
        assertTrue("the new line is a stop for the reader", newLine().none { it.config.contains(SemanticsProperties.HideFromAccessibility) })
        compose.mainClock.autoAdvance = true
        compose.waitUntilIdling { compose.onAllNodesWithText("Transcribing 2 of 4", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithText("Transcribing 1 of 4", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        // The zero events check needs the accessibility event batch to flush, so this one waits a fixed time.
        flushEvents()
        assertEquals("the words moved on and are read in full", "Transcribing 2 of 4", log.info(textNodeId("Transcribing 2 of 4")).text.toString())
        assertEquals("the phase did not change", "Transcribing…", spoken("home-headline"))
        assertNoAnnouncement(log, id)
    }
}
