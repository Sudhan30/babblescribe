package dev.sudharsana.babbleflow

import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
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
 * Where the person leaves the floating mic after a drag is saved in the two settings the Settings slider and side switch use, so a rebuilt window
 * ("Refresh keyboard mic", a theme change) and a restart put it back there. A tap, a cancelled touch and a drag that never ends save nothing.
 * The end of a drag is still a touch for the screen hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayDragPositionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private var clock = 1_000_000L
    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-drag-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            it.elapsed = { clock }
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        idleFor(50)
    }
    @After fun cleanup() { runCatching { service.onDestroy() }; controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val overlayView get() = field("overlayView").get(service) as View
    private val params get() = field("layoutParams").get(service) as WindowManager.LayoutParams
    private val dp get() = app.resources.displayMetrics.density
    private val screenW get() = app.resources.displayMetrics.widthPixels
    private val screenH get() = app.resources.displayMetrics.heightPixels
    private val ring get() = (BubbleSize.dimensions(BubbleSize.DEFAULT_PERCENT).ringDp * dp).toInt()
    private val margin get() = (8 * dp).toInt()
    private val prefs get() = app.appPrefs()
    private var downAt = 0L

    private fun send(action: Int, x: Float, y: Float) {
        val now = android.os.SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downAt = now
        val ev = MotionEvent.obtain(downAt, now, action, x, y, 0)
        overlayView.dispatchTouchEvent(ev); ev.recycle()
    }
    /** A finger down on the bubble that moves it by ([dx], [dy]) pixels and lifts, as the window manager would deliver it. */
    private fun drag(dx: Float, dy: Float, lift: Int = MotionEvent.ACTION_UP) {
        send(MotionEvent.ACTION_DOWN, 100f, 100f)
        send(MotionEvent.ACTION_MOVE, 100f + dx / 2, 100f + dy / 2)
        send(MotionEvent.ACTION_MOVE, 100f + dx, 100f + dy)
        send(lift, 100f + dx, 100f + dy)
    }
    private fun refreshed() { service.refreshFloatingMic(); idleFor(50) }
    private fun tolerance() = (screenH - ring - 2 * margin) / 200 + 1

    @Test fun `a drag to the left edge is saved and a refreshed window comes back there`() {
        assertFalse("nothing saved before", prefs.contains(BubbleSize.ON_LEFT_KEY) || prefs.contains(BubbleSize.POSITION_PERCENT_KEY))
        val startY = params.y
        drag(-(screenW).toFloat(), -(startY / 2).toFloat())
        val draggedX = params.x; val draggedY = params.y
        assertEquals("it snapped to the left edge", margin, draggedX)
        assertTrue("it moved up", draggedY < startY)
        assertTrue("the side is saved", prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false))
        assertEquals(BubbleSize.percentFor(draggedY, screenH, ring, margin), prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, -1))

        refreshed()
        assertEquals("the window was rebuilt", true, params.width > 0)
        assertEquals("same edge after the refresh", draggedX, params.x)
        assertTrue("same height after the refresh: ${params.y} vs $draggedY", kotlin.math.abs(params.y - draggedY) <= tolerance())
    }

    @Test fun `a drag to the right edge and the bottom is saved too`() {
        prefs.edit().putBoolean(BubbleSize.ON_LEFT_KEY, true).putInt(BubbleSize.POSITION_PERCENT_KEY, 10).commit()
        refreshed()
        assertEquals(margin, params.x)
        drag(screenW.toFloat(), screenH.toFloat())
        assertFalse("the side is saved as the right", prefs.getBoolean(BubbleSize.ON_LEFT_KEY, true))
        assertEquals(100, prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, -1))
        val draggedX = params.x; val draggedY = params.y
        refreshed()
        assertEquals(draggedX, params.x)
        assertTrue(kotlin.math.abs(params.y - draggedY) <= tolerance())
    }

    @Test fun `the saved spot is the one the Settings controls show`() {
        drag(-(screenW).toFloat(), 0f)
        assertEquals(BubbleSize.positionFor(prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, -1), prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false), screenW, screenH, ring, margin).x, params.x)
    }

    @Test fun `a drag to the bottom while the wide progress pill shows saves the bottom, not the height the pill's width would allow`() {
        // The pill row is wider than it is tall (248 dp wide); the width must not cap how low the bubble can go.
        params.width = (248 * dp).toInt()
        assertTrue("the pill is wider than the ring is tall", params.width > ring)
        drag(0f, screenH.toFloat())
        assertEquals("the bottom edge, as the ring reaches it", screenH - ring - margin, params.y)
        assertEquals(100, prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, -1))
    }

    private fun call(name: String) { DictationOverlayService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service) }

    @Test @Config(qualifiers = "w360dp-h800dp") fun `a right side bubble returns to the right after the wide window closes`() {
        val right = screenW - ring - margin
        assertEquals(right, params.x)
        call("expandOverlay"); idleFor(500)
        assertTrue("the wide window moved left", params.x < screenW / 2)
        call("collapseOverlay"); idleFor(500)
        assertEquals(right, params.x)
    }

    @Test @Config(qualifiers = "w360dp-h800dp") fun `expanding again while collapsing leaves the wide window on screen`() {
        call("expandOverlay"); idleFor(500)
        val wideX = params.x
        // No idle between them: the collapse animation is still running when the next HUD cancels it.
        call("collapseOverlay")
        call("expandOverlay"); idleFor(500)
        assertEquals(wideX, params.x)
    }

    private fun rotate() {
        org.robolectric.RuntimeEnvironment.setQualifiers("w800dp-h360dp")
        service.onConfigurationChanged(app.resources.configuration); idleFor(50)
    }
    private val savedHome get() = BubbleSize.positionFor(prefs.getInt(BubbleSize.POSITION_PERCENT_KEY, BubbleSize.DEFAULT_POSITION_PERCENT), prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false), screenW, screenH, ring, margin)

    @Test @Config(qualifiers = "w360dp-h800dp") fun `after a rotation the bubble is on its saved edge and height`() {
        rotate()
        assertEquals(screenW - ring - margin, params.x); assertEquals(savedHome.y, params.y)
    }

    @Test @Config(qualifiers = "w360dp-h800dp") fun `a rotation during a take is applied when the window is a bubble again`() {
        call("expandOverlay"); idleFor(500)
        val wide = params.width
        rotate()
        assertEquals("the wide window is left alone", wide, params.width)
        call("collapseOverlay"); idleFor(500)
        assertEquals(screenW - ring - margin, params.x); assertEquals(savedHome.y, params.y)
    }

    @Test @Config(qualifiers = "w360dp-h800dp") fun `a rotation under a finger waits until the touch is cancelled`() {
        val before = params.x
        send(MotionEvent.ACTION_DOWN, 100f, 100f)
        rotate()
        assertEquals("not moved under the finger", before, params.x)
        send(MotionEvent.ACTION_CANCEL, 100f, 100f); idleFor(50)
        assertEquals(screenW - ring - margin, params.x); assertEquals(savedHome.y, params.y)
    }

    @Test @Config(qualifiers = "w360dp-h800dp") fun `a rotation under a finger is applied when a tap ends`() {
        // A tap that starts no take: the field is a password field.
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { isPassword = true }
        field("focusProvider").set(service, { info })
        send(MotionEvent.ACTION_DOWN, 100f, 100f)
        rotate()
        send(MotionEvent.ACTION_UP, 100f, 100f); idleFor(50)
        assertEquals(screenW - ring - margin, params.x); assertEquals(savedHome.y, params.y)
    }

    @Test fun `a tap and a cancelled drag save nothing`() {
        drag(2f, 2f)
        assertFalse("a tap", prefs.contains(BubbleSize.ON_LEFT_KEY) || prefs.contains(BubbleSize.POSITION_PERCENT_KEY))
        drag(-screenW.toFloat(), 40f, lift = MotionEvent.ACTION_CANCEL)
        assertFalse("a cancelled drag", prefs.contains(BubbleSize.ON_LEFT_KEY) || prefs.contains(BubbleSize.POSITION_PERCENT_KEY))
    }

    @Test fun `a drag that ends is a touch for the screen hold, and still saves the spot`() {
        val cap = SilenceStop.IDLE_CAP_MS
        controller.start(source = "overlay", copyOnReady = true); idleFor(50)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        fun advance(ms: Long) { clock += ms; idleFor(ms) }
        fun hasKeep(): Boolean {
            val root = View::class.java.getMethod("getViewRootImpl").invoke(overlayView) ?: error("not attached")
            val attrs = root.javaClass.getDeclaredField("mWindowAttributes").apply { isAccessible = true }.get(root) as WindowManager.LayoutParams
            return attrs.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        }
        advance(cap - 60_000)
        drag(-screenW.toFloat(), 30f)
        assertTrue("the drag was saved", prefs.getBoolean(BubbleSize.ON_LEFT_KEY, false))
        advance(cap - 1_000)
        assertTrue("past the first deadline, under 30 minutes after the drag", hasKeep())
        advance(1_000)
        assertFalse("30 minutes after the drag", hasKeep())
    }
}
