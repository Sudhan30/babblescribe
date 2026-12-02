package dev.sudharsana.babbleflow

import android.content.Context
import android.os.StatFs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingRecordingTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var library: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    @Before fun setup() { library = MeetingTestSupport.library(); meetings = MeetingTestSupport.meetings(app) }
    @After fun reset() { MeetingFlags.wakeLockEnabled = false }

    // ---- the gate ----
    private fun gate(
        visible: Boolean = true, mic: Boolean = true, private: Boolean = false, history: Boolean = true,
        phase: StudioPhase = StudioPhase.IDLE, source: String = "studio", lease: Boolean = false, keyboard: Boolean = false,
    ) = MeetingGate.refusal(visible, mic, private, history, phase, source, lease, keyboard)

    @Test fun `a meeting starts when nothing is in the way`() = assertNull(gate())
    @Test fun `it refuses off the visible screen, without the microphone, in a private session and with history off`() {
        assertEquals(MeetingGate.NOT_VISIBLE, gate(visible = false))
        assertEquals(MeetingGate.NO_MICROPHONE, gate(mic = false))
        assertEquals(MeetingGate.PRIVATE_SESSION, gate(private = true))
        assertEquals(MeetingGate.HISTORY_OFF, gate(history = false))
    }
    @Test fun `it refuses while dictation or the keyboard holds the microphone, in plain words`() {
        assertEquals(MeetingGate.DICTATION, gate(phase = StudioPhase.RECORDING, source = "overlay"))
        assertEquals(MeetingGate.DICTATION, gate(phase = StudioPhase.RECORDING, source = "keyboard"))
        assertEquals(MeetingGate.DICTATION, gate(lease = true))
        assertEquals(MeetingGate.DICTATION, gate(keyboard = true))
        assertEquals(MeetingGate.BUSY, gate(phase = StudioPhase.RECORDING, source = "studio"))
        assertEquals(MeetingGate.BUSY, gate(phase = StudioPhase.PROCESSING, source = "studio"))
        assertNull(gate(phase = StudioPhase.READY)); assertNull(gate(phase = StudioPhase.ERROR))
    }
    @Test fun `every refusal sentence is plain text without dashes`() {
        listOf(MeetingGate.NOT_VISIBLE, MeetingGate.NO_MICROPHONE, MeetingGate.PRIVATE_SESSION, MeetingGate.HISTORY_OFF, MeetingGate.BUSY, MeetingGate.DICTATION,
            MeetingGate.NO_STORE, MeetingCapture.CANNOT_CONTINUE, MeetingLimits.LIMIT_MESSAGE).forEach { text ->
            assertTrue(text, text.none { it == '-' || it == '–' || it == '—' }); assertTrue(text, text.endsWith(".") || text == MeetingLimits.LIMIT_MESSAGE)
        }
    }

    // ---- space and limits ----
    @Test fun `the space line says how long the free storage records`() {
        val reserve = Problems.MIN_FREE_BYTES
        fun line(seconds: Long) = MeetingSpace.line(app, reserve + seconds * MeetingSpace.BYTES_PER_SECOND)
        assertEquals("About 3 h 40 min of space", line(3 * 3600 + 40 * 60 + 59))
        assertEquals("About 45 min of space", line(45 * 60))
        assertEquals("About 2 h of space", line(2 * 3600 + 120))
        assertEquals("Space for the full 4 hours", line(4 * 3600))
        assertEquals("Space for the full 4 hours", MeetingSpace.line(app, Long.MAX_VALUE))
        assertTrue(MeetingSpace.line(app, reserve + 5 * 60 * MeetingSpace.BYTES_PER_SECOND).startsWith("Not enough space"))
        assertTrue(MeetingSpace.line(app, 0).startsWith("Not enough space"))
    }
    @Test fun `the free space is a real StatFs reading of the recording volume`() {
        val dir = app.noBackupFilesDir.apply { mkdirs() }
        ShadowStatFs.registerStats(dir.path, 1_000_000, 900_000, 800_000)
        assertEquals(StatFs(dir.path).availableBytes, MeetingSpace.freeBytes(app))
        assertEquals(800_000L * StatFs(dir.path).blockSizeLong, MeetingSpace.freeBytes(app))
        ShadowStatFs.registerStats(dir.path, 1_000_000, 900_000, 100)
        assertEquals(100L * StatFs(dir.path).blockSizeLong, MeetingSpace.freeBytes(app))
        ShadowStatFs.reset()
    }
    @Test fun `the four hour stop is at exactly four hours of frames`() {
        assertEquals(4L * 3600 * 16000, MeetingLimits.maxFrames(16000))
        assertEquals(4L * 3600 * 48000, MeetingLimits.maxFrames(48000))
        assertFalse(MeetingLimits.reached(MeetingLimits.maxFrames(16000) - 1, 16000)); assertTrue(MeetingLimits.reached(MeetingLimits.maxFrames(16000), 16000))
    }
    @Test fun `capture asks for 16 kHz first and a continued meeting only for its own rate`() {
        assertEquals(listOf(16000, 48000, 44100, 32000), MeetingCapture().rates())
        assertEquals(listOf(48000), MeetingCapture(48000).rates())
    }

    // ---- reopen ----
    @Test fun `reopen accepts only an interrupted recording with the same rate`() {
        MeetingTestSupport.record(library, "m1", "interrupted")
        assertNull("another rate", library.reopen("m1", 48000))
        assertEquals("interrupted", library.get("m1").status)
        val reopened = library.reopen("m1", 16000)!!
        assertEquals("recording", reopened.status); assertEquals("recording", library.get("m1").status)
        assertNull("now running", library.reopen("m1", 16000))
        MeetingTestSupport.record(library, "m2", "saved"); assertNull("finished", library.reopen("m2", 16000))
        MeetingTestSupport.record(library, "m3", "complete"); assertNull(library.reopen("m3", 16000))
        assertNull("missing", library.reopen("nope", 16000))
    }
    @Test fun `a reopened recording appends after its existing audio`() {
        MeetingTestSupport.record(library, "m1", "interrupted", seconds = 3)
        library.reopen("m1", 16000)
        library.append("m1", MeetingTestSupport.pcm(2))
        val record = library.get("m1"); assertEquals(5_000L, record.durationMs); assertEquals(4, record.chunks)
        assertTrue(library.lastAudioWriteAt("m1") > 0); assertEquals(0L, library.lastAudioWriteAt("nope"))
    }

    // ---- the sweep ----
    private fun meeting(id: String, status: String, gaps: List<MeetingGap> = emptyList()) = MeetingRecord(id, status, 1, gaps).also { assertEquals(MeetingWrite.Saved, meetings.putMeeting(it, 0)) }
    @Test fun `the sweep marks a stale recording interrupted and keeps its audio`() {
        MeetingTestSupport.record(library, "m1", "recording", seconds = 120); meeting("m1", MeetingStatus.RECORDING, listOf(MeetingGap(5, 6)))
        val stopped = MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_099)
        assertEquals(listOf("m1"), stopped.map { it.id })
        assertEquals("interrupted", library.get("m1").status); assertEquals(120_000L, library.get("m1").durationMs)
        val row = meetings.getMeeting("m1", 0)!!; assertEquals(MeetingStatus.INTERRUPTED, row.status); assertEquals(1_000_099L, row.updatedAt); assertEquals(listOf(MeetingGap(5, 6)), row.gaps)
    }
    @Test fun `the sweep leaves the live session, finished meetings and ordinary recordings alone`() {
        MeetingTestSupport.record(library, "live", "recording"); meeting("live", MeetingStatus.RECORDING)
        MeetingTestSupport.record(library, "done", "saved"); meeting("done", MeetingStatus.RECORDED)
        MeetingTestSupport.record(library, "dictation", "recording")   // no meeting row
        assertTrue(MeetingSweep.reconcile(library, meetings, 0, { "live" }, 1_000_099).isEmpty())
        assertEquals("recording", library.get("live").status); assertEquals(MeetingStatus.RECORDING, meetings.getMeeting("live", 0)!!.status)
        assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("done", 0)!!.status); assertEquals("recording", library.get("dictation").status)
    }
    @Test fun `the sweep treats a library already marked interrupted the same way`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meeting("m1", MeetingStatus.RECORDING)
        assertEquals(1, MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_099).size)
        assertEquals(MeetingStatus.INTERRUPTED, meetings.getMeeting("m1", 0)!!.status)
    }
    @Test fun `the sweep removes a meeting that never captured audio and records one whose audio was finished`() {
        library.create("empty", 16000); meeting("empty", MeetingStatus.RECORDING)
        MeetingTestSupport.record(library, "finished", "saved"); meeting("finished", MeetingStatus.RECORDING)
        assertTrue(MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_099).isEmpty())
        assertNull(meetings.getMeeting("empty", 0)); assertFalse(library.exists("empty"))
        assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("finished", 0)!!.status)
    }
    @Test fun `the sweep reads the live session again for every entry, so a meeting that starts meanwhile is left alone`() {
        MeetingTestSupport.record(library, "a", "recording"); meeting("a", MeetingStatus.RECORDING)
        MeetingTestSupport.record(library, "b", "recording"); meeting("b", MeetingStatus.RECORDING)
        val order = library.entries().map { it.id }
        var calls = 0
        val stopped = MeetingSweep.reconcile(library, meetings, 0, { if (calls++ == 0) "" else order[1] }, 1_000_099)
        assertEquals("only the first entry, read before the Start", listOf(order[0]), stopped.map { it.id })
        assertEquals("recording", library.get(order[1]).status); assertEquals(MeetingStatus.RECORDING, meetings.getMeeting(order[1], 0)!!.status)
    }
    @Test fun `the sweep skips a meeting row written in the last few seconds`() {
        MeetingTestSupport.record(library, "fresh", "recording"); meetings.putMeeting(MeetingRecord("fresh", MeetingStatus.RECORDING, 1_000_000 - 5_000), 0)
        MeetingTestSupport.record(library, "old", "recording"); meetings.putMeeting(MeetingRecord("old", MeetingStatus.RECORDING, 1_000_000 - 20_000), 0)
        assertEquals(listOf("old"), MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_000).map { it.id })
        assertEquals("recording", library.get("fresh").status)
    }
    @Test fun `the sweep repairs a recording left recording under an interrupted meeting row`() {
        // what a failed Continue used to leave: neither offered, nor finishable, nor synced
        MeetingTestSupport.record(library, "m1", "recording"); meeting("m1", MeetingStatus.INTERRUPTED)
        assertNull(MeetingSweep.pending(library, meetings, 0)); assertFalse(MeetingSweep.finish(library, meetings, 0, "m1", 5))
        assertEquals(listOf("m1"), MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_099).map { it.id })
        assertEquals("interrupted", library.get("m1").status); assertEquals("m1", MeetingSweep.pending(library, meetings, 0)?.id)
        assertTrue(MeetingSweep.finish(library, meetings, 0, "m1", 6))
    }
    @Test fun `the pause limit is two hours and the four hour message says recording`() {
        assertEquals(2L * 3_600_000, MeetingLimits.MAX_PAUSE_MS)
        assertTrue(MeetingLimits.LIMIT_MESSAGE.contains("4 hours of recording")); assertTrue(MeetingLimits.PAUSE_LIMIT_MESSAGE.contains("2 hour pause"))
    }
    /** A context that records how the service was started, and can refuse. */
    private class StartRecorder(base: Context, val refuse: RuntimeException? = null) : android.content.ContextWrapper(base) {
        val calls = mutableListOf<String>()
        override fun startService(service: android.content.Intent): android.content.ComponentName? { calls += "startService"; refuse?.let { throw it }; return null }
        override fun startForegroundService(service: android.content.Intent): android.content.ComponentName? { calls += "startForegroundService"; refuse?.let { throw it }; return null }
    }
    private fun mic(order: MutableList<String>, startFails: Exception? = null) = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { startFails?.let { throw it }; order += "capture" }
        override fun stop() { order += "stop" }; override fun cancel() { order += "cancel" }
    }
    @Test fun `a meeting service starts with plain startService, never startForegroundService`() {
        val context = StartRecorder(app); startMeetingService(context)
        assertEquals(listOf("startService"), context.calls)
    }
    @Test fun `a start Android refuses becomes ForegroundStartRefused`() {
        assertThrows(ForegroundStartRefused::class.java) { startMeetingService(StartRecorder(app, IllegalStateException("not allowed from the background"))) }
        assertThrows(ForegroundStartRefused::class.java) { startMeetingService(StartRecorder(app, SecurityException("no microphone"))) }
    }
    @Test fun `a meeting opens the microphone first and starts the service only after it`() {
        val order = mutableListOf<String>(); val context = StartRecorder(app)
        startMeetingCapture(mic(order), context, { order += "refused" }, { _, _ -> }, {}, {})
        assertEquals(listOf("capture"), order); assertEquals(listOf("startService"), context.calls)
    }
    @Test fun `a capture that cannot start never starts the service`() {
        val order = mutableListOf<String>(); val context = StartRecorder(app)
        assertThrows(LowStorage::class.java) { startMeetingCapture(mic(order, LowStorage(Problems.LOW_STORAGE_START)), context, { order += "refused" }, { _, _ -> }, {}, {}) }
        assertTrue(order.isEmpty()); assertTrue(context.calls.isEmpty())
    }
    @Test fun `a refused service start is handed on and the capture is never cancelled`() {
        val order = mutableListOf<String>(); val context = StartRecorder(app, IllegalStateException("background"))
        startMeetingCapture(mic(order), context, { order += "refused:${it.message}" }, { _, _ -> }, {}, {})
        assertEquals(listOf("capture", "refused:${ForegroundStartRefused.MESSAGE}"), order)
    }
    @Test fun `a row dated far in the future, from a clock set back, is stale`() {
        MeetingTestSupport.record(library, "soon", "recording"); meetings.putMeeting(MeetingRecord("soon", MeetingStatus.RECORDING, 1_000_000 + 5 * 60_000), 0)
        MeetingTestSupport.record(library, "wrong", "recording"); meetings.putMeeting(MeetingRecord("wrong", MeetingStatus.RECORDING, 1_000_000 + 11 * 60_000), 0)
        assertEquals(listOf("wrong"), MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_000).map { it.id })
        assertEquals("recording", library.get("soon").status); assertEquals("interrupted", library.get("wrong").status)
    }
    @Test fun `a row written after the sweep read the clock counts as fresh`() {
        MeetingTestSupport.record(library, "later", "recording"); meetings.putMeeting(MeetingRecord("later", MeetingStatus.RECORDING, 1_000_000 + 5_000), 0)
        assertTrue(MeetingSweep.reconcile(library, meetings, 0, { "" }, 1_000_000).isEmpty()); assertEquals("recording", library.get("later").status)
    }
    @Test fun `finish closes an interrupted meeting and refuses anything else`() {
        MeetingTestSupport.record(library, "m1", "interrupted"); meeting("m1", MeetingStatus.INTERRUPTED)
        assertTrue(MeetingSweep.finish(library, meetings, 0, "m1", 7))
        assertEquals("saved", library.get("m1").status); assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("m1", 0)!!.status)
        assertFalse("already closed", MeetingSweep.finish(library, meetings, 0, "m1", 8))
        assertFalse("not an id", MeetingSweep.finish(library, meetings, 0, "../x", 8)); assertFalse("unknown", MeetingSweep.finish(library, meetings, 0, "nope", 8))
    }
    @Test fun `the screen offers the newest interrupted meeting only`() {
        MeetingTestSupport.record(library, "old", "interrupted"); meeting("old", MeetingStatus.INTERRUPTED)
        MeetingTestSupport.record(library, "plain", "interrupted")   // an ordinary interrupted recording
        assertEquals("old", MeetingSweep.pending(library, meetings, 0)?.id)
        MeetingSweep.finish(library, meetings, 0, "old", 1); assertNull(MeetingSweep.pending(library, meetings, 0))
    }

    // ---- the wake lock ----
    @Test fun `the wake lock does nothing while the flag is off`() {
        val lock = MeetingWakeLock(app); lock.acquire()
        assertFalse(lock.held); assertNull(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock())
    }
    @Test fun `with the flag on it holds a partial lock and releases it, however often release is called`() {
        MeetingFlags.wakeLockEnabled = true
        val lock = MeetingWakeLock(app); lock.acquire(); lock.acquire()
        assertTrue(lock.held)
        val system = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(system.isHeld)
        lock.release(); lock.release()
        assertFalse(lock.held); assertFalse(system.isHeld)
    }
    @Test fun `the wake lock is off by default and its timeout is four hours and five minutes`() {
        assertFalse(MeetingFlags.wakeLockEnabled)
        assertEquals(4L * 3_600_000 + 5 * 60_000, MeetingWakeLock.TIMEOUT_MS)
    }
}
