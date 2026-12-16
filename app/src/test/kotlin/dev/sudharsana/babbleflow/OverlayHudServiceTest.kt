package dev.sudharsana.babbleflow

import android.view.View
import android.widget.ImageView
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** The floating mic HUD in the real service: live level, a confirmed cancel, and a meeting that it never ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayHudServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private val support by lazy { BilingualTestState(app) }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private val mic = object : StudioAudioSource {
        var feed: ((Float, Long) -> Unit)? = null
        var stops = 0
        var cancels = 0
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { feed = onLevel }
        override fun stop() { stops++ }
        override fun cancel() { cancels++ }
    }

    @Before fun setup() {
        support.setUp()
        app.appPrefs().edit().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-hud-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    @After fun cleanup() { service.onDestroy(); controller.close(); runtimeField.set(null, null); support.tearDown() }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val ring get() = field("levelRing") as LevelRingView
    private val cancelButton get() = field("cancelButton") as ImageView
    private fun record(source: String) { controller.start(source = source); idle() }

    @Test fun `the level ring follows the live level while recording and settles when it ends`() {
        record("overlay")
        assertEquals(0f, ring.shownLevel, 0f)
        mic.feed!!(0.9f, 1000); idle()
        assertTrue(ring.shownLevel > 0f)
        // A second tick must not be wiped by the recording look, which used to reset the ring on every emission.
        mic.feed!!(0.8f, 1100); idle()
        assertTrue(ring.shownLevel >= 0.8f * 0.85f)
        controller.cancel(); idle()
        assertEquals(0f, ring.shownLevel, 0f)
    }

    @Test fun `cancel is a 48dp target and needs a second tap`() {
        record("overlay")
        val dp = app.resources.displayMetrics.density
        assertTrue(cancelButton.layoutParams.width >= 48 * dp); assertTrue(cancelButton.layoutParams.height >= 48 * dp)
        cancelButton.performClick(); idle()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase); assertEquals(0, mic.cancels)
        cancelButton.performClick(); idle()
        assertEquals(1, mic.cancels)
    }

    @Test fun `a meeting is neither stopped nor cancelled from the floating mic`() {
        record("meeting")
        cancelButton.performClick(); cancelButton.performClick(); idle()
        DictationOverlayService::class.java.getDeclaredMethod("stopAndTranscribe").apply { isAccessible = true }.invoke(service)
        idle()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertEquals(0, mic.cancels); assertEquals(0, mic.stops)
    }

    private fun call(name: String) = DictationOverlayService::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(service)
    private fun expanded() = DictationOverlayService::class.java.getDeclaredField("isExpanded").apply { isAccessible = true }.getBoolean(service)

    @Test fun `after goIdle during a take the next level tick reopens the bar`() {
        record("overlay")
        assertTrue(expanded())
        call("goIdle"); idle()
        assertFalse(expanded())
        mic.feed!!(0.7f, 1200); idle()
        assertTrue(expanded())
    }

    @Test fun `an armed cancel does not carry into the next take`() {
        record("overlay")
        cancelButton.performClick(); idle()
        assertTrue(field("hudCancelArmed") as Boolean)
        controller.cancel(); idle()
        assertFalse(field("hudCancelArmed") as Boolean)
        record("overlay")
        cancelButton.performClick(); idle()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `arming cancel tells a screen reader to tap again, and disarming restores the label`() {
        record("overlay")
        assertEquals(app.getString(R.string.overlay_cd_cancel), cancelButton.contentDescription.toString())
        cancelButton.performClick(); idle()
        assertEquals(app.getString(OverlayPill.CONFIRM_RES), cancelButton.contentDescription.toString())
        assertEquals(app.getString(OverlayPill.CONFIRM_RES), androidx.core.view.ViewCompat.getStateDescription(cancelButton).toString())
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(OverlayPill.CONFIRM_MS + 100))
        assertEquals(app.getString(R.string.overlay_cd_cancel), cancelButton.contentDescription.toString())
    }

    private val timerText get() = (field("timerView") as android.widget.TextView).text.toString()
    private fun tick() { (field("timerRunnable") as Runnable).run() }

    @Test fun `the HUD timer shows the recorder's own time, not 0 00 after a re-expand`() {
        record("overlay")
        mic.feed!!(0.5f, 125_000); idle(); tick()
        assertEquals("2:05", timerText)
        DictationOverlayService::class.java.getDeclaredMethod("collapseOverlay").apply { isAccessible = true }.invoke(service)
        DictationOverlayService::class.java.getDeclaredMethod("expandOverlay").apply { isAccessible = true }.invoke(service)
        assertEquals("a re-expand keeps the take's time", "2:05", timerText)
    }

    @Test fun `pausing keeps the HUD up and says Paused with the time kept`() {
        record("overlay")
        mic.feed!!(0.5f, 125_000); idle(); tick()
        controller.pauseResume(); idle(); tick()
        assertEquals(true, field("isExpanded"))
        assertEquals(app.getString(R.string.overlay_hud_paused, "2:05"), timerText)
        controller.pauseResume(); idle(); tick()
        assertEquals("2:05", timerText)
    }

    private val handler get() = field("handler") as android.os.Handler
    private val timerRunnable get() = field("timerRunnable") as Runnable

    @Test fun `a pause stops the HUD clock and a resume starts it again`() {
        record("overlay")
        mic.feed!!(0.5f, 125_000); idle(); tick()
        controller.pauseResume(); idle()
        tick()
        assertFalse("a paused clock has nothing to change", handler.hasCallbacks(timerRunnable))
        controller.pauseResume(); idle()
        assertTrue("resume restarts it", handler.hasCallbacks(timerRunnable))
    }

    @Test fun `a pause or resume ends an armed cancel tap`() {
        record("overlay")
        cancelButton.performClick(); idle()                      // armed, not cancelled
        controller.pauseResume(); idle()
        cancelButton.performClick(); idle()                      // arms again instead of cancelling
        assertEquals("the stale first tap did not count", 0, mic.cancels)
        cancelButton.performClick(); idle()
        assertEquals(1, mic.cancels)
    }
}
