package dev.sudharsana.babbleflow

import android.os.Looper
import android.view.View
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * The floating mic's main window keeps the screen on exactly while a screen off would end the take: the shared session is recording and the take is the
 * floating mic's own. The rule is one predicate ([DictationOverlayService.endsOnScreenOff]) read by the screen off stop and by the flag, and the flag is
 * derived from the session in the state collector, so every way out of a take clears it. The window manager's own copy of the flags is read, not only the
 * service's params, so a change made without asking the window manager to lay out again fails too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayKeepScreenOnTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    /** Closed, it holds the speech processor, so a take stays in PROCESSING until a test opens it. */
    private var gate = CountDownLatch(0)
    private val keep = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    private val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    /** The window manager adds this one itself; it is not ours to compare. */
    private val hardwareAccelerated = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
    private val base = notFocusable or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

    private val mic = object : StudioAudioSource {
        var fail: ((String) -> Unit)? = null
        private var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; fail = onError }
        override fun stop() { complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-keep-on-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> gate.await(10, TimeUnit.SECONDS); StudioText("Meet me at noon") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        idleFor(50)
    }
    @After fun cleanup() { gate.countDown(); runCatching { service.onDestroy() }; controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun call(name: String, vararg args: Any) = DictationOverlayService::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        .apply { isAccessible = true }.invoke(service, *args)
    private val overlayView get() = field("overlayView").get(service) as View
    /** The params the service holds. */
    private val serviceFlags get() = (field("layoutParams").get(service) as WindowManager.LayoutParams).flags
    /** The flags the window manager holds for the window: its own copy, changed only by a layout pass. */
    private fun managerFlags(view: View = overlayView): Int {
        val root = rootOf(view) ?: error("the overlay window is not attached")
        return (root.javaClass.getDeclaredField("mWindowAttributes").apply { isAccessible = true }.get(root) as WindowManager.LayoutParams).flags and hardwareAccelerated.inv()
    }
    /** The window's root, hidden from the SDK; null once the window is removed. */
    private fun rootOf(view: View): Any? = View::class.java.getMethod("getViewRootImpl").invoke(view)
    private fun hasKeep() = managerFlags() and keep != 0
    /** Waits on a condition, letting work done on another thread reach the paused main looper, for as long as a starved machine needs. */
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (!done() && System.nanoTime() < deadline) { idleFor(50); LockSupport.parkNanos(1_000_000) }
        assertTrue("$what: ${controller.state.value.phase}", done())
    }
    private fun record(source: String) { controller.start(source = source, copyOnReady = true); idleFor(50) }

    @Test fun `the one rule holds only for a recording take from the floating mic`() {
        val sources = listOf("overlay", "studio", "keyboard", "meeting", "")
        for (phase in StudioPhase.values()) for (source in sources) {
            val expected = phase == StudioPhase.RECORDING && source == "overlay"
            assertEquals("$phase from '$source'", expected, DictationOverlayService.endsOnScreenOff(StudioState(phase = phase, source = source)))
        }
    }

    @Test fun `the window holds the bit for a floating mic take while it records and in no other phase`() {
        assertEquals("nothing records", base, managerFlags())
        record("overlay")
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertTrue("recording", hasKeep())
        assertEquals("the service's params agree with the window manager", serviceFlags and hardwareAccelerated.inv(), managerFlags())
        gate = CountDownLatch(1)
        controller.stop(); until("processing") { controller.state.value.phase == StudioPhase.PROCESSING }
        assertFalse("processing", hasKeep())
        gate.countDown()
        until("ready") { controller.state.value.phase == StudioPhase.READY }
        assertFalse("ready", hasKeep())
    }

    @Test fun `a take from another source never sets the bit`() {
        // The meeting goes last: ending one saves its audio on its own schedule.
        listOf("studio", "keyboard", "meeting").forEach { source ->
            record(source)
            assertEquals(source, StudioPhase.RECORDING, controller.state.value.phase)
            assertEquals("$source recording", base, managerFlags())
            controller.cancel(); idleFor(50)
            assertEquals("$source cancelled", base, managerFlags())
        }
    }

    @Test fun `Stop clears the bit`() {
        record("overlay"); assertTrue(hasKeep())
        gate = CountDownLatch(1)
        controller.stop(); idleFor(50)
        assertEquals(base, managerFlags())
    }

    @Test fun `Cancel clears the bit`() {
        record("overlay"); assertTrue(hasKeep())
        controller.cancel(); idleFor(50)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals(base, managerFlags())
    }

    @Test fun `a failed take clears the bit`() {
        record("overlay"); assertTrue(hasKeep())
        mic.fail!!.invoke("Microphone interrupted; the captured audio has been kept.")
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        assertEquals(base, managerFlags())
    }

    @Test fun `the screen off stop clears the bit`() {
        record("overlay"); assertTrue(hasKeep())
        gate = CountDownLatch(1)
        service.stopOwnTakeOnScreenOff(); idleFor(50)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        assertEquals(base, managerFlags())
    }

    @Test fun `a service that goes away takes its window and the bit with it`() {
        record("overlay"); assertTrue(hasKeep())
        val view = overlayView
        service.onDestroy(); idleFor(50)
        assertFalse("the window is gone", view.isAttachedToWindow)
        assertNull(field("overlayView").get(service))
    }

    @Test fun `a window rebuilt during a take starts with the bit and loses it when the take ends`() {
        record("overlay"); assertTrue(hasKeep())
        call("removeOverlay"); call("showOverlay"); idleFor(50)
        assertEquals(base or keep, managerFlags())
        controller.cancel(); idleFor(50)
        assertEquals(base, managerFlags())
    }

    /** What the collector does on a recording emission, called directly: the real collector also puts the touchable flag back to its own rule. */
    private fun emit(phase: StudioPhase, source: String) = call("syncKeepScreenOn", StudioState(phase = phase, source = source))

    @Test fun `toggling touchable keeps the bit, and the bit makes the window neither touchable nor focusable`() {
        assertEquals("starts not touchable and not focusable", base, managerFlags())
        record("overlay")
        assertEquals("the bit changes nothing else", base or keep, managerFlags())
        call("setTouchable", true)
        assertEquals("touchable now, the bit kept", notFocusable or keep, managerFlags())
        call("setTouchable", false)
        assertEquals("not touchable again, the bit kept", base or keep, managerFlags())
        controller.cancel(); idleFor(50)
        assertEquals("cleared, nothing else changed", base, managerFlags())
    }

    @Test fun `setting and clearing the bit on a touchable window leaves it touchable and not focusable`() {
        call("setTouchable", true)
        assertEquals(notFocusable, managerFlags())
        emit(StudioPhase.RECORDING, "overlay")
        assertEquals("set: still touchable, still not focusable", notFocusable or keep, managerFlags())
        emit(StudioPhase.PROCESSING, "overlay")
        assertEquals("cleared: nothing else changed", notFocusable, managerFlags())
        emit(StudioPhase.RECORDING, "keyboard")
        assertEquals("another source: untouched", notFocusable, managerFlags())
    }
}
