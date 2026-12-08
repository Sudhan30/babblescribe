package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** A speech flow that parks every part at [gate] and tells [onPart] when a part arrives, so the test can look at the wake lock at that moment. */
private class WakeGateSpeech(override val steps: List<SpeechStepInfo>, val gate: CompletableDeferred<Unit>, private val answer: PartResult? = null, private val onPart: () -> Unit = {}) : MeetingSpeech {
    override val runId = "run-wake"
    override var onBilledSend: () -> Unit = {}
    @Volatile var calls = 0
    override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
        onPart()
        calls++
        gate.await()
        return answer ?: PartResult.Text("x", listOf(TimedWord("hi", 500, 900)), "en", steps.first())
    }
    override fun restart() {}
    override fun trace() = emptyList<SpeechStepRow>()
}

private class WakeTurns : SpeakerEngine {
    override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome =
        SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 15_000), SpeakerTurn("s1", 15_000, 30_000)), 2)
}

/** Holds every step of the service job until the test runs it, so the test decides what happens before and after each step. */
private class WakeDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
    /** Runs the held steps, and the steps they hold in turn, until [done] is true. Never waits on a clock alone. */
    fun runUntil(what: String, done: () -> Boolean) {
        while (!done()) {
            val step = queue.poll(20_000, TimeUnit.MILLISECONDS)
            if (step == null) { fail("$what did not happen within 20 s"); return }
            step.run()
        }
    }
}

/**
 * The partial wake lock the meeting pass service holds for a pass (ADR-011 section 3): taken before the pass starts and given back on every way out.
 * The service runs on a dispatcher the test steps by hand, so "released" is checked at the moment each exit path is taken, not after the job ended.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassWakeLockTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = MeetingTestSupport.key()
    private lateinit var recordings: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private lateinit var dispatcher: WakeDispatcher
    private val jobs = mutableListOf<Job>()
    private val phone = SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)

    @Before fun setup() {
        MeetingPassRuntime.resetForTest()
        recordings = MeetingTestSupport.library(); meetings = MeetingTestSupport.meetings(app)
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingTestSupport.record(recordings, "m1", "saved", 30)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.RECORDED, updatedAt = 1), 0)
        MeetingPassService.foregroundStarter = { _, _, _, _ -> }
        dispatcher = WakeDispatcher(); MeetingPassService.dispatcherForTest = dispatcher
    }

    @After fun tearDown() {
        try {
            jobs.forEach { it.cancel() }
            jobs.forEach { j -> if (!j.isCompleted) dispatcher.runUntil("the service job ending") { j.isCompleted } }
        } finally {
            MeetingPassService.foregroundStarter = null; MeetingPassService.dispatcherForTest = null; MeetingPassRuntime.resetForTest(); TranscriptRepository.resetForTest()
        }
    }

    private fun deps(speech: MeetingSpeech) = PassDeps(
        recordings, meetings, RepositoryNotes(TranscriptRepository.get(app)),
        { listOf(SpeakerRouteStep(FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, WakeTurns())) },
        { SpeakerRoute({ true }, { true }, { false }, { true }) }, { speech }, { 0L },
        hasSpeech = { true }, peak = { 1000 }, abandoned = { MeetingPassRuntime.abandonedForTest() },
    )

    private fun parked(answer: PartResult? = null, open: Boolean = false, onPart: () -> Unit = {}) =
        WakeGateSpeech(listOf(phone), CompletableDeferred<Unit>().apply { if (open) complete(Unit) }, answer, onPart)

    /** Starts a pass the way a screen does and sends the intent the way Android does; returns the service controller. */
    private fun startPass(speech: WakeGateSpeech, speakers: Int = 2): org.robolectric.android.controller.ServiceController<MeetingPassService> {
        MeetingPassRuntime.depsFactory = { deps(speech) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", speakers), visible = { true }, starter = {}))
        val controller = Robolectric.buildService(MeetingPassService::class.java).create()
        controller.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 1)
        jobs += MeetingPassRuntime.jobForTest()!!
        return controller
    }

    private fun held(): PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()!!
    private fun job() = MeetingPassRuntime.jobForTest()!!

    @Test fun `the lock is held while the pass runs, with its own tag, and released when the pass finishes`() {
        val speech = parked()
        startPass(speech)
        dispatcher.runUntil("the pass reaching its speech step") { speech.calls == 1 }
        assertEquals("babblescribe:meeting-pass", shadowOf(held()).tag); assertTrue("held during the pass", held().isHeld)
        // A long meeting is covered: the cap is the data sync limit, not the share import's 3 hours.
        ShadowSystemClock.advanceBy(java.time.Duration.ofHours(3).plusMinutes(1)); assertTrue("still held after 3 hours", held().isHeld)
        val lock = held()
        speech.gate.complete(Unit)
        dispatcher.runUntil("the job ending") { job().isCompleted }
        assertTrue(MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertFalse("released when the pass finished", lock.isHeld)
    }

    @Test fun `the lock is released when the pass fails`() {
        val speech = parked(answer = PartResult.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "The model stopped."), open = true)
        startPass(speech)
        dispatcher.runUntil("the job ending") { job().isCompleted }
        assertTrue(MeetingPassRuntime.state.value.result is PassResult.Failed)
        assertEquals(1, speech.calls)
        assertFalse(held().isHeld)
    }

    @Test fun `the lock is released when the user cancels`() {
        val speech = parked()
        startPass(speech)
        dispatcher.runUntil("the pass reaching its speech step") { speech.calls == 1 }
        val lock = held(); assertTrue(lock.isHeld)
        MeetingPassRuntime.cancel()
        dispatcher.runUntil("the job ending") { job().isCompleted }
        assertFalse(MeetingPassRuntime.state.value.running)
        assertFalse("released after a Cancel", lock.isHeld)
    }

    @Test fun `the lock is given back the moment Android calls onTimeout`() {
        val speech = parked()
        val controller = startPass(speech)
        dispatcher.runUntil("the pass reaching its speech step") { speech.calls == 1 }
        val lock = held(); assertTrue(lock.isHeld)
        controller.get().onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        // The job has not taken a step since, so only onTimeout itself can have released it.
        assertFalse("released by onTimeout, without waiting for the job", lock.isHeld)
        dispatcher.runUntil("the job ending") { job().isCompleted }
        assertFalse(lock.isHeld)
    }

    @Test fun `the lock is given back the moment the service is destroyed`() {
        val speech = parked()
        val controller = startPass(speech)
        dispatcher.runUntil("the pass reaching its speech step") { speech.calls == 1 }
        val lock = held(); assertTrue(lock.isHeld)
        controller.destroy()
        assertFalse("released by onDestroy, without waiting for the job", lock.isHeld)
        dispatcher.runUntil("the job ending") { job().isCompleted }
        assertFalse(lock.isHeld)
    }

    /** The wake lock as it stood when a part arrived: the lock itself, whether it was held, its tag, and whether every earlier lock had been given back. */
    private class Snap(val lock: PowerManager.WakeLock, val held: Boolean, val tag: String?, val earlierHeld: List<Boolean>)

    @Test fun `each pass of one job takes the lock again, and none leaks into the next or is released before it`() {
        val snaps = mutableListOf<Snap>()
        val snap = { val l = ShadowPowerManager.getLatestWakeLock()!!; snaps += Snap(l, l.isHeld, shadowOf(l).tag, snaps.map { it.lock.isHeld }) }
        val first = parked(open = true, onPart = snap); val second = parked(open = true, onPart = snap)
        var passes = 0
        MeetingPassRuntime.depsFactory = { deps(if (passes++ == 0) first else second) }
        // The second request arrives in the window between the first pass ending and the job's loop taking the next one: the moment the first result is set.
        var requested = false
        val watcher = CoroutineScope(Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                if (!requested && !ui.running && ui.result is PassResult.Saved) {
                    requested = true
                    assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
                }
            }
        }
        try {
            assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
            val controller = Robolectric.buildService(MeetingPassService::class.java).create()
            controller.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 1)
            jobs += job()
            dispatcher.runUntil("the job ending") { job().isCompleted }
        } finally { watcher.cancel() }
        assertTrue("the second pass ran in the same job", requested)
        assertEquals("both passes ran their speech step", 2, snaps.size)
        assertTrue("held during the first pass", snaps[0].held); assertTrue("held during the second pass", snaps[1].held)
        assertEquals(listOf("babblescribe:meeting-pass", "babblescribe:meeting-pass"), snaps.map { it.tag })
        assertNotSame("the second pass took the lock again", snaps[0].lock, snaps[1].lock)
        assertEquals("the first pass's lock was given back before the second began", listOf(false), snaps[1].earlierHeld)
        assertEquals(2, meetings.listPasses("m1", 0).size)
        assertFalse(snaps[0].lock.isHeld); assertFalse(snaps[1].lock.isHeld)
    }
}
