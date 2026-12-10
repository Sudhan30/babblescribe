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
 * The floating mic's main window keeps the screen on while a screen off would end the take (the shared session is recording and the take is the
 * floating mic's own), for at most [SilenceStop.IDLE_CAP_MS] since the take began or the last touch of the floating mic. The rule is one predicate ([DictationOverlayService.endsOnScreenOff]) read by the screen off stop and by the flag, and the flag is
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
        var stops = 0
        private var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; fail = onError }
        override fun stop() { stops++; complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    /** The service's monotonic clock for the hold, moved by [advance] only. */
    private var clock = 1_000_000L

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-keep-on-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> gate.await(10, TimeUnit.SECONDS); StudioText("Meet me at noon") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            it.elapsed = { clock }
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        idleFor(50)
    }
    @After fun cleanup() { gate.countDown(); runCatching { service.onDestroy() }; controller.close(); runtimeField.set(null, null) }

    /** Moves the test clock and the main looper by the same time, so the one delayed call of the hold fires exactly when the clock says its time is up. */
    private fun advance(ms: Long) { clock += ms; idleFor(ms) }
    private val handler get() = field("handler").get(service) as android.os.Handler
    private val holdExpiry get() = field("holdExpiry").get(service) as Runnable
    /** True while the one delayed call that clears the bit is queued on the main thread. */
    private fun holdPending() = handler.hasCallbacks(holdExpiry)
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
    /**
     * The flags without the touchable bit. The floating mic's own take keeps its window on screen even with the keyboard closed, so while the take is
     * recording, processing or failed the window is also touchable; this test is about the keep screen on bit and that nothing else of ours changes.
     * Whether the window is touchable follows its visibility, which has its own tests ([OverlayOwnTakeVisibleTest]).
     */
    private fun flagsBesidesTouchable(view: View = overlayView) = managerFlags(view) and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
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
        assertEquals(notFocusable, flagsBesidesTouchable())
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
        assertEquals(notFocusable, flagsBesidesTouchable())
    }

    @Test fun `the screen off stop clears the bit`() {
        record("overlay"); assertTrue(hasKeep())
        gate = CountDownLatch(1)
        service.stopOwnTakeOnScreenOff(); idleFor(50)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        assertEquals(notFocusable, flagsBesidesTouchable())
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
        assertEquals(notFocusable or keep, flagsBesidesTouchable())
        controller.cancel(); idleFor(50)
        assertEquals(base, managerFlags())
    }

    /** What the collector does on a recording emission, called directly: the real collector also puts the touchable flag back to its own rule. */
    private fun emit(phase: StudioPhase, source: String) = call("syncKeepScreenOn", StudioState(phase = phase, source = source))

    @Test fun `toggling touchable keeps the bit, and the bit makes the window neither touchable nor focusable`() {
        assertEquals("starts not touchable and not focusable", base, managerFlags())
        record("overlay")
        assertEquals("the bit changes nothing else", notFocusable or keep, flagsBesidesTouchable())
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

    // The hold is bounded: the bit is set for at most SilenceStop.IDLE_CAP_MS since the take began or the last touch of the floating mic.
    private val cap = SilenceStop.IDLE_CAP_MS
    /** A touch that reaches the floating mic's window, as the window manager would deliver it: down, then cancel, so no tap is made. */
    private fun touchOverlay() {
        val now = android.os.SystemClock.uptimeMillis()
        listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_CANCEL).forEach {
            val ev = android.view.MotionEvent.obtain(now, now, it, 1f, 1f, 0)
            overlayView.dispatchTouchEvent(ev); ev.recycle()
        }
    }

    @Test fun `the bit is set when the take starts and still set just before the time is up`() {
        record("overlay")
        assertTrue("start", hasKeep())
        assertTrue("the clearing call is queued", holdPending())
        advance(cap - 1)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertTrue("one millisecond before the time is up", hasKeep())
    }

    @Test fun `with no touch the bit is cleared at the time and the take is not stopped by it`() {
        record("overlay")
        advance(cap)
        assertEquals("the take goes on", StudioPhase.RECORDING, controller.state.value.phase)
        assertFalse("the time is up", hasKeep())
        assertEquals("nothing else in the flags changed", notFocusable, flagsBesidesTouchable())
        assertEquals("nothing ended the take", 0, mic.stops)
        advance(cap)
        assertEquals("still recording long after", StudioPhase.RECORDING, controller.state.value.phase)
        assertEquals(0, mic.stops)
        assertFalse(holdPending())
    }

    @Test fun `a touch before the time is up moves the deadline`() {
        record("overlay")
        advance(cap - 60_000)
        touchOverlay()
        advance(cap - 1_000)
        assertTrue("past the first deadline, but under 30 minutes after the touch", hasKeep())
        advance(1_000)
        assertFalse("30 minutes after the touch", hasKeep())
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `a tap on a HUD button that arrives as a click moves the deadline too`() {
        listOf("onCancelTap", "flipLanguage").forEach { action ->
            record("overlay")
            advance(cap - 60_000)
            call(action)
            advance(cap - 1_000)
            assertTrue("$action: past the first deadline", hasKeep())
            advance(1_000)
            assertFalse("$action: 30 minutes after the touch", hasKeep())
            controller.cancel(); idleFor(50)
        }
    }

    @Test fun `a touch after the time is up holds the screen again for another 30 minutes`() {
        record("overlay")
        advance(cap)
        assertFalse(hasKeep())
        touchOverlay(); idleFor(50)
        assertTrue("held again", hasKeep())
        advance(cap - 1_000)
        assertTrue(hasKeep())
        advance(1_000)
        assertFalse(hasKeep())
    }

    @Test fun `a window rebuilt during a take does not give it a fresh 30 minutes`() {
        record("overlay")
        advance(cap - 60_000)
        call("removeOverlay"); call("showOverlay"); idleFor(50)
        assertTrue("rebuilt with the bit", hasKeep())
        advance(60_000)
        assertFalse("the count went on across the rebuild", hasKeep())
    }

    @Test fun `a take that ends before the deadline leaves no call pending`() {
        listOf("Stop", "Cancel").forEach { how ->
            record("overlay")
            assertTrue("$how: queued", holdPending())
            val view = overlayView
            gate = CountDownLatch(1)
            if (how == "Stop") controller.stop() else controller.cancel()
            idleFor(50)
            assertFalse("$how: the call was cancelled", holdPending())
            advance(cap + 1_000)
            assertEquals("$how: the window flags stay as the end left them", notFocusable, flagsBesidesTouchable(view))
            assertTrue("$how: the same window is still there", view.isAttachedToWindow)
            gate.countDown()
            until("$how: finished") { controller.state.value.phase != StudioPhase.PROCESSING }
            controller.cancel(); idleFor(50)
        }
    }

    @Test fun `a window removed during a take takes the pending call with it`() {
        record("overlay")
        val view = overlayView
        assertTrue(holdPending())
        call("removeOverlay"); idleFor(50)
        assertFalse("the call went with the window", holdPending())
        advance(cap + 1_000)
        assertFalse("the removed window is not touched", view.isAttachedToWindow)
        assertNull(field("overlayView").get(service))
        assertEquals("the take is not stopped by the window going", StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `the screen off stop still ends the take after the bit was cleared`() {
        record("overlay")
        advance(cap)
        assertFalse(hasKeep())
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        gate = CountDownLatch(1)
        service.stopOwnTakeOnScreenOff(); idleFor(50)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        assertEquals(1, mic.stops)
        assertEquals(notFocusable, flagsBesidesTouchable())
    }
}
