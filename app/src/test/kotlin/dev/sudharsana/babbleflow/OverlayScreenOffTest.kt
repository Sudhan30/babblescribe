package dev.sudharsana.babbleflow

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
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
import java.util.concurrent.locks.LockSupport
import javax.crypto.KeyGenerator

/**
 * The floating mic ends its own take when the screen turns off, through the pill's stop (the audio is processed, never cancelled), and never touches
 * a take another surface owns. A result that arrives while the phone is unseen (the keyguard is up, or the screen is not interactive) is never pasted.
 * A saved take has its words in Notes: it is not copied and its pending copy is dropped. An unsaved one goes to the sensitive clipboard at once and its
 * pending copy is marked done. A phone that is seen delivers as before.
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
    /** Waits on a condition, letting work done on another thread reach the paused main looper, for as long as a starved machine needs. */
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (!done() && System.nanoTime() < deadline) { idleFor(50); LockSupport.parkNanos(1_000_000) }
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

    /** Runs a command against a writing connection that answers "Formal words", and turns the screen off before the answer is handled. */
    private fun commandAnsweredUnseen(dictated: String?): List<Placement> {
        org.junit.Assume.assumeTrue(Distribution.allowPlainHttp)
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"choices":[{"message":{"content":"Formal words"}}]}"""))
        server.start()
        try {
            val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
            val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
            val config = CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, server.url("/v1").toString(), "m", allowHttp = true, allowNoKey = true)
            field("sessionProviders").set(service, ctor.newInstance(config, "", true, null, null, null))
            val placed = mutableListOf<Placement>()
            val callback: (Placement) -> Unit = { placed += it }
            DictationOverlayService::class.java.getDeclaredMethod("runVoiceCommand", String::class.java, String::class.java, Boolean::class.javaPrimitiveType, Function1::class.java)
                .apply { isAccessible = true }.invoke(service, "make it formal", dictated, false, callback)
            screenOff()
            until("the answer on the clipboard") { clipText() == "Formal words" }
            return placed
        } finally { server.shutdown() }
    }

    @Test fun `a command answer that arrives with the screen off does not replace the field`() {
        val info = focusedField()
        assertEquals(emptyList<Placement>(), commandAnsweredUnseen(dictated = null))
        assertEquals("nothing was done to the field", 0, shadowOf(info).performedActions.size)
        assertEquals(true, sensitive())
    }

    @Test fun `a command answer on dictated words that arrives with the screen off is copied, not pasted`() {
        val info = focusedField()
        assertEquals(listOf(Placement.CLIPBOARD), commandAnsweredUnseen(dictated = words))
        assertEquals(0, shadowOf(info).performedActions.size)
        assertEquals(true, sensitive())
    }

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

    private fun sensitive() = clipboard().primaryClip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE")

    /** A saved take that finishes unseen: not pasted, not copied, and nothing left pending that the app could copy later over the clipboard. */
    private fun assertSavedResultNotDelivered(info: AccessibilityNodeInfo) {
        until("the saved result") { controller.state.value.phase == StudioPhase.READY && controller.state.value.entryId != null }
        idleFor(100)
        assertEquals("nothing was put on the clipboard", SENTINEL, clipText())
        assertEquals("nothing was pasted", 0, pastes(info))
        assertNotNull("the words are in Notes", controller.state.value.entryId)
        assertFalse("the pending copy is dropped", controller.state.value.copyPending)
        assertNull("the app has nothing to copy when it opens", controller.consumeClipboardText())
        assertEquals(SENTINEL, clipText())
    }

    /** An unsaved take that finishes unseen: not pasted, on the clipboard at once, marked sensitive, and not copied a second time by the app. */
    private fun assertUnsavedResultOnClipboard(info: AccessibilityNodeInfo) {
        until("the unsaved result is on the clipboard") { clipText() == words }
        idleFor(100)
        assertEquals("nothing was pasted", 0, pastes(info))
        assertEquals("marked sensitive", true, sensitive())
        val s = controller.state.value
        assertNull("the take is not saved", s.entryId)
        assertFalse("the pending copy is done", s.copyPending)
        clipboard().setPrimaryClip(ClipData.newPlainText("later", SENTINEL))
        assertNull("the app does not copy it again when it opens", controller.consumeClipboardText())
        assertEquals("the clipboard is left as the person has it now", SENTINEL, clipText())
    }

    @Test fun `a saved result on a locked phone with the screen off is neither pasted nor copied`() {
        val info = focusedField()
        startOverlayTake()
        locked(true)
        screenOff()
        assertSavedResultNotDelivered(info)
    }

    @Test fun `an unsaved result on a locked phone with the screen off is on the sensitive clipboard at once and not pasted`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        screenOff()
        assertUnsavedResultOnClipboard(info)
    }

    @Test fun `a saved result with the screen off before the keyguard locks is neither pasted nor copied`() {
        val info = focusedField()
        startOverlayTake()
        screenOff()   // the keyguard stays unlocked: a lock delay, or no lock screen
        assertSavedResultNotDelivered(info)
    }

    @Test fun `an unsaved result with the screen off before the keyguard locks is on the sensitive clipboard at once and not pasted`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        screenOff()
        assertUnsavedResultOnClipboard(info)
    }

    @Test fun `a saved result with the keyguard up and the screen on is neither pasted nor copied`() {
        val info = focusedField()
        startOverlayTake()
        locked(true)
        stopViaPill()
        assertSavedResultNotDelivered(info)
    }

    @Test fun `an unsaved result with the keyguard up and the screen on is on the sensitive clipboard at once and not pasted`() {
        val info = focusedField()
        controller.privateSession(true)
        startOverlayTake()
        locked(true)
        stopViaPill()
        assertUnsavedResultOnClipboard(info)
    }

    /** Screen off ends the take, the person presses power to look while it processes: the screen is on again but the keyguard is up. */
    private fun lockedThenScreenOnAgainWhileProcessing() {
        gate = CountDownLatch(1)
        startOverlayTake()
        locked(true)
        screenOff()
        interactive(true)
        gate.countDown()
    }

    @Test fun `a saved result that arrives with the screen on again but the keyguard still up is neither pasted nor copied`() {
        val info = focusedField()
        lockedThenScreenOnAgainWhileProcessing()
        assertSavedResultNotDelivered(info)
    }

    @Test fun `an unsaved result that arrives with the screen on again but the keyguard still up is on the clipboard and not pasted`() {
        val info = focusedField()
        controller.privateSession(true)
        lockedThenScreenOnAgainWhileProcessing()
        assertUnsavedResultOnClipboard(info)
    }

    @Test fun `an unlocked phone delivers as before, by paste and the sensitive clipboard`() {
        val info = focusedField()
        startOverlayTake()
        stopViaPill()
        until("the result is pasted") { pastes(info) > 0 }
        assertEquals("the paste reads the clipboard, spaced because the field reads abc", " $words", clipText())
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
