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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShortPauseSilenceResetTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: StudioController
    private var clock = 1_000_000L
    private var stops = 0
    private var level: ((Float, Long) -> Unit)? = null
    private val route = StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true))
    private inner class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { level = onLevel }
        override fun stop() { stops++ }
        override fun cancel() {}
    }
    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "pause-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { route }, { true }, now = { clock })
        controller.elapsed = { clock }
    }
    @After fun close() { controller.close() }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `a short pause under a second also restarts the quiet run`() {
        controller.start(copyOnReady = true); controller.lockByTap(); idle()
        var t = 0L
        while (t < 14_000) { clock += 500; t += 500; level!!(0f, t); idle() }
        controller.pauseResume(); idle(); clock += 300; controller.pauseResume(); idle()
        clock += 200; level!!(0f, t); idle()
        clock += 500; level!!(0f, t); idle()
        clock += 500; level!!(0f, t); idle()
        assertEquals("the quiet run carried over the pause", 0, stops)
    }
}
