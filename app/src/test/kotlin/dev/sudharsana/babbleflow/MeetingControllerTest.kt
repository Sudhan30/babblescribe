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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingControllerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var library: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private lateinit var controller: StudioController
    private lateinit var mic: MeetingMic
    private var speechCalls = 0
    private var clock = 1_000_000L
    private var visible = true
    private var micAllowed = true
    private var storeUp = true
    private val route = StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true))

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "meeting-ctl-${UUID.randomUUID()}.db"), MeetingTestSupport.cipher()))
        library = MeetingTestSupport.library(); meetings = MeetingTestSupport.meetings(app)
        mic = MeetingMic(library) { controller.state.value.sessionId }
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> speechCalls++; StudioText("x") }, { route }, { micAllowed },
            meetingStore = { if (storeUp) meetings else null }, recordings = { library }, visible = { visible }, now = { clock })
    }
    @After fun close() { controller.close(); RecordingLease.release("none") }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun row(id: String) = meetings.getMeeting(id, repo.policy().epoch)
    private fun begin(): String { assertEquals(MeetingStart.Started, controller.startMeeting()); idle(); return controller.state.value.sessionId }

    @Test fun `a meeting records, and after End it is saved with no speech call and the controller is idle`() {
        val id = begin()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase); assertEquals("meeting", controller.state.value.source)
        assertEquals(MeetingStatus.RECORDING, row(id)!!.status)
        controller.stop(); assertEquals(1, mic.stops)
        assertTrue("saving is shown while the audio is finalized", controller.state.value.saving)
        mic.finish(); idle()
        assertEquals(0, speechCalls); assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals(MeetingStatus.RECORDED, row(id)!!.status); assertEquals(10_000L, library.get(id).durationMs)
        val result = controller.state.value.meeting!!; assertEquals(id, result.noteId); assertEquals(MeetingStatus.RECORDED, result.status); assertTrue(result.detailsSaved)
        assertTrue(result.message.contains("saved on this phone")); assertTrue(kotlinx.coroutines.runBlocking { repo.entries() }.isEmpty())
        // dictation works again at once
        controller.start(); assertEquals(StudioPhase.RECORDING, controller.state.value.phase); assertEquals("studio", controller.state.value.source)
    }
    @Test fun `a quick tap lock never marks a meeting, so silence cannot end it`() {
        begin(); controller.lockByTap(); idle()
        assertFalse(controller.state.value.lockedByTap)
    }
    @Test fun `it never asks any speech step to transcribe, whatever the audio`() {
        begin(); controller.stop(); mic.finish(seconds = 30); idle(); idle()
        assertEquals(0, speechCalls)
    }
    @Test fun `a private session refuses and nothing starts`() {
        controller.privateSession(true)
        assertEquals(MeetingStart.Refused(MeetingGate.PRIVATE_SESSION), controller.startMeeting())
        assertEquals(0, mic.starts); assertEquals(StudioPhase.IDLE, controller.state.value.phase); assertTrue(library.entries().isEmpty())
    }
    @Test fun `turned off history refuses`() {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(MeetingStart.Refused(MeetingGate.HISTORY_OFF), controller.startMeeting()); assertEquals(0, mic.starts)
    }
    @Test fun `only a visible screen can start one`() {
        visible = false
        assertEquals(MeetingStart.Refused(MeetingGate.NOT_VISIBLE), controller.startMeeting()); assertEquals(0, mic.starts)
        micAllowed = false; visible = true
        assertEquals(MeetingStart.Refused(MeetingGate.NO_MICROPHONE), controller.startMeeting())
    }
    @Test fun `dictation holding the microphone refuses without touching the take`() {
        controller.start(); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        val before = controller.state.value; val starts = mic.starts
        assertEquals(MeetingStart.Refused(MeetingGate.BUSY), controller.startMeeting())
        assertEquals(before, controller.state.value); assertEquals(starts, mic.starts); assertEquals(0, mic.stops); assertEquals(0, mic.cancels)
    }
    @Test fun `the overlay or keyboard taking the microphone refuses with the dictation message`() {
        controller.start(fromOverlay = true)
        assertEquals(MeetingStart.Refused(MeetingGate.DICTATION), controller.startMeeting())
        controller.cancel()
        controller.start(source = "keyboard")
        assertEquals(MeetingStart.Refused(MeetingGate.DICTATION), controller.startMeeting())
        controller.cancel()
        assertTrue(RecordingLease.acquire("overlay-1"))
        try { assertEquals(MeetingStart.Refused(MeetingGate.DICTATION), controller.startMeeting()) } finally { RecordingLease.release("overlay-1") }
    }
    @Test fun `a finished or discarded keyboard take lets a meeting start, a live one does not`() {
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        try {
            controller.start(source = "keyboard")
            VoiceKeyboardPresence.ownedSession = controller.state.value.sessionId
            assertEquals(MeetingStart.Refused(MeetingGate.DICTATION), controller.startMeeting())
            controller.cancel()
            // The keyboard keeps its session id after the take ends.
            assertEquals(MeetingStart.Started, controller.startMeeting())
            controller.stop(); mic.finish(); idle()
            controller.start(source = "keyboard")
            VoiceKeyboardPresence.ownedSession = controller.state.value.sessionId
            controller.stop(); mic.finish(); idle()
            repeat(500) { if (controller.state.value.phase == StudioPhase.PROCESSING) { Thread.sleep(10); idle() } }
            assertEquals(StudioPhase.READY, controller.state.value.phase)
            assertNotEquals(MeetingStart.Refused(MeetingGate.DICTATION), controller.startMeeting())
        } finally { VoiceKeyboardPresence.ownedSession = null }
    }
    @Test fun `a start that fails leaves no row, no recording and an idle controller`() {
        mic.startFailure = LowStorage(Problems.LOW_STORAGE_START)
        val result = controller.startMeeting()
        assertEquals(MeetingStart.Refused(Problems.LOW_STORAGE_START), result)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase); assertNull(controller.state.value.meeting)
        assertTrue(library.entries().isEmpty()); assertEquals(0, meetings.sweep(emptySet(), emptySet(), repo.policy().epoch))
        mic.startFailure = ForegroundStartRefused(); assertEquals(MeetingStart.Refused(ForegroundStartRefused.MESSAGE), controller.startMeeting())
        mic.startFailure = null; assertEquals(MeetingStart.Started, controller.startMeeting())
    }
    @Test fun `nothing captured removes the meeting row`() {
        val id = begin(); controller.stop(); mic.fail("No audio was captured"); idle()
        assertNull(row(id)); assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals("No audio was captured", controller.state.value.meeting!!.message); assertNull(controller.state.value.meeting!!.noteId)
        assertFalse(controller.state.value.meeting!!.detailsSaved)
    }
    @Test fun `a meeting whose details could not be written keeps its note and says so, without claiming the details are saved`() {
        val id = begin(); controller.stop(); storeUp = false; mic.finish(); idle()
        val result = controller.state.value.meeting!!
        assertEquals("the audio is still kept as a note", id, result.noteId); assertEquals(MeetingStatus.RECORDED, result.status)
        assertFalse(result.detailsSaved); assertEquals(app.getString(R.string.studio_meeting_details_unsaved), result.message)
    }
    @Test fun `a microphone that stopped mid meeting ends interrupted and is offered for continuing`() {
        val id = begin(); mic.finish(status = "interrupted", message = "Microphone interrupted; the captured audio has been kept."); idle()
        assertEquals(MeetingStatus.INTERRUPTED, row(id)!!.status); assertEquals("interrupted", library.get(id).status)
        assertEquals(MeetingStatus.INTERRUPTED, controller.state.value.meeting!!.status)
        assertTrue("the details are written, but the status is not RECORDED, so the screen does not show the saved layout", controller.state.value.meeting!!.detailsSaved)
        assertEquals(id, MeetingSweep.pending(library, meetings, repo.policy().epoch)?.id)
    }
    @Test fun `the four hour stop message is kept as the result`() {
        val id = begin(); mic.finish(message = MeetingLimits.LIMIT_MESSAGE); idle()
        assertEquals(MeetingLimits.LIMIT_MESSAGE, controller.state.value.meeting!!.message); assertEquals(MeetingStatus.RECORDED, row(id)!!.status)
    }
    @Test fun `pausing records a gap on the meeting clock that survives to the saved meeting`() {
        val id = begin()
        controller.pauseResume(); assertEquals(1, mic.pauses); assertTrue(controller.state.value.paused)
        clock += 20_000; controller.pauseResume(); assertEquals(1, mic.resumes)
        assertEquals(listOf(MeetingGap(1000, 20_000)), row(id)!!.gaps)   // written at Resume, so a later kill keeps it
        clock += 5_000; controller.pauseResume(); clock += 7_000      // paused again, and End while paused
        controller.stop(); mic.finish(); idle()
        assertEquals(listOf(MeetingGap(1000, 20_000), MeetingGap(1000, 7_000)), row(id)!!.gaps)
    }
    @Test fun `no cancel path discards a meeting`() {
        val id = begin(); controller.cancel()
        assertEquals(0, mic.cancels); assertEquals(1, mic.stops)
        mic.finish(); idle(); assertEquals("saved", library.get(id).status); assertEquals(MeetingStatus.RECORDED, row(id)!!.status)
    }
    @Test fun `continuing reopens the same recording and keeps its gaps`() {
        MeetingTestSupport.record(library, "m1", "interrupted", seconds = 120)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1, listOf(MeetingGap(3, 4))), repo.policy().epoch)
        assertEquals(MeetingStart.Started, controller.startMeeting("m1")); idle()
        assertEquals("m1", controller.state.value.sessionId); assertEquals(121_000L, controller.state.value.durationMs)
        assertEquals(MeetingStatus.RECORDING, row("m1")!!.status); assertEquals(listOf(MeetingGap(3, 4)), row("m1")!!.gaps.take(1))
        controller.stop(); mic.finish(); idle()
        assertEquals(MeetingStatus.RECORDED, row("m1")!!.status); assertEquals(130_000L, library.get("m1").durationMs)
    }
    @Test fun `continuing refuses a finished meeting, an unknown one, and a bad id`() {
        MeetingTestSupport.record(library, "done", "saved"); meetings.putMeeting(MeetingRecord("done", MeetingStatus.RECORDED, 1), repo.policy().epoch)
        MeetingTestSupport.record(library, "plain", "interrupted")   // interrupted, but not a meeting
        for (id in listOf("done", "plain", "nope", "../x")) {
            assertEquals(id, MeetingStart.Refused(MeetingCapture.CANNOT_CONTINUE), controller.startMeeting(id))
        }
        assertEquals(0, mic.starts); assertEquals("saved", library.get("done").status)
    }
    @Test fun `Finish then Continue refuses the continue and nothing records`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        assertTrue(MeetingSweep.finish(library, meetings, repo.policy().epoch, "m1", 5))
        assertEquals(MeetingStart.Refused(MeetingCapture.CANNOT_CONTINUE), controller.startMeeting("m1"))
        assertEquals(0, mic.starts); assertEquals(MeetingStatus.RECORDED, row("m1")!!.status); assertEquals("saved", library.get("m1").status)
    }
    @Test fun `Continue then Finish refuses the finish and the meeting keeps recording`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        assertEquals(MeetingStart.Started, controller.startMeeting("m1")); idle()
        assertFalse(MeetingSweep.finish(library, meetings, repo.policy().epoch, "m1", 5))
        assertEquals(MeetingStatus.RECORDING, row("m1")!!.status); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        controller.stop(); mic.finish(); idle()
    }
    @Test fun `a double Finish closes the meeting once, from two threads too`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        val epoch = repo.policy().epoch
        val wins = java.util.concurrent.atomic.AtomicInteger()
        val go = java.util.concurrent.CountDownLatch(1)
        val threads = List(4) { Thread { go.await(); if (MeetingSweep.finish(library, meetings, epoch, "m1", 5)) wins.incrementAndGet() } }
        threads.forEach { it.start() }; go.countDown(); threads.forEach { it.join(10_000) }
        assertEquals(1, wins.get()); assertEquals(MeetingStatus.RECORDED, row("m1")!!.status)
    }
    @Test fun `a failed continue puts the meeting back to interrupted`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        mic.startFailure = IllegalStateException("Microphone is unavailable")
        assertTrue(controller.startMeeting("m1") is MeetingStart.Refused)
        assertEquals(MeetingStatus.INTERRUPTED, row("m1")!!.status); assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }
    @Test fun `a continue that fails after the recording was reopened puts the recording back to interrupted`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        mic.onStart = { library.update(library.get("m1").copy(status = "recording")) }   // the capture reopened it, then failed
        mic.startFailure = IllegalStateException("Microphone did not start")
        assertTrue(controller.startMeeting("m1") is MeetingStart.Refused)
        assertEquals("interrupted", library.get("m1").status); assertEquals(MeetingStatus.INTERRUPTED, row("m1")!!.status)
        assertEquals("m1", MeetingSweep.pending(library, meetings, repo.policy().epoch)?.id)
        assertTrue(MeetingSweep.finish(library, meetings, repo.policy().epoch, "m1", 5))
    }
    @Test fun `Android refusing the service start keeps every earlier second of a continued meeting`() {
        MeetingTestSupport.record(library, "m1", "interrupted", seconds = 120); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        assertEquals(MeetingStart.Started, controller.startMeeting("m1")); idle()
        controller.startRefused(ForegroundStartRefused())
        assertEquals("never cancelled, which would delete the recording", 0, mic.cancels); assertEquals(1, mic.stops)
        mic.finish(seconds = 1); idle()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        val record = library.get("m1"); assertEquals("interrupted", record.status); assertEquals(121_000L, record.durationMs)
        assertEquals(MeetingStatus.INTERRUPTED, row("m1")!!.status)
        val result = controller.state.value.meeting!!; assertEquals(ForegroundStartRefused.MESSAGE, result.message); assertEquals("m1", result.noteId)
        // the screen can start again and offers Done
        val ui = meetingUi(controller.state.value, true, "", "2 min kept", "")
        assertEquals(StudioPhase.IDLE, ui.phase); assertNotNull(ui.finished)
        assertEquals("m1", MeetingSweep.pending(library, meetings, repo.policy().epoch)?.id)
    }
    @Test fun `Android refusing the service start of a new meeting with no audio leaves nothing behind`() {
        val id = begin(); controller.startRefused(ForegroundStartRefused()); assertEquals(0, mic.cancels)
        mic.fail("No audio was captured"); idle()
        assertNull(row(id)); assertEquals(StudioPhase.IDLE, controller.state.value.phase); assertEquals(ForegroundStartRefused.MESSAGE, controller.state.value.meeting!!.message)
    }
    private fun pass(d: java.time.Duration) { clock += d.toMillis(); shadowOf(Looper.getMainLooper()).idleFor(d) }
    @Test fun `a meeting paused for two hours ends and keeps its audio`() {
        val id = begin(); controller.pauseResume(); assertTrue(controller.state.value.paused)
        pass(java.time.Duration.ofMinutes(119)); assertEquals(0, mic.stops)
        pass(java.time.Duration.ofMinutes(2)); assertEquals(1, mic.stops)
        mic.finish(); idle()
        assertEquals(MeetingLimits.PAUSE_LIMIT_MESSAGE, controller.state.value.meeting!!.message); assertEquals(MeetingStatus.RECORDED, row(id)!!.status); assertEquals("saved", library.get(id).status)
    }
    @Test fun `the limit is the wall clock, so a pause that outlasted it while the phone slept ends at the next look`() {
        begin(); controller.pauseResume()
        clock += java.time.Duration.ofHours(5).toMillis()   // deep sleep: no coroutine tick ran
        assertEquals(0, mic.stops)
        controller.checkPauseLimit(); assertEquals(1, mic.stops)
        controller.checkPauseLimit(); assertEquals("only once", 1, mic.stops)
    }
    @Test fun `the first tick after waking from sleep ends a pause that is too long`() {
        begin(); controller.pauseResume()
        clock += java.time.Duration.ofHours(3).toMillis()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(61)); assertEquals(1, mic.stops)
    }
    @Test fun `resuming after the limit ends the meeting instead of resuming`() {
        val id = begin(); controller.pauseResume(); clock += java.time.Duration.ofHours(3).toMillis()
        controller.pauseResume(); assertEquals(1, mic.stops); assertEquals("the microphone is not reopened for a moment first", 0, mic.resumes); assertTrue(controller.state.value.saving); assertFalse(controller.state.value.paused)
        mic.finish(); idle(); assertEquals(MeetingLimits.PAUSE_LIMIT_MESSAGE, controller.state.value.meeting!!.message); assertEquals(MeetingStatus.RECORDED, row(id)!!.status)
    }
    @Test fun `checking the limit does nothing when not paused or not a meeting`() {
        begin(); controller.checkPauseLimit(); assertEquals(0, mic.stops)
        controller.stop(); mic.finish(); idle(); controller.checkPauseLimit(); assertEquals(1, mic.stops)
    }
    @Test fun `resuming before the limit cancels it`() {
        begin(); controller.pauseResume(); pass(java.time.Duration.ofMinutes(90))
        controller.pauseResume(); pass(java.time.Duration.ofHours(4))
        assertEquals(0, mic.stops); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }
    @Test fun `the gap before a continue is the time since the last saved audio`() {
        MeetingTestSupport.record(library, "m1", "interrupted", seconds = 60); meetings.putMeeting(MeetingRecord("m1", MeetingStatus.INTERRUPTED, 1), repo.policy().epoch)
        clock = library.lastAudioWriteAt("m1") + 90_000
        controller.startMeeting("m1")
        assertEquals(listOf(MeetingGap(60_000, 90_000)), row("m1")!!.gaps)
    }
}
