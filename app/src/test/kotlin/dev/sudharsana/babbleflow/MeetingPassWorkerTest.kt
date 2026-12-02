package dev.sudharsana.babbleflow

import android.app.NotificationManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** "When charging" posts a notification and starts nothing (ADR-011 section 3, D2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassWorkerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = MeetingTestSupport.key()
    private lateinit var meetings: MeetingStore
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun setup() {
        MeetingPassRuntime.resetForTest()
        runCatching { WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        meetings = MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.RECORDED, updatedAt = 1), 0)
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); MeetingPassRuntime.resetForTest() }

    @Test fun `the notification reads Charging and opens the Meeting screen, and nothing starts`() {
        assertTrue(MeetingChargingNotice.post(app, "m1"))
        val posted = shadowOf(manager).allNotifications.single()
        assertEquals("Charging · tap to find who spoke", posted.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(Routes.MEETING, shadowOf(posted.contentIntent).savedIntent.getStringExtra("screen"))
        assertNull("no service was started", shadowOf(app).nextStartedService)
        assertFalse(MeetingPassRuntime.state.value.running); assertNull(MeetingPassRuntime.take())
        assertEquals("the meeting is untouched", MeetingStatus.RECORDED, meetings.getMeeting("m1", 0)!!.status)
        assertEquals("the screen finds the meeting through the app's own setting, never an intent extra", "m1", app.appPrefs().getString(MeetingPassWorker.PENDING_PREF, null))
    }

    @Test fun `a meeting that is gone, running or already found gets no notification`() {
        assertFalse(MeetingChargingNotice.post(app, "nope"))
        for (status in listOf(MeetingStatus.FINDING, MeetingStatus.READY, MeetingStatus.RECORDING, MeetingStatus.INTERRUPTED)) {
            meetings.putMeeting(MeetingRecord("m1", status, updatedAt = 1), 0)
            assertFalse(status, MeetingChargingNotice.post(app, "m1"))
        }
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test fun `a failed meeting may be offered again`() {
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.FAILED, updatedAt = 1), 0)
        assertTrue(MeetingChargingNotice.post(app, "m1"))
    }

    @Test fun `the job is unique per meeting and needs charging`() {
        MeetingPassWorker.enqueue(app, "m1"); MeetingPassWorker.enqueue(app, "m1")
        val infos = WorkManager.getInstance(app).getWorkInfosForUniqueWork(MeetingPassWorker.uniqueName("m1")).get()
        assertEquals(1, infos.size)
        assertTrue(infos.single().constraints.requiresCharging())
        assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
        MeetingPassWorker.enqueue(app, "not an id!!")
        assertTrue(WorkManager.getInstance(app).getWorkInfosForUniqueWork(MeetingPassWorker.uniqueName("not an id!!")).get().isEmpty())
    }

    @Test fun `the worker file never names the service, the audio or a key`() {
        val source = java.io.File("src/main/kotlin/dev/sudharsana/babbleflow/MeetingPassWorker.kt").readText().lines().filter { !it.trimStart().startsWith("*") && !it.trimStart().startsWith("/**") && !it.trimStart().startsWith("//") }.joinToString("\n")
        for (forbidden in listOf("startForegroundService", "startService", "MeetingPassRuntime", "VoiceRecordingStore", "SecureKeyStorage", "speechChunks", "MeetingAudio")) {
            assertFalse("$forbidden must not appear in the worker", source.contains(forbidden))
        }
    }
}
