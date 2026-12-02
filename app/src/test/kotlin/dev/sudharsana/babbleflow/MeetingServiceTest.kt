package dev.sudharsana.babbleflow

import android.Manifest
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var controller: StudioController
    private lateinit var library: VoiceRecordingStore
    private lateinit var mic: MeetingMic
    private var service: RecordingService? = null
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private val types = mutableListOf<Int>()
    private val notes = mutableListOf<android.app.Notification>()

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "meeting-svc-${UUID.randomUUID()}.db"), MeetingTestSupport.cipher()))
        library = MeetingTestSupport.library()
        mic = MeetingMic(library) { controller.state.value.sessionId }
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") },
            { StudioRoute(false, "m", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true },
            meetingStore = { MeetingTestSupport.meetings(app) }, recordings = { library }, visible = { true })
        runtimeField.set(null, controller)
        MeetingFlags.wakeLockEnabled = true
        RecordingService.foregroundStarter = { _, _, note, type -> types += type; notes += note }
    }
    @After fun cleanup() {
        MeetingFlags.wakeLockEnabled = false; RecordingService.foregroundStarter = null
        service?.onDestroy(); controller.close(); runtimeField.set(null, null)
    }
    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
    private fun runningMeeting(): RecordingService {
        assertEquals(MeetingStart.Started, controller.startMeeting())
        val running = Robolectric.buildService(RecordingService::class.java).create().get(); service = running; idle()
        return running
    }
    private fun lockHeld() = ShadowPowerManager.getLatestWakeLock()?.isHeld == true

    @Test fun `the notification reads Recording a meeting with Pause and End, and opens the Meeting screen`() {
        val running = runningMeeting()
        val notification = notes.last()
        assertEquals("Recording a meeting", notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("Pause", "End"), notification.actions.map { it.title.toString() })
        assertEquals(Routes.MEETING, shadowOf(notification.contentIntent).savedIntent.getStringExtra("screen"))
        running.onStartCommand(Intent().setAction("pause"), 0, 1); idle()
        val paused = notes.last()
        assertEquals("Meeting paused", paused.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("Resume", "End"), paused.actions.map { it.title.toString() })
    }
    @Test fun `End from the notification saves the meeting and the service uses only the microphone type`() {
        val running = runningMeeting()
        running.onStartCommand(Intent().setAction("stop"), 0, 2); assertEquals(1, mic.stops)
        mic.finish(); idle()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertTrue("types $types", types.isNotEmpty() && types.all { it == ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE })
        assertTrue(shadowOf(running).isStoppedBySelf)
    }
    @Test fun `a dictation notification is unchanged`() {
        controller.start(copyOnReady = true); controller.lock()
        val running = Robolectric.buildService(RecordingService::class.java).create().get(); service = running; idle()
        val notification = notes.last()
        assertEquals(listOf("Pause", "Stop & Transcribe"), notification.actions.map { it.title.toString() })
        assertFalse("a dictation take never holds the wake lock", lockHeld())
    }

    // ---- the wake lock, on every exit path ----
    @Test fun `the wake lock is held during a meeting only when the flag is on`() {
        MeetingFlags.wakeLockEnabled = false
        runningMeeting(); assertFalse(lockHeld()); assertNull(ShadowPowerManager.getLatestWakeLock())
    }
    @Test fun `exit by End releases the wake lock`() {
        val running = runningMeeting(); assertTrue(lockHeld())
        running.onStartCommand(Intent().setAction("stop"), 0, 2); mic.finish(); idle()
        assertFalse(lockHeld())
    }
    @Test fun `exit by a capture error releases the wake lock`() {
        runningMeeting(); assertTrue(lockHeld())
        mic.fail("Storage ran out. Your audio so far is kept."); idle()
        assertFalse(lockHeld())
    }
    @Test fun `exit by an Android timeout releases the wake lock and keeps the audio`() {
        val running = runningMeeting(); assertTrue(lockHeld())
        running.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        assertFalse(lockHeld()); assertEquals("a timeout ends the meeting like End, never discards it", 1, mic.stops); assertEquals(0, mic.cancels)
    }
    @Test fun `exit by the service being destroyed releases the wake lock and stops the meeting once`() {
        val running = runningMeeting(); assertTrue(lockHeld())
        running.onDestroy(); service = null
        assertFalse(lockHeld()); assertEquals(1, mic.stops)
    }
    @Test fun `exit by Android refusing the foreground start releases the wake lock`() {
        RecordingService.foregroundStarter = { _, _, _, _ -> throw SecurityException("no microphone from the background") }
        assertEquals(MeetingStart.Started, controller.startMeeting())
        val running = Robolectric.buildService(RecordingService::class.java).create().get(); service = running; idle()
        assertFalse(lockHeld())
    }
    @Test fun `exit by Android refusing a later notification update releases a lock that was held`() {
        val running = runningMeeting(); assertTrue(lockHeld())
        RecordingService.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("refused mid meeting") }
        running.onStartCommand(Intent().setAction("pause"), 0, 2); idle()
        assertFalse(lockHeld()); assertEquals("the meeting is stopped and kept", 1, mic.stops); assertEquals(0, mic.cancels)
    }
    @Test fun `a meeting service never asks for the data sync type, even when the microphone promotion is refused`() {
        val attempted = mutableListOf<Int>()
        RecordingService.foregroundStarter = { _, _, _, type -> attempted += type; throw SecurityException("no microphone from the background") }
        assertEquals(MeetingStart.Started, controller.startMeeting())
        val running = Robolectric.buildService(RecordingService::class.java).create().get(); service = running; idle()
        assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE), attempted)
        assertEquals("the meeting is kept, not discarded", 0, mic.cancels); assertEquals(1, mic.stops)
        assertTrue("the service ends itself; it was started with startService, so no startForeground promise is pending", shadowOf(running).isStoppedBySelf)
    }
    @Test fun `a dictation service still falls back to data sync when the microphone promotion is refused`() {
        val attempted = mutableListOf<Int>()
        RecordingService.foregroundStarter = { _, _, _, type -> attempted += type; if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) throw SecurityException("no") }
        controller.start(copyOnReady = true)
        val running = Robolectric.buildService(RecordingService::class.java).create().get(); service = running; idle()
        assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC), attempted)
    }
    @Test fun `a second service start does not leave an orphan lock behind`() {
        val running = runningMeeting(); assertTrue(lockHeld())
        running.onStartCommand(Intent().setAction("pause"), 0, 3); idle(); running.onStartCommand(Intent().setAction("pause"), 0, 4); idle()
        running.onStartCommand(Intent().setAction("stop"), 0, 5); mic.finish(); idle()
        assertFalse(lockHeld())
    }
}
