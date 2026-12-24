package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The record button must not move when the route badge above it loads. The badge comes from a read on an IO thread, so the screen first draws without it:
 * before the fix the badge row appeared when the read landed and pushed the button down, and a tap aimed at the first frame (right after opening the
 * Recorder, or right after a take ends) missed. Each test holds the read behind a gate, measures the button, lets the read land and measures again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderButtonStaysPutTest {
    @get:org.junit.Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val savedRead = SpeechPreview.recorderRead
    private var gate = CountDownLatch(0)
    private var readDone = CountDownLatch(0)

    class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "stays-put-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
    }

    @After fun restore() { SpeechPreview.recorderRead = savedRead; gate.countDown(); RuntimeEnvironment.setFontScale(1f) }

    /** Holds every badge read until [release]. The read runs on the IO thread, so the gate blocks that thread and never the screen. */
    private fun hold(result: SpeechPreview? = SpeechPreview("en", true)) {
        gate = CountDownLatch(1); readDone = CountDownLatch(1)
        val mine = gate; val done = readDone
        SpeechPreview.recorderRead = { _, _, _ -> check(mine.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)) { "the badge read was never released" }; result.also { done.countDown() } }
    }
    private fun release() = gate.countDown()
    private fun button(): Rect = compose.onNodeWithTag("record-button").fetchSemanticsNode().boundsInRoot
    private fun badgeShown() = compose.onAllNodesWithTag("route-badge").fetchSemanticsNodes().isNotEmpty()
    private fun waitForBadge() = compose.waitUntilIdling { badgeShown() }

    private fun open() {
        compose.setContent { BabbleFlowApp(compose.activity, startScreen = "studio", repository = history, studioController = studio) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("record-button").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun assertStaysOnOpen() {
        hold(); open()
        val before = button()
        assertFalse("the badge must still be waiting for its read", badgeShown())
        release(); waitForBadge(); compose.waitForIdle()
        assertEquals("the record button moved when the route badge loaded", before, button())
    }

    private fun assertStaysAfterATake() {
        hold(); open()
        release(); waitForBadge()
        val loaded = button()
        compose.onNodeWithTag("record-button").performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        // The take ends; a new one is armed. The Recorder controls come back and the badge is read again, behind a new gate.
        hold()
        compose.runOnIdle { studio.cancel() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("record-button").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val before = button()
        assertFalse("the badge must still be waiting for its second read", badgeShown())
        release(); waitForBadge(); compose.waitForIdle()
        assertEquals("the record button moved when the badge came back after a take", before, button())
        assertEquals("the button must sit where it did the first time", loaded, button())
    }

    @Test fun `the button stays put when the badge loads on first open`() = assertStaysOnOpen()
    @Test fun `the button stays put when the badge comes back after a take`() = assertStaysAfterATake()
    @Test fun `the button stays put at font scale 2 on first open`() { RuntimeEnvironment.setFontScale(2f); assertStaysOnOpen() }
    @Test fun `the button stays put at font scale 2 after a take`() { RuntimeEnvironment.setFontScale(2f); assertStaysAfterATake() }
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `the button stays put in landscape on first open`() = assertStaysOnOpen()
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `the button stays put in landscape at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertStaysOnOpen() }

    @Test fun `the pending stand in is invisible to the screen reader`() {
        hold(); open()
        assertFalse(badgeShown())
        // The merged tree is what the screen reader walks: before the read lands nothing in it carries the route wording.
        compose.onAllNodesWithContentDescription("This recording goes to", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("On phone").assertCountEquals(0)
        release(); waitForBadge()
        compose.onNodeWithTag("route-badge").assertContentDescriptionContains("This recording goes to: On phone")
    }

    @Test fun `with no route the row is gone once loaded and the screen is the one it always was`() {
        hold(result = null); open()
        val waiting = button()
        // The shared start helper waits for this stand in to go before it taps (RecorderTaps.kt).
        compose.onNodeWithTag("route-badge-room").assertExists()
        release(); compose.waitUntilIdling { readDone.count == 0L }
        compose.waitForIdle()
        assertFalse(badgeShown())
        compose.onNodeWithTag("route-badge-room").assertDoesNotExist()
        // No badge row at all once the read says there is nothing to show: the same layout as before, so the button rises by the row it never had.
        assertTrue("a null read must not leave the reserved row behind", button().top < waiting.top)
    }

    /** At the widest text size no route's words are taller than another's, so the stand in for an unknown route is the height of any real one. */
    @Test fun `every route badge is as tall as the stand in at font scale 2`() {
        RuntimeEnvironment.setFontScale(2f)
        val shown = androidx.compose.runtime.mutableStateOf<SpeechPreview?>(null)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(), true, {}, {}, {}, {}, {}, {}, preview = shown.value, previewPending = shown.value == null) } }
        compose.waitForIdle()
        val pending = button().top
        PreviewRoute.values().forEach { route ->
            compose.runOnIdle { shown.value = SpeechPreview("en", route == PreviewRoute.PHONE, route) }
            compose.waitForIdle()
            assertEquals("route $route", pending, button().top, 0.5f)
        }
    }

    /** The stand in takes the badge's room but draws nothing: where the badge will be, the pending screen is the plain background. */
    @Test fun `the pending stand in draws nothing where the badge will be`() {
        val shown = androidx.compose.runtime.mutableStateOf<SpeechPreview?>(null)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(StudioState(), true, {}, {}, {}, {}, {}, {}, preview = shown.value, previewPending = shown.value == null) } }
        compose.waitForIdle()
        val pending = compose.onRoot().captureToImage().let { img -> IntArray(img.width * img.height).also { img.readPixels(it) } to img.width }
        compose.runOnIdle { shown.value = SpeechPreview("en", true) }
        compose.waitForIdle()
        val box = compose.onNodeWithTag("route-badge").fetchSemanticsNode().boundsInRoot
        val (px, width) = pending
        val background = px[box.top.toInt() * width + 1]
        var inked = 0
        for (y in box.top.toInt() until box.bottom.toInt()) for (x in box.left.toInt() until box.right.toInt()) if (px[y * width + x] != background) inked++
        assertEquals("the stand in drew $inked pixels where the badge goes", 0, inked)
        // The same box is filled once the badge is real, so the check can see ink.
        val real = compose.onRoot().captureToImage().let { img -> IntArray(img.width * img.height).also { img.readPixels(it) } }
        assertTrue("the real badge draws ink in its box", (box.top.toInt() until box.bottom.toInt()).any { y -> (box.left.toInt() until box.right.toInt()).any { x -> real[y * width + x] != background } })
    }
}
