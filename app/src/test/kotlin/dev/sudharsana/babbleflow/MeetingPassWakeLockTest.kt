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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

/**
 * A phone model whose first load parks on [release] after it has started, so a test can end a pass while the model is still loading.
 * [inMemory] counts models that are loaded and not yet closed; [opened] counts the sessions a pass opened.
 */
private class LateModel {
    val started = CountDownLatch(1); val release = CountDownLatch(1)
    val loads = AtomicInteger(); val opened = AtomicInteger(); val own = AtomicInteger(); val inMemory = AtomicInteger()
    private val transcriber = object : SpeechTranscriber {
        override fun close() { inMemory.decrementAndGet() }
        override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean) =
            LocalTranscriber.Recognition("hello there", "en", listOf("\u2581hello", "\u2581there"), floatArrayOf(1.5f, 2.0f), floatArrayOf(0.4f, 0.4f))
    }
    /** What the session's loader does: the first load parks until released. */
    fun load(): AutoCloseable { if (loads.incrementAndGet() == 1) { started.countDown(); release.await() }; inMemory.incrementAndGet(); return transcriber }
}

/** A speaker step that notes when it starts, the model state it found, and the wake lock the pass held at that moment. */
private class NotingTurns(private val model: LateModel, private val onLabel: () -> Unit = {}) : SpeakerEngine {
    override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
    @Volatile var started = false; @Volatile var inMemoryAtStart = -1; @Volatile var lateAtStart = true
    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
        inMemoryAtStart = model.inMemory.get(); lateAtStart = PhoneEngine.Session.anyLate(); started = true; onLabel()
        return SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 15_000), SpeakerTurn("s1", 15_000, 30_000)), 2)
    }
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
            // Each step runs on its own thread and is waited for with a limit, so a pass that blocks where it must not (a cancel that waits for a model load)
            // fails the test in 20 s instead of hanging it.
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val worker = Thread { try { step.run() } catch (t: Throwable) { failure.set(t) } }.apply { isDaemon = true; start() }
            worker.join(20_000)
            if (worker.isAlive) { fail("$what: a step of the job was still running after 20 s (it blocked)"); return }
            failure.get()?.let { throw it }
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

    private val model = LateModel()

    @After fun tearDown() {
        model.release.countDown()   // never leave the shared load thread parked, whatever the test did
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

    // ---- a cancel while the phone model is still loading ----

    /** The real production speech flow over a fake phone model whose load parks on [LateModel.release]; the opener is the one the capture uses (the meeting tag and cap). */
    private fun realSpeech(): RoutedMeetingSpeech {
        val engine = PhoneEngine(app, "phone-model", { 1 }) { _, _, _ -> model.own.incrementAndGet(); null }
        val route = StudioRoute(false, "phone-model", "p", steps = listOf(routeStep("This phone", engine, phone = true, model = "phone-model")), run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        return RoutedMeetingSpeech(route) { m, l ->
            model.opened.incrementAndGet()
            PhoneEngine.openSession(app, m, l, PartialWakeLock(app, PartialWakeLock.MEETING_MODEL_TAG, PartialWakeLock.MEETING_TIMEOUT_MS)) { _, _ -> model.load() }
        }
    }

    private fun depsWith(speech: MeetingSpeech, speaker: SpeakerEngine) = PassDeps(
        recordings, meetings, RepositoryNotes(TranscriptRepository.get(app)),
        { listOf(SpeakerRouteStep(FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, speaker)) },
        { SpeakerRoute({ true }, { true }, { false }, { true }) }, { speech }, { 0L },
        hasSpeech = { true }, peak = { 1000 }, abandoned = { MeetingPassRuntime.abandonedForTest() },
    )

    @Test fun `a cancel while the model loads ends the pass at once, and the next speaker step waits until the late model is freed`() {
        // Pass one: the speaker step runs, then the first speech part opens the model and waits for its load, which parks.
        var passLock: PowerManager.WakeLock? = null
        val firstSpeaker = NotingTurns(model) { passLock = held() }
        MeetingPassRuntime.depsFactory = { depsWith(realSpeech(), firstSpeaker) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val first = Robolectric.buildService(MeetingPassService::class.java).create()
        first.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 1)
        jobs += MeetingPassRuntime.jobForTest()!!
        dispatcher.runUntil("the pass waiting for its model to load") { model.opened.get() == 1 && model.started.await(20, TimeUnit.SECONDS) }
        val pass = passLock!!; val modelLock = held()
        assertEquals("babblescribe:meeting-pass", shadowOf(pass).tag); assertEquals(PartialWakeLock.MEETING_MODEL_TAG, shadowOf(modelLock).tag)
        assertTrue(pass.isHeld); assertTrue(modelLock.isHeld)

        // The user cancels. The load has not finished (the latch is still closed), and the pass is over anyway.
        MeetingPassRuntime.cancel()
        dispatcher.runUntil("the cancelled pass ending without waiting for the load") { jobs.last().isCompleted }
        assertEquals("the model load is still parked", 1L, model.release.count)
        assertFalse("the screen shows the pass as stopped", MeetingPassRuntime.state.value.running)
        assertFalse("the pass's wake lock is released at once", pass.isHeld)
        assertTrue("the model's lock stays while a model can still be in memory", modelLock.isHeld)
        assertTrue(PhoneEngine.Session.anyLate())

        // Pass two starts right away. Its speaker step must not start while the late model can still be in memory.
        var reachedWait = false
        val secondSpeaker = NotingTurns(model)
        MeetingPassRuntime.depsFactory = {
            val real = realSpeech()
            depsWith(object : MeetingSpeech by real { override suspend fun awaitReleased() { reachedWait = true; real.awaitReleased() } }, secondSpeaker)
        }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val second = Robolectric.buildService(MeetingPassService::class.java).create()
        second.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 2)
        jobs += MeetingPassRuntime.jobForTest()!!
        dispatcher.runUntil("the second pass reaching its wait for the late model") { reachedWait }
        assertFalse("the speaker step has not started: the late model is still loading", secondSpeaker.started)
        assertEquals("the second pass opened no model yet", 1, model.opened.get())

        // The load ends: the late model is closed by its own load, the lock goes back, and only then does the speaker step start.
        model.release.countDown()
        dispatcher.runUntil("the second speaker step") { secondSpeaker.started }
        assertEquals("no speech model was in memory when the speaker step started", 0, secondSpeaker.inMemoryAtStart)
        assertFalse("and none was loading", secondSpeaker.lateAtStart)
        awaitTrue("the late model's lock given back", seen = { "held=${modelLock.isHeld} inMemory=${model.inMemory.get()}" }) { !modelLock.isHeld }
        dispatcher.runUntil("the second pass ending") { jobs.last().isCompleted }
        assertTrue("the second pass finished with a note", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals("no part loaded a model of its own", 0, model.own.get())
        assertEquals("nothing is left in memory", 0, model.inMemory.get())
        assertFalse(PhoneEngine.Session.anyLate())
    }
    @Test fun `a plain pass started right after a cancel waits for the late model before its first part`() {
        // Pass one is cancelled while its phone model is still loading (the load is parked), exactly as above.
        MeetingPassRuntime.depsFactory = { depsWith(realSpeech(), NotingTurns(model)) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val first = Robolectric.buildService(MeetingPassService::class.java).create()
        first.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 1)
        jobs += MeetingPassRuntime.jobForTest()!!
        dispatcher.runUntil("the pass waiting for its model to load") { model.opened.get() == 1 && model.started.await(20, TimeUnit.SECONDS) }
        MeetingPassRuntime.cancel()
        dispatcher.runUntil("the cancelled pass ending without waiting for the load") { jobs.last().isCompleted }
        assertEquals("the model load is still parked", 1L, model.release.count)
        assertTrue(PhoneEngine.Session.anyLate())

        // The person starts "the transcript without speakers" at once. It has no speaker step, so nothing else waits for the late model.
        var reachedWait = false; val partStarted = AtomicBoolean(false); val inMemoryAtPart = AtomicInteger(-1); val lateAtPart = AtomicBoolean(true)
        MeetingPassRuntime.depsFactory = {
            val real = realSpeech()
            depsWith(object : MeetingSpeech by real {
                override suspend fun awaitReleased() { reachedWait = true; real.awaitReleased() }
                override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
                    inMemoryAtPart.set(model.inMemory.get()); lateAtPart.set(PhoneEngine.Session.anyLate()); partStarted.set(true)
                    return real.part(pcm, chunk, wantTimes, subset)
                }
            }, WakeTurns())
        }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), plain = true, visible = { true }, starter = {}))
        val second = Robolectric.buildService(MeetingPassService::class.java).create()
        second.get().onStartCommand(Intent(app, MeetingPassService::class.java), 0, 2)
        jobs += MeetingPassRuntime.jobForTest()!!
        dispatcher.runUntil("the plain pass reaching its wait, or its first part") { reachedWait || partStarted.get() }
        assertFalse("the first part has not started: the late model is still loading", partStarted.get())
        assertEquals("the plain pass opened no model yet", 1, model.opened.get())

        // The load ends, the late model is closed by its own load, and only then does the first part start.
        model.release.countDown()
        dispatcher.runUntil("the first part") { partStarted.get() }
        assertEquals("no speech model was in memory when the first part started", 0, inMemoryAtPart.get())
        assertFalse("and none was loading", lateAtPart.get())
        dispatcher.runUntil("the plain pass ending") { jobs.last().isCompleted }
        assertTrue("the plain pass finished with a note", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals("no part loaded a model of its own", 0, model.own.get())
        assertEquals("nothing is left in memory", 0, model.inMemory.get())
    }
}
