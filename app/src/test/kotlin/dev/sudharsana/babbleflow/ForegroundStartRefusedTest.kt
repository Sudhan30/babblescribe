package dev.sudharsana.babbleflow

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.Manifest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

/** ADR-007 section 2: the floating mic is not a foreground service, and a refused recording start ends the take instead of crashing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundStartRefusedTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var service: DictationOverlayService? = null
    private var controller: StudioController? = null

    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private var recorder: RecordingService? = null

    @After fun cleanup() {
        RecordingService.foregroundStarter = null
        recorder?.onDestroy()
        service?.onDestroy()
        controller?.close()
        runtimeField.set(null, null)
    }

    private class Mic : StudioAudioSource {
        var stops = 0
        var cancels = 0
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { onLevel(.5f, 1000) }
        override fun stop() { stops++ }
        override fun cancel() { cancels++ }
        override fun pause() {}
        override fun resume() {}
    }

    /** A running take owned by the process-wide runtime, as the real service finds it. */
    private fun runningTake(mic: Mic): StudioController {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "refused-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val session = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("Hello") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        controller = session
        runtimeField.set(null, session)
        session.start(fromOverlay = true)
        idle()
        assertEquals(StudioPhase.RECORDING, session.state.value.phase)
        return session
    }

    private fun refuseMicrophone(error: () -> Exception, calls: MutableList<Int> = mutableListOf()) {
        RecordingService.foregroundStarter = { _, _, _, type ->
            calls += type
            if (type == android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) throw error()
        }
    }

    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(450))

    private fun refusing(error: Exception) = object : ContextWrapper(app) {
        override fun startForegroundService(service: Intent?): android.content.ComponentName? = throw error
    }

    private fun controllerFor(context: Context): StudioController {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "refused-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val mic = object : StudioAudioSource {
            override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {
                startRecordingService(context)
                onLevel(.5f, 1000)
            }
            override fun stop() {}
            override fun cancel() {}
        }
        return StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("Hello") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
            .also { controller = it }
    }

    @Test fun `connecting posts no notification and deletes the legacy channel`() {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(DictationOverlayService.LEGACY_CHANNEL_ID, "old", NotificationManager.IMPORTANCE_MIN))
        assertNotNull(manager.getNotificationChannel(DictationOverlayService.LEGACY_CHANNEL_ID))
        val floating = Robolectric.buildService(DictationOverlayService::class.java).create().get().also { service = it }
        DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(floating)
        idle()
        assertNull(shadowOf(floating).lastForegroundNotification)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertNull(manager.getNotificationChannel(DictationOverlayService.LEGACY_CHANNEL_ID))
    }

    @Test fun `a refused service start becomes ForegroundStartRefused`() {
        for (error in listOf<Exception>(ForegroundServiceStartNotAllowedException("background"), SecurityException("mic"))) {
            try {
                startRecordingService(refusing(error))
                fail("expected a refusal for $error")
            } catch (refused: ForegroundStartRefused) {
                assertEquals(ForegroundStartRefused.MESSAGE, refused.message)
                assertEquals(error, refused.cause)
            }
        }
    }

    @Test fun `a thrown ForegroundServiceStartNotAllowedException leaves the session in ERROR`() {
        val session = controllerFor(refusing(ForegroundServiceStartNotAllowedException("background")))
        session.start(fromOverlay = true)
        idle()
        val state = session.state.value
        assertEquals(StudioPhase.ERROR, state.phase)
        assertEquals(StudioFault.START_REFUSED, state.failure?.fault)
        assertEquals(ForegroundStartRefused.MESSAGE, state.message)
        assertEquals(false, state.retry)
    }

    @Test fun `a refusal after the take began ends it in ERROR`() {
        val session = controllerFor(app)
        session.start(fromOverlay = true)
        idle()
        assertEquals(StudioPhase.RECORDING, session.state.value.phase)
        session.startRefused(ForegroundStartRefused())
        assertEquals(StudioPhase.ERROR, session.state.value.phase)
        assertEquals(StudioFault.START_REFUSED, session.state.value.failure?.fault)
        assertEquals(overlayTestText(R.string.overlay_err_start_refused), OverlayErrors.classify(session.state.value, ErrorFacts(), overlayTestText).sentence)
    }

    @Test fun `a refused first promotion ends the take in ERROR, releases the mic and does not crash`() {
        val mic = Mic()
        val session = runningTake(mic)
        refuseMicrophone({ ForegroundServiceStartNotAllowedException("background") })
        recorder = Robolectric.buildService(RecordingService::class.java).create().get()
        idle()
        assertEquals(StudioPhase.ERROR, session.state.value.phase)
        assertEquals(StudioFault.START_REFUSED, session.state.value.failure?.fault)
        assertEquals(1, mic.cancels)
        assertEquals(0, mic.stops)
        assertTrue(shadowOf(recorder).isStoppedBySelf)
    }

    @Test fun `a refusal in the middle of a take stops it so the saved parts survive`() {
        val mic = Mic()
        val session = runningTake(mic)
        recorder = Robolectric.buildService(RecordingService::class.java).create().get()
        idle()
        assertEquals(StudioPhase.RECORDING, session.state.value.phase)
        refuseMicrophone({ ForegroundServiceStartNotAllowedException("background") })
        recorder!!.onStartCommand(Intent().setAction("pause"), 0, 1)
        idle()
        assertEquals(1, mic.stops)
        assertEquals(0, mic.cancels)
        assertTrue(session.state.value.phase != StudioPhase.ERROR)
        assertTrue(shadowOf(recorder).isStoppedBySelf)
    }

    @Test fun `a SecurityException still promotes with data sync and then removes the notification`() {
        val mic = Mic()
        val session = runningTake(mic)
        val calls = mutableListOf<Int>()
        refuseMicrophone({ SecurityException("microphone") }, calls)
        recorder = Robolectric.buildService(RecordingService::class.java).create().get()
        idle()
        assertEquals(listOf(
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC), calls)
        assertEquals(StudioPhase.ERROR, session.state.value.phase)
        assertTrue(shadowOf(recorder).isStoppedBySelf)
    }
}
