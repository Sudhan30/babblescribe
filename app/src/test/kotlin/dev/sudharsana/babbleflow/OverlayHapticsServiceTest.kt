package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import javax.crypto.KeyGenerator

/**
 * The floating mic gives the voice keyboard's three cues on its own view, so the phone's touch feedback setting decides: a firm tick when its own take
 * starts recording, a soft confirm when its words were typed into the field, a double knock when its own error shows. Each fires once for one event, never
 * again for a state the collector sees twice, and never for a take from another surface. A cue is counted by a sentinel: the shadow keeps only the last
 * constant, so the test performs a different one on the same view and checks that nothing replaced it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayHapticsServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private var words = "Meet me at noon"
    private var gate = CountDownLatch(0)
    private var failing = false

    private val mic = object : StudioAudioSource {
        private var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete }
        override fun stop() { complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    /** [keyboardOpen] reports a keyboard open in another app before the connection's first emission, so the bubble is wanted and only the silent first emission holds a cue back. */
    private fun connect(keyboardOpen: Boolean = false) = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
        if (keyboardOpen) shadowOf(it).setWindows(listOf(
            AccessibilityWindowInfo.obtain().apply { shadowOf(this).setType(AccessibilityWindowInfo.TYPE_APPLICATION) },
            AccessibilityWindowInfo.obtain().apply { shadowOf(this).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD) }))
        DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-haptics-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ ->
            gate.await(10, TimeUnit.SECONDS)
            if (failing) throw SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection to your server")
            StudioText(words)
        }, { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = connect()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
    }
    private val screens = mutableListOf<Activity>()
    private fun front() = Robolectric.buildActivity(Activity::class.java).setup().get().also { screens += it }
    @After fun cleanup() { screens.forEach { AppVisibility.visible(it, false) }; gate.countDown(); service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun view() = DictationOverlayService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }.get(service) as FrameLayout
    private fun wantsOverlay() = DictationOverlayService::class.java.getDeclaredMethod("wantsOverlay").apply { isAccessible = true }.invoke(service) as Boolean
    private fun last() = shadowOf(view()).lastHapticFeedbackPerformed()
    /** Puts the sentinel on the view: afterwards [last] is the sentinel unless a cue came in between. */
    private fun mark() { view().performHapticFeedback(SENTINEL); assertEquals(SENTINEL, last()) }
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!done() && System.nanoTime() < deadline) { idleFor(50); LockSupport.parkNanos(1_000_000) }
        assertTrue("$what: ${controller.state.value.phase}", done())
    }
    private fun focusedField(): AccessibilityNodeInfo {
        val info = AccessibilityNodeInfo.obtain()
        info.text = "abc"; info.setTextSelection(3, 3); info.isFocused = true; info.isEditable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        DictationOverlayService::class.java.getDeclaredField("recordingTarget").apply { isAccessible = true }.set(service, info)
        DictationOverlayService::class.java.getDeclaredField("focusProvider").apply { isAccessible = true }.set(service, { info })
        return info
    }
    private fun pastes(info: AccessibilityNodeInfo) = shadowOf(info).performedActions.count { it == AccessibilityNodeInfo.ACTION_PASTE }
    private fun startOverlayTake() { controller.start(copyOnReady = true, fromOverlay = true); idleFor(50) }
    /** A new state of the same phase: the collector sees the session again. */
    private fun emitAgain() { controller.setPrivateSessionForTest(true); idleFor(50); controller.setPrivateSessionForTest(false); idleFor(50) }

    @Test fun `its own take starting gives the listening tick once, and a state seen twice gives nothing more`() {
        startOverlayTake()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertEquals(HapticFeedbackConstants.GESTURE_START, last())
        mark(); emitAgain()
        assertEquals("the same recording seen again", SENTINEL, last())
    }

    @Test fun `its own words typed into the field give the soft confirm once`() {
        val info = focusedField()
        startOverlayTake(); mark()
        controller.stop(); until("the result") { controller.state.value.phase == StudioPhase.READY }
        until("the words are typed") { pastes(info) == 1 }
        assertEquals(HapticFeedbackConstants.CONFIRM, last())
        mark(); emitAgain()
        assertEquals("the same result seen again", SENTINEL, last())
        assertEquals(1, pastes(info))
    }

    @Test fun `words that could not be typed give no confirm`() {
        // No focused field: the words go to the clipboard and the pill says so. Nothing was typed, so nothing is confirmed.
        startOverlayTake(); mark()
        controller.stop(); until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        assertEquals(SENTINEL, last())
    }

    @Test fun `its own error showing gives the double knock once, and a state seen twice gives nothing more`() {
        failing = true
        startOverlayTake(); mark()
        controller.stop(); until("the error") { controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
        assertEquals(HapticFeedbackConstants.REJECT, last())
        mark(); emitAgain()
        assertEquals("the same error seen again", SENTINEL, last())
    }

    @Test fun `the bubble hidden and shown again with the next open keyboard does not repeat the error cue`() {
        failing = true
        startOverlayTake(); controller.stop(); until("the error") { controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
        assertEquals("the bubble is up with the error", View.VISIBLE, view().visibility)
        // BabbleScribe comes to the front: the bubble really hides. Then it leaves again and the bubble really comes back.
        val screen = front()
        AppVisibility.visible(screen, true); idleFor(1000)
        assertEquals("the bubble hid", View.INVISIBLE, view().visibility)
        mark()
        AppVisibility.visible(screen, false); idleFor(1000)
        assertEquals("the bubble came back", View.VISIBLE, view().visibility)
        assertEquals(SENTINEL, last())
    }

    @Test fun `an error that appears while BabbleScribe is in front gives no cue and none later when the bubble returns`() {
        failing = true; gate = CountDownLatch(1)
        startOverlayTake(); controller.stop(); until("processing") { controller.state.value.phase == StudioPhase.PROCESSING }
        idleFor(400)
        val screen = front()
        AppVisibility.visible(screen, true); idleFor(1000)
        assertEquals("the bubble hid", View.INVISIBLE, view().visibility)
        mark()
        gate.countDown()
        until("the error") { controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
        assertEquals("a hidden bubble does not buzz", SENTINEL, last())
        AppVisibility.visible(screen, false); idleFor(1000)
        assertEquals("the error is not buzzed when the bubble returns", SENTINEL, last())
    }

    @Test fun `a take that ends in a voice command gives the soft confirm once when the rewritten words are typed`() {
        assumeTrue(Distribution.allowPlainHttp)
        val server = MockWebServer().apply { enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Meet me at noon."}}]}""")); start() }
        try {
            app.appPrefs().edit().putBoolean("voice_commands_enabled", true).putString("command_trigger_phrase", "BabbleScribe Command").commit()
            words = "Meet me at noon BabbleScribe Command make it formal"
            val info = focusedField()
            val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
            val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
            DictationOverlayService::class.java.getDeclaredField("sessionProviders").apply { isAccessible = true }.set(service,
                ctor.newInstance(CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, server.url("/v1").toString(), "m", allowHttp = true, allowNoKey = true), "", true, null, null, null))
            startOverlayTake(); mark()
            controller.stop(); until("the result") { controller.state.value.phase == StudioPhase.READY }
            until("the rewritten words are typed") { pastes(info) == 1 }
            assertEquals(1, server.requestCount)
            assertEquals(HapticFeedbackConstants.CONFIRM, last())
            mark(); emitAgain()
            assertEquals("the same result seen again", SENTINEL, last())
        } finally { server.shutdown() }
    }

    @Test fun `an error that was already pending when the service connected, with a keyboard open, gives no cue`() {
        failing = true
        startOverlayTake(); controller.stop(); until("the error") { controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
        service.onDestroy()
        service = connect(keyboardOpen = true); idleFor(100)
        assertTrue("the bubble is wanted, so only the silent first emission holds the cue back", wantsOverlay())
        assertEquals("a fresh view has had no cue", -1, last())
    }

    @Test fun `a take of its own still recording when the service connected gives no listening tick`() {
        startOverlayTake()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        service.onDestroy()
        service = connect(keyboardOpen = true); idleFor(100)
        assertEquals("the take was already recording", -1, last())
    }

    @Test fun `an error that appears with the screen off gives no cue`() {
        failing = true; gate = CountDownLatch(1)
        startOverlayTake(); mark()
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idleFor(50)
        gate.countDown()
        until("the error") { controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
        assertEquals(SENTINEL, last())
    }

    @Test fun `a take from another surface gives no cue, whatever it does`() {
        failing = true
        listOf("keyboard", "studio").forEach { source ->
            controller.start(source = source); idleFor(50)
            mark(); emitAgain()
            controller.stop(); until("$source error") { controller.state.value.phase == StudioPhase.ERROR }
            idleFor(100)
            assertEquals("$source", SENTINEL, last())
            controller.dismissError(controller.state.value.sessionId); idleFor(50)
        }
        failing = false
        controller.start(source = "keyboard"); idleFor(50)
        controller.stop(); until("a keyboard result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        assertEquals("a keyboard result", SENTINEL, last())
    }

    private companion object { const val SENTINEL = HapticFeedbackConstants.KEYBOARD_TAP }
}
