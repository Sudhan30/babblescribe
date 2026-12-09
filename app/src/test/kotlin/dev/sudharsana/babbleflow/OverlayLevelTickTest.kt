package dev.sudharsana.babbleflow

import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import javax.crypto.KeyGenerator

/**
 * What the floating mic does on the main thread for every audio level tick, and while the master switch is off. The window and keyguard reads that decide
 * whether the overlay shows run only when the take changes (phase, source, paused or session), never per tick, and the focus poll stops posting itself while
 * the master switch is off and starts again when it is turned on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayLevelTickTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService

    private val mic = object : StudioAudioSource {
        var level: ((Float, Long) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { level = onLevel }
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-level-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        idleFor(50)
    }
    @After fun cleanup() { runCatching { service.onDestroy() }; controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    /** Runs what is due now. The focus poll and the window insets run on their own timing and are not counted by visibilityChecks. */
    private fun idleNow() = shadowOf(Looper.getMainLooper()).idle()
    private val handler get() = DictationOverlayService::class.java.getDeclaredField("handler").apply { isAccessible = true }.get(service) as android.os.Handler
    private val poller get() = DictationOverlayService::class.java.getDeclaredField("focusPoller").apply { isAccessible = true }.get(service) as Runnable
    private fun pollerPending() = handler.hasCallbacks(poller)
    /** How many calls of the poll wait in the main queue. hasCallbacks cannot tell one from two. */
    private fun pollerCalls(): Int {
        val callback = android.os.Message::class.java.getDeclaredField("callback").apply { isAccessible = true }
        val next = android.os.Message::class.java.getDeclaredField("next").apply { isAccessible = true }
        var n = 0
        val queue = Looper.getMainLooper().queue
        var m = android.os.MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true }.get(queue) as android.os.Message?
        while (m != null) { if (callback.get(m) === poller) n++; m = next.get(m) as android.os.Message? }
        return n
    }
    private fun record() { controller.start(source = "overlay", copyOnReady = true); idleNow() }

    @Test fun `fifty level ticks do not make the state collector ask the window manager or the keyguard again`() {
        record()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        val before = service.visibilityChecks
        for (i in 1..50) { mic.level!!(((i - 1) % 10 + 1) / 10f, i * 100L); idleNow() }
        assertEquals("the ticks reached the state", 5_000L, controller.state.value.durationMs)
        assertEquals(before, service.visibilityChecks)
    }

    @Test fun `a change of phase, pause or session asks again`() {
        val idle = service.visibilityChecks
        record()
        assertTrue("a take starts", service.visibilityChecks > idle)
        val recording = service.visibilityChecks
        controller.pauseResume(); idleNow()
        assertTrue("paused", controller.state.value.paused)
        assertTrue("a pause", service.visibilityChecks > recording)
        val paused = service.visibilityChecks
        controller.pauseResume(); idleNow()
        assertFalse(controller.state.value.paused)
        assertTrue("a resume", service.visibilityChecks > paused)
        val resumed = service.visibilityChecks
        controller.cancel(); idleNow()
        assertTrue("the take ends", service.visibilityChecks > resumed)
        val ended = service.visibilityChecks
        record()
        assertTrue("a new take", service.visibilityChecks > ended)
    }

    @Test fun `the poll posts itself while the master switch is on`() {
        assertTrue(pollerPending())
        idleFor(2_000)
        assertTrue("still running after several cycles", pollerPending())
    }

    @Test fun `with the master switch off the poll has nothing pending after one cycle, and turning it on starts it again`() {
        app.appPrefs().edit().putBoolean("service_master_enabled", false).commit()
        idleFor(2_000)
        assertFalse("nothing pending", pollerPending())
        idleFor(5_000)
        assertFalse("and it stays stopped", pollerPending())
        app.appPrefs().edit().putBoolean("service_master_enabled", true).commit()
        idleFor(50)
        assertTrue("running again", pollerPending())
        service.refreshMasterEnabled(); idleFor(50)
        assertTrue("one call to refresh keeps it running", pollerPending())
    }

    @Test fun `the poll is never posted twice, however often the switch and the refresh ask`() {
        assertEquals("one call pending at the start", 1, pollerCalls())
        app.appPrefs().edit().putBoolean("service_master_enabled", false).commit()
        idleFor(2_000)
        assertEquals("none pending while off", 0, pollerCalls())
        app.appPrefs().edit().putBoolean("service_master_enabled", true).commit()
        service.refreshMasterEnabled()                     // the switch listener posts a rearm too: two askers, one pending call
        service.refreshMasterEnabled()
        idleNow()
        assertEquals("one call pending after on and refresh", 1, pollerCalls())
        for (i in 1..8) { idleFor(250); assertEquals("one call pending after ${i * 250} ms", 1, pollerCalls()) }
    }

    @Test fun `nothing of the poll is left pending after onDestroy`() {
        assertTrue(pollerPending())
        service.onDestroy()
        assertFalse("not pending", pollerPending())
        assertEquals("not in the queue", 0, pollerCalls())
        idleFor(2_000)
        assertEquals("and it does not come back", 0, pollerCalls())
    }
}
