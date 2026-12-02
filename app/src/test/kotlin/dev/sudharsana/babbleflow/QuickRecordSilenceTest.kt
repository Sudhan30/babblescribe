package dev.sudharsana.babbleflow

import android.Manifest
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** The silence stop in the real controller: only a take a quick tap locked, only in the foreground app, and a stop keeps the audio. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuickRecordSilenceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: StudioController
    private var clock = 1_000_000L
    private var stops = 0
    private var cancels = 0
    private var level: ((Float, Long) -> Unit)? = null
    private val route = StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true))

    private inner class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { level = onLevel }
        override fun stop() { stops++ }
        override fun cancel() { cancels++ }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "silence-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { route }, { true }, now = { clock })
        controller.elapsed = { clock }
    }
    @After fun close() { controller.close() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun feed(level: Float, forMs: Long, step: Long = 500) {
        var spent = 0L
        while (spent < forMs) { clock += step; spent += step; this.level!!(level, spent); idle() }
    }

    @Test fun `15 seconds of silence stops a quick tap lock once through the normal stop path`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        assertTrue(controller.state.value.lockedByTap)
        feed(0f, 14_000); assertEquals(0, stops)
        feed(0f, 2_000); assertEquals(1, stops); assertEquals(0, cancels)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
    }

    @Test fun `sound at 14 seconds resets the timer`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0f, 14_000); feed(0.3f, 500); feed(0f, 14_000)
        assertEquals(0, stops)
        feed(0f, 1_500); assertEquals(1, stops)
    }

    @Test fun `a swipe up lock never stops on silence`() {
        controller.start(copyOnReady = true); controller.lock(); idle()
        assertFalse(controller.state.value.lockedByTap)
        feed(0f, 60_000); assertEquals(0, stops); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `a held take that was never locked never stops on silence`() {
        controller.start(copyOnReady = true); idle()
        feed(0f, 60_000); assertEquals(0, stops)
    }

    @Test fun `resuming after a pause does not stop the take at once`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0.3f, 2_000); feed(0f, 5_000)
        controller.pauseResume(); idle()
        assertTrue(controller.state.value.paused)
        clock += 60_000   // the capture thread sends no levels while paused
        controller.pauseResume(); idle()
        assertFalse(controller.state.value.paused)
        feed(0f, 500)
        assertEquals(0, stops); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        feed(0f, 14_000); assertEquals(0, stops)
        feed(0f, 1_500); assertEquals(1, stops)
    }

    @Test fun `a long gap between levels restarts the quiet run even without a pause`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0f, 10_000); clock += 20_000; feed(0f, 500)
        assertEquals(0, stops)
    }

    @Test fun `a tap lock with no touch for 30 minutes stops and keeps the audio however loud the room is`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0.3f, SilenceStop.IDLE_CAP_MS - 1_000, step = 1_000); assertEquals(0, stops)
        feed(0.3f, 2_000, step = 1_000)
        assertEquals(1, stops); assertEquals(0, cancels)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
    }

    @Test fun `a touch restarts the 30 minute timer`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0.3f, 20 * 60_000L, step = 1_000)
        controller.interacted()
        feed(0.3f, 20 * 60_000L, step = 1_000); assertEquals(0, stops)
        feed(0.3f, 11 * 60_000L, step = 1_000); assertEquals(1, stops)
    }

    @Test fun `a swipe up lock has no 30 minute cap`() {
        controller.start(copyOnReady = true); controller.lock(); idle()
        feed(0.3f, 40 * 60_000L, step = 1_000); assertEquals(0, stops)
    }

    @Test fun `the silence stop reads the monotonic clock, not the wall clock`() {
        var wall = 1_000_000L
        val c = StudioController(app, TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "silence-w-${UUID.randomUUID()}.db"),
            AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() })), { Mic() },
            StudioSpeechProcessor { _, _ -> StudioText("x") }, { route }, { true }, now = { wall })
        try {
            c.elapsed = { clock }
            c.start(copyOnReady = true); c.lockByTap(); idle()
            wall += 3_600_000   // the wall clock jumps an hour
            feed(0f, 5_000); assertEquals(0, stops)
        } finally { c.close() }
    }

    @Test fun `silence never discards the audio`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        feed(0f, 20_000)
        assertEquals(0, cancels)
    }
}
