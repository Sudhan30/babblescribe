package dev.sudharsana.babbleflow

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The floating mic ends its own take when the screen turns off, through the pill's stop (the audio is processed, never cancelled), and never touches
 * a take another surface owns. A result that arrives on a locked phone is neither pasted nor put on the clipboard. A saved take has its words in Notes.
 * An unsaved one stays in the recorder, still waiting to be copied, and is copied when the phone is unlocked (or when the app is opened). The same
 * holds while the screen is off and the keyguard has not engaged yet (a lock delay, or no lock screen at all).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayScreenOffTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private val words = "Meet me at noon"
    /** Closed, it holds the speech processor, so a test can change the phone's state between the stop and the result. */
    private var gate = CountDownLatch(0)

    /** A microphone whose Stop hands the audio back at once, like the real capture, so a stop runs the whole take to a result. */
    private val mic = object : StudioAudioSource {
        var stops = 0
        var cancels = 0
        private var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete }
        override fun stop() { stops++; complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() { cancels++ }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-screen-off-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> gate.await(10, TimeUnit.SECONDS); StudioText(words) },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        clipboard().setPrimaryClip(ClipData.newPlainText("before", SENTINEL))
        locked(false); interactive(true)
    }
    @After fun cleanup() { gate.countDown(); service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun clipboard() = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private fun clipText() = clipboard().primaryClip?.getItemAt(0)?.text?.toString()
    private fun locked(value: Boolean) = shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(value)
    private fun interactive(value: Boolean) = shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(value)
    /** What the phone does: the screen stops being interactive, then the broadcast goes out. The keyguard is not touched: it may engage later or never. */
    private fun screenOff() { interactive(false); app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idleFor(50) }
    /** The pill's Stop, with the screen on. */
    private fun stopViaPill() {
        DictationOverlayService::class.java.getDeclaredMethod("stopAndTranscribe").apply { isAccessible = true }.invoke(service); idleFor(50)
    }
    private fun until(what: String, done: () -> Boolean) {
        var waited = 0
        while (!done() && waited < 300) { idleFor(50); Thread.sleep(20); waited++ }
        assertTrue("$what: ${controller.state.value.phase}", done())
    }

    /** A focused, editable field the take began in, so a delivery has somewhere to paste. */
    private fun focusedField(): AccessibilityNodeInfo {
        val info = AccessibilityNodeInfo.obtain()
        info.text = "abc"; info.setTextSelection(3, 3); info.isFocused = true; info.isEditable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        field("recordingTarget").set(service, info); field("focusProvider").set(service, { info })
        return info
    }
    private fun pastes(info: AccessibilityNodeInfo) = shadowOf(info).performedActions.count { it == AccessibilityNodeInfo.ACTION_PASTE }

    private fun userPresent() { app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT)); idleFor(50) }
    private fun startOverlayTake() { controller.start(copyOnReady = true, fromOverlay = true); idleFor(50) }

    @Test fun `the screen turning off ends a floating mic take through stop and never cancels it`() {
        startOverlayTake()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        screenOff()
        assertEquals(1, mic.stops); assertEquals(0, mic.cancels)
        until("the take is processed to a result") { controller.state.value.phase == StudioPhase.READY }
        assertEquals(words, controller.state.value.text?.text)
    }

    @Test fun `the screen turning off leaves a take from another source alone`() {
        // The meeting goes last: ending one saves its audio on its own schedule, so it cannot be cleaned up before the next take.
        listOf("studio", "keyboard", "meeting").forEach { source ->
            controller.start(source = source); idleFor(50)
            assertEquals(source, StudioPhase.RECORDING, controller.state.value.phase)
            val stops = mic.stops; val cancels = mic.cancels
            screenOff()
            assertEquals("$source stops", stops, mic.stops); assertEquals("$source cancels", cancels, mic.cancels)
            assertEquals(source, StudioPhase.RECORDING, controller.state.value.phase)
            controller.cancel(); idleFor(50)
        }
    }

    @Test fun `the screen turning off with nothing recording does nothing`() {
        screenOff()
        assertEquals(0, mic.stops); assertEquals(0, mic.cancels)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `a result that arrives on a locked phone is neither pasted nor copied, and is saved as a note`() {
        val info = focusedField()
        startOverlayTake()
        locked(true)
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY && controller.state.value.entryId != null }
        idleFor(100)
        assertEquals("nothing was put on the clipboard", SENTINEL, clipText())
        assertEquals("nothing was pasted", 0, pastes(info))
        val s = controller.state.value
        assertNotNull("the words are in Notes", s.entryId)
        assertFalse("nothing is left to copy: the app must not put old words on the clipboard when it is opened", s.copyPending)
        assertNull(controller.consumeClipboardText())
        userPresent()
        assertEquals("unlocking copies nothing for a saved take", SENTINEL, clipText())
    }

    @Test fun `a private result on a locked phone is held for the person, and reaches them once the app opens unlocked`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        assertEquals(SENTINEL, clipText()); assertEquals(0, pastes(info))
        val s = controller.state.value
        assertNull("a private take is not saved", s.entryId)
        assertTrue(s.takePrivate); assertTrue(s.copyPending)
        // The app, opened unlocked, takes the words exactly like this (BabbleFlowApp).
        assertEquals(words, controller.consumeClipboardText())
        assertFalse(controller.state.value.copyPending)
    }

    @Test fun `the next floating mic tap opens the app instead of replacing words that were held back`() {
        focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        locked(false)
        shadowOf(app).clearNextStartedActivities()
        DictationOverlayService::class.java.getDeclaredMethod("startRecording").apply { isAccessible = true }.invoke(service)
        idleFor(50)
        assertEquals("the held words are still there", StudioPhase.READY, controller.state.value.phase)
        assertEquals(words, controller.state.value.text?.text)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
    }

    @Test fun `a result that arrives with the screen off before the keyguard locks is neither pasted nor copied, and is saved as a note`() {
        val info = focusedField()
        startOverlayTake()
        screenOff()   // the keyguard stays unlocked: a lock delay, or no lock screen
        until("the result") { controller.state.value.phase == StudioPhase.READY && controller.state.value.entryId != null }
        idleFor(100)
        assertEquals("nothing was put on the clipboard", SENTINEL, clipText())
        assertEquals("nothing was pasted", 0, pastes(info))
        val s = controller.state.value
        assertNotNull("the words are in Notes", s.entryId)
        assertFalse("nothing is left to copy: the app must not put old words on the clipboard when it is opened", s.copyPending)
        assertNull(controller.consumeClipboardText())
        userPresent()
        assertEquals("unlocking copies nothing for a saved take", SENTINEL, clipText())
    }

    @Test fun `a private result with the screen off before the keyguard locks is held, and reaches the person once the app opens`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        assertEquals(SENTINEL, clipText()); assertEquals(0, pastes(info))
        val s = controller.state.value
        assertNull(s.entryId); assertTrue(s.copyPending); assertTrue(s.heldOverlayResult)
        assertEquals(words, controller.consumeClipboardText())
    }

    /** Screen off ends the take, the person presses power to look while it processes: the screen is on again but the keyguard is up. */
    private fun lockedThenScreenOnAgainWhileProcessing(info: AccessibilityNodeInfo) {
        gate = CountDownLatch(1)
        startOverlayTake()
        locked(true)
        screenOff()
        interactive(true)
        gate.countDown()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        assertEquals(SENTINEL, clipText()); assertEquals(0, pastes(info))
    }

    @Test fun `a private result that arrives with the screen on again but the keyguard still up is held, not pasted or copied`() {
        val info = focusedField()
        controller.privateSession(true)
        lockedThenScreenOnAgainWhileProcessing(info)
        val s = controller.state.value
        assertTrue(s.copyPending); assertTrue(s.heldOverlayResult)
    }

    @Test fun `a saved result that arrives with the screen on again but the keyguard still up is not pasted or copied`() {
        val info = focusedField()
        lockedThenScreenOnAgainWhileProcessing(info)
        assertNotNull(controller.state.value.entryId)
        assertFalse(controller.state.value.copyPending)
    }

    @Test fun `unlocking copies held private words to the sensitive clipboard once, and not before`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        userPresent()   // still locked: nothing happens
        assertEquals(SENTINEL, clipText()); assertTrue(controller.state.value.copyPending)
        locked(false); interactive(true)
        userPresent()
        assertEquals(words, clipText())
        assertEquals("never pasted into the old field", 0, pastes(info))
        assertFalse(controller.state.value.copyPending)
        assertNull("the app has nothing left to copy", controller.consumeClipboardText())
        val sensitive = clipboard().primaryClip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE")
        assertEquals("marked sensitive", true, sensitive)
    }

    @Test fun `unlocking with the app on screen leaves the copy to the app`() {
        focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        screenOff()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        idleFor(100)
        locked(false); interactive(true)
        val screen = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        AppVisibility.visible(screen, true)
        try { userPresent() } finally { AppVisibility.visible(screen, false) }
        assertEquals(SENTINEL, clipText()); assertTrue(controller.state.value.copyPending)
    }

    @Test fun `a command result that arrives on a locked phone is not written anywhere, and is copied once the phone is unlocked`() {
        org.junit.Assume.assumeTrue(Distribution.allowPlainHttp)
        val server = MockWebServer().apply { enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Shorter"}}],"text":"Shorter"}""")); start() }
        try {
            val info = focusedField()
            val base = server.url("/v1").toString()
            val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
            val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
            field("sessionProviders").set(service, ctor.newInstance(
                CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, base, "m", allowHttp = true, allowNoKey = true), "", true, null, null, null))
            locked(true)
            DictationOverlayService::class.java.getDeclaredMethod("handleVoiceCommand", String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(service, "make it shorter", words, false)
            assertTrue("the command was sent", server.takeRequest(10, TimeUnit.SECONDS) != null)
            var waited = 0
            while (waited < 60) { idleFor(50); Thread.sleep(20); waited++ }
            assertEquals("nothing was put on the clipboard", SENTINEL, clipText())
            assertEquals("nothing was pasted", 0, pastes(info))
            locked(false)
            userPresent()
            assertEquals("Shorter", clipText())
            assertEquals(0, pastes(info))
        } finally { server.shutdown() }
    }

    @Test fun `an unlocked phone delivers as before, by paste and the sensitive clipboard`() {
        val info = focusedField()
        startOverlayTake()
        stopViaPill()
        until("the result is pasted") { pastes(info) > 0 }
        assertEquals("the paste reads the clipboard", words, clipText())
        assertFalse("the app has nothing left to copy", controller.state.value.copyPending)
    }

    @Test fun `an unlocked phone with no field to paste into falls back to the clipboard`() {
        startOverlayTake()
        stopViaPill()
        until("the clipboard fallback") { clipText() == words }
        assertFalse(controller.state.value.copyPending)
    }

    private companion object { const val SENTINEL = "clipboard before the take" }
}
