package dev.sudharsana.babbleflow

import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import org.junit.After
import org.robolectric.Shadows.shadowOf
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private class GateSpeech(override val steps: List<SpeechStepInfo>, val release: CompletableDeferred<Unit>) : MeetingSpeech {
    override val runId = "run-svc"
    override var onBilledSend: () -> Unit = {}
    var calls = 0
    override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
        calls++
        release.await()
        return PartResult.Text("x", listOf(TimedWord("hi", 500, 900)), "en", steps.first())
    }
    override fun restart() {}
    override fun trace() = emptyList<SpeechStepRow>()
}

private class Turns2 : SpeakerEngine {
    override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome =
        SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 15_000), SpeakerTurn("s1", 15_000, 30_000)), 2)
}

/** The foreground service and the runtime that guards it (ADR-011 section 3, D2). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = MeetingTestSupport.key()
    private lateinit var recordings: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private val started = mutableListOf<Int>()
    /** Every job the service attached in this test: the service runs it on Dispatchers.Default, so the test must see it end. */
    private val serviceJobs = mutableListOf<Job>()

    @Before fun setup() {
        MeetingPassRuntime.resetForTest()
        recordings = MeetingTestSupport.library(); meetings = MeetingTestSupport.meetings(app)
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingTestSupport.record(recordings, "m1", "saved", 30)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.RECORDED, updatedAt = 1), 0)
        MeetingPassService.foregroundStarter = { _, _, _, type -> started += type }
    }
    @After fun tearDown() {
        // Join before the reset: the job's tail (result notice, stopForeground, stopSelf) still calls Robolectric after `running` turns false, and
        // after this test ends that call throws on its own thread and fails the next runTest test in the JVM.
        // A test that failed early may leave a pass parked on its gate: cancel it so the join ends and the first failure is the one reported.
        try { serviceJobs.forEach { it.cancel() }; joinServiceJobs() } finally {
            MeetingPassService.foregroundStarter = null; MeetingPassService.dispatcherForTest = null; MeetingPassRuntime.resetForTest(); TranscriptRepository.resetForTest()
        }
    }

    /** Sends the intent and remembers the job the service attached for it (none for a stray intent, a refused promotion or a Cancel). */
    private fun MeetingPassService.send(intent: Intent, startId: Int) {
        onStartCommand(intent, 0, startId)
        MeetingPassRuntime.jobForTest()?.let { if (it !in serviceJobs) serviceJobs += it }
    }

    private fun joinServiceJobs() {
        try { runBlocking { withTimeout(WAIT_MILLIS) { serviceJobs.forEach { it.join() } } } }
        catch (e: TimeoutCancellationException) { fail("the service job did not end within $WAIT_MILLIS ms") }
    }

    private fun deps(release: CompletableDeferred<Unit>, speech: GateSpeech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), release)) = PassDeps(
        recordings, meetings, RepositoryNotes(TranscriptRepository.get(app)),
        { listOf(SpeakerRouteStep(FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, Turns2())) },
        { SpeakerRoute({ true }, { true }, { false }, { true }) }, { speech }, { 0L },
        hasSpeech = { true }, peak = { 1000 }, abandoned = { MeetingPassRuntime.abandonedForTest() },
    )
    private fun waitUntilIdle(max: Long = 20_000) {
        val end = System.currentTimeMillis() + max
        while (MeetingPassRuntime.state.value.running && System.currentTimeMillis() < end) Thread.sleep(20)
        assertFalse("the pass did not finish", MeetingPassRuntime.state.value.running)
        // `running` turns false before the job's tail has run, so wait for the job itself.
        joinServiceJobs()
    }

    @Test fun `a pass starts only from a visible screen and starts nothing otherwise`() {
        var asked = 0
        val refusal = MeetingPassRuntime.start(app, PassRequest("m1"), visible = { false }, starter = { asked++ })
        assertEquals(MeetingPassRuntime.NOT_VISIBLE, refusal); assertEquals(0, asked)
        assertFalse(MeetingPassRuntime.state.value.running); assertNull(MeetingPassRuntime.take())
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = { asked++ }))
        assertEquals(1, asked); assertTrue(MeetingPassRuntime.state.value.running)
    }

    @Test fun `a private session or a private field refuses before anything starts`() {
        var asked = 0
        assertEquals(MeetingPassRuntime.PRIVATE_SESSION, MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = { asked++ }, privateBlocked = { true }))
        assertEquals(0, asked); assertFalse(MeetingPassRuntime.state.value.running)
    }

    @Test fun `starting a pass clears a stale charging notification setting for that meeting only`() {
        app.appPrefs().edit().putString(MeetingPassWorker.PENDING_PREF, "other").commit()
        MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {}); MeetingPassRuntime.resetForTest()
        assertEquals("other", app.appPrefs().getString(MeetingPassWorker.PENDING_PREF, null))
        app.appPrefs().edit().putString(MeetingPassWorker.PENDING_PREF, "m1").commit()
        MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {})
        assertNull(app.appPrefs().getString(MeetingPassWorker.PENDING_PREF, null))
    }

    @Test fun `a Cancel that arrives before the job is attached still cancels it`() {
        MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {})
        MeetingPassRuntime.cancel()
        val job = kotlinx.coroutines.Job()
        MeetingPassRuntime.attach(job)
        assertTrue(job.isCancelled)
    }

    /** Runs a first pass to its end through the runtime, as the service's loop does, and hands back the job it attached (not yet ended). */
    private fun firstPassEnded(): kotlinx.coroutines.CompletableJob {
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val first = kotlinx.coroutines.Job()
        MeetingPassRuntime.attach(first)
        val work = MeetingPassRuntime.take()!!
        assertTrue(runBlocking { MeetingPassRuntime.execute(app, work) } is PassResult.Saved)
        assertFalse(MeetingPassRuntime.state.value.running)
        MeetingPassRuntime.acknowledge()
        return first
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Test fun `a Cancel right after a second pass starts cancels it when the first pass job has finished`() {
        val first = firstPassEnded()
        first.complete()
        assertTrue("the earlier job is over", first.isCompleted)
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        val second = Job()
        MeetingPassRuntime.attach(second)
        assertTrue("the new job is cancelled, not the finished one", second.isCancelled)
        // The pass settles as cancelled: no engine ran, nothing is left marked as running, and the meeting is as the first pass left it.
        val work = MeetingPassRuntime.take()!!
        // Started the way the service starts its job (ATOMIC), because a cancelled job with the default start never runs its body.
        runBlocking { kotlinx.coroutines.CoroutineScope(second).launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) { MeetingPassRuntime.execute(app, work) }.join() }
        assertFalse(MeetingPassRuntime.state.value.running)
        assertNull(MeetingPassRuntime.state.value.result)
        assertEquals(1, meetings.listPasses("m1", 0).size)
    }

    @Test fun `a Cancel right after a second pass starts cancels it while the first pass job is still ending`() {
        val first = firstPassEnded()
        assertTrue("the earlier job is still active, in its tail", first.isActive)
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        val second = Job()
        MeetingPassRuntime.attach(second)
        assertTrue("the job that runs the new pass is cancelled", second.isCancelled)
    }

    @Test fun `a Cancel while the loop of the running job picks up the next request cancels that job`() {
        val first = firstPassEnded()
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        assertTrue("the same job runs the next pass, and it is the one cancelled", first.isCancelled)
        assertNotNull(MeetingPassRuntime.take())
    }

    @Test fun `a normal Cancel stops the running pass and does not reach the next pass`() {
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val first = kotlinx.coroutines.Job()
        MeetingPassRuntime.attach(first)
        MeetingPassRuntime.cancel()
        assertTrue(first.isCancelled)
        // The cancelled pass ends the way the service's loop ends it.
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        val work = MeetingPassRuntime.take()!!
        assertTrue(runBlocking { MeetingPassRuntime.execute(app, work) } is PassResult.Saved)
        MeetingPassRuntime.acknowledge()
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        val second = Job()
        MeetingPassRuntime.attach(second)
        assertFalse("the Cancel was for the first pass only", second.isCancelled)
        second.cancel()
    }

    @Test fun `a Cancel that came with a refused start or a released service reaches no later pass`() {
        assertEquals(MeetingPassRuntime.NO_SERVICE, MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true },
            starter = { MeetingPassRuntime.cancel(); throw IllegalStateException("not allowed") }))
        val afterRefusal = Job()
        MeetingPassRuntime.attach(afterRefusal)
        assertFalse(afterRefusal.isCancelled)
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = { MeetingPassRuntime.cancel() }))
        MeetingPassRuntime.release()
        val afterRelease = Job()
        MeetingPassRuntime.attach(afterRelease)
        assertFalse(afterRelease.isCancelled)
        MeetingPassRuntime.cancel()
        val idle = Job()
        MeetingPassRuntime.attach(idle)
        assertFalse("a Cancel with no pass running records nothing", idle.isCancelled)
    }

    /** Counts the calls a pass makes to its engines. */
    private class CountingTurns : SpeakerEngine {
        @Volatile var calls = 0
        override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
            calls++
            return SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 15_000), SpeakerTurn("s1", 15_000, 30_000)), 2)
        }
    }

    /** Holds every step of the service job until the test runs it on its own thread, so the order of start, Cancel, attach and first step is fixed. */
    private class HeldDispatcher(private val runFirstStepInline: Boolean = false) : CoroutineDispatcher() {
        private val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        private var firstStepSeen = false
        /** What the runtime held as its job at the moment the first step began (only recorded when [runFirstStepInline]). */
        @Volatile var jobHeldAtFirstStep: Job? = null
        /** True once the first step has run. */
        @Volatile var firstStepRan = false
        /**
         * With [runFirstStepInline] the job's first step runs inside the call that launches it, so it runs before the caller's next line: the order
         * the service meets when its job gets ahead of the main thread. The steps that follow are held as usual.
         */
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (runFirstStepInline && !firstStepSeen) {
                firstStepSeen = true; jobHeldAtFirstStep = MeetingPassRuntime.jobForTest(); block.run(); firstStepRan = true
            } else queue.put(block)
        }
        /** Runs the held steps until [done] holds. Waits on the job's own work, never on a clock alone. */
        fun runUntil(done: () -> Boolean) {
            while (!done()) {
                val step = queue.poll(WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (step == null) { fail("the held steps did not reach the awaited state within $WAIT_MILLIS ms"); return }
                step.run()
            }
        }
        /** Runs the held steps, and the steps they hold in turn, until [job] has ended. Waits on the job's own work, never on a clock alone. */
        fun runUntilEnded(job: Job) {
            while (!job.isCompleted) {
                val step = queue.poll(WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (step == null) { fail("the service job did not end within $WAIT_MILLIS ms"); return }
                step.run()
            }
        }
    }

    @Test fun `a job cancelled before its first step still runs its body, settles the pass and stops the service`() {
        val held = HeldDispatcher()
        MeetingPassService.dispatcherForTest = held
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        // The job is attached, and so cancelled, before the dispatcher has run its first step. Without ATOMIC the body would never run.
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val job = MeetingPassRuntime.jobForTest()!!
        assertTrue("cancelled by the recorded Cancel", job.isCancelled)
        held.runUntilEnded(job)
        assertFalse("the pass is settled, not left marked as running", MeetingPassRuntime.state.value.running)
        assertEquals("the service stopped for this start", 1, shadowOf(service).stopSelfId)
        assertEquals("a pass cancelled before it began leaves the closed meeting as it was", MeetingStatus.RECORDED, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `through the service a Cancel before the second pass is attached calls no engine of that pass`() {
        val held = HeldDispatcher()
        MeetingPassService.dispatcherForTest = held
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val first = MeetingPassRuntime.jobForTest()!!
        held.runUntilEnded(first)
        assertEquals(1, meetings.listPasses("m1", 0).size)
        MeetingPassRuntime.acknowledge()
        // The second pass: the job of the first has ended and is still the one the runtime holds.
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>().apply { complete(Unit) })
        val speaker = CountingTurns()
        MeetingPassRuntime.depsFactory = {
            PassDeps(recordings, meetings, RepositoryNotes(TranscriptRepository.get(app)),
                { listOf(SpeakerRouteStep(FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, speaker)) },
                { SpeakerRoute({ true }, { true }, { false }, { true }) }, { speech }, { 0L },
                hasSpeech = { true }, peak = { 1000 }, abandoned = { MeetingPassRuntime.abandonedForTest() })
        }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        service.send(Intent(app, MeetingPassService::class.java), 2)
        val second = MeetingPassRuntime.jobForTest()!!
        assertNotSame("the service attached a new job", first, second)
        assertTrue("the new job, not the finished one, was cancelled", second.isCancelled)
        held.runUntilEnded(second)
        assertEquals("no speech call", 0, speech.calls)
        assertEquals("no speaker call", 0, speaker.calls)
        assertFalse(MeetingPassRuntime.state.value.running)
        assertEquals("the second pass saved nothing", 1, meetings.listPasses("m1", 0).size)
        assertEquals("the second pass's job ended the service for its own start", 2, shadowOf(service).stopSelfId)
    }

    private fun countingDeps(speech: GateSpeech, speaker: CountingTurns) = PassDeps(recordings, meetings, RepositoryNotes(TranscriptRepository.get(app)),
        { listOf(SpeakerRouteStep(FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, speaker)) },
        { SpeakerRoute({ true }, { true }, { false }, { true }) }, { speech }, { 0L },
        hasSpeech = { true }, peak = { 1000 }, abandoned = { MeetingPassRuntime.abandonedForTest() })

    private fun openGate() = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>().apply { complete(Unit) })

    @Test fun `a job that runs before the service attaches it still applies a recorded Cancel before any engine is called`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val speech = openGate(); val speaker = CountingTurns()
        MeetingPassRuntime.depsFactory = { countingDeps(speech, speaker) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        // The job's first step runs inside scope.launch, before the service's own attach call: the order the other tests never meet.
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertTrue("the job began before the service attached it", held.firstStepRan)
        assertNull("nothing was attached when the job began", held.jobHeldAtFirstStep)
        val job = MeetingPassRuntime.jobForTest()!!
        held.runUntilEnded(job)
        assertEquals("no speech call", 0, speech.calls)
        assertEquals("no speaker call", 0, speaker.calls)
        assertFalse("the pass is settled, not left marked as running", MeetingPassRuntime.state.value.running)
        assertNull(MeetingPassRuntime.state.value.result)
        assertEquals("a pass cancelled before it began saved nothing", 0, meetings.listPasses("m1", 0).size)
        assertEquals("the service stopped for this start", 1, shadowOf(service).stopSelfId)
    }

    @Test fun `the job attaching itself applies a Cancel of an earlier pass to no later pass`() {
        // Pass one is attached and parked at its speech gate. The user's Cancel is recorded and cancels it; the record stays until a new pass is accepted.
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val gate = CompletableDeferred<Unit>()
        val firstSpeech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), gate)
        MeetingPassRuntime.depsFactory = { countingDeps(firstSpeech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals("pass one reached its speech gate", 1, firstSpeech.calls)
        MeetingPassRuntime.cancel()
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertFalse(MeetingPassRuntime.state.value.running)
        MeetingPassRuntime.acknowledge()
        // The next pass is started the ordinary way, on a new job whose first step also runs before it is attached.
        val heldNext = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = heldNext
        val speech = openGate(); val speaker = CountingTurns()
        MeetingPassRuntime.depsFactory = { countingDeps(speech, speaker) }
        val nextService = Robolectric.buildService(MeetingPassService::class.java).create().get()
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        nextService.send(Intent(app, MeetingPassService::class.java), 2)
        assertTrue(heldNext.firstStepRan)
        heldNext.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals("the earlier Cancel did not stop the next pass", 1, speaker.calls)
        assertEquals(1, meetings.listPasses("m1", 0).size)
        assertTrue(MeetingPassRuntime.state.value.result is PassResult.Saved)
    }

    /**
     * Cancels a pass that is parked at its speech gate and, in the gap between the cancelled pass settling (running turns false) and the job's loop taking the
     * service monitor, accepts a request for another pass: the moment a screen tap meets. With [deliver] the intent for that request reaches the service in the
     * gap too (it finds the job still running and is ignored). [end] ends the pass: the user's Cancel, or Android's time limit. [inGap] runs last in the gap
     * (Android calling the service there). Returns the job that was cancelled, already ended.
     */
    private fun cancelWithAStartInTheGap(held: HeldDispatcher, service: MeetingPassService, deliver: Boolean, end: () -> Unit = { MeetingPassRuntime.cancel() }, inGap: () -> Unit = {}): Job {
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        MeetingPassRuntime.depsFactory = { countingDeps(speech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals("pass one reached its speech gate", 1, speech.calls)
        val job = MeetingPassRuntime.jobForTest()!!
        var gap = 0; var accepted: String? = "not asked"
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // The first state with the pass settled as cancelled: the job has not yet reached the loop that decides what happens next.
                if (gap == 0 && ui.noteId == "m1" && !ui.running && ui.result == null) {
                    gap++
                    accepted = MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {})
                    if (deliver) service.onStartCommand(Intent(app, MeetingPassService::class.java), 0, 2)
                    inGap()
                }
            }
        }
        try { end(); held.runUntilEnded(job) } finally { watcher.cancel() }
        assertEquals("the request was accepted in the gap", 1, gap); assertNull(accepted)
        return job
    }

    @Test fun `a request accepted while a cancelled pass ends is released and the person can tap again`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        cancelWithAStartInTheGap(held, service, deliver = true)
        assertFalse("the screen is not left on a pass that never runs", MeetingPassRuntime.state.value.running)
        // The screen that asked reads a sentence and stops waiting (an empty state would leave its sheet open on a tap that looks like nothing).
        val shown = MeetingPassRuntime.state.value
        assertEquals("m1", shown.noteId)
        assertEquals(MeetingPassRuntime.NO_SERVICE, notRunMessage(shown.result))
        MeetingPassRuntime.acknowledge(); assertEquals(PassUi(), MeetingPassRuntime.state.value)
        assertNull("nothing is left pending", MeetingPassRuntime.take())
        assertEquals("the service stopped for the newest start", 2, shadowOf(service).stopSelfId)
        MeetingPassRuntime.depsFactory = { countingDeps(openGate(), CountingTurns()) }
        assertNull("another tap is accepted, not BUSY", MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
    }

    @Test fun `a request accepted in the gap whose intent has not arrived yet still runs when it does`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        cancelWithAStartInTheGap(held, service, deliver = false)
        assertTrue("the request is still waiting for its own intent", MeetingPassRuntime.state.value.running)
        MeetingPassRuntime.depsFactory = { countingDeps(openGate(), CountingTurns()) }
        service.send(Intent(app, MeetingPassService::class.java), 2)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertTrue("the late intent ran the pass", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals(3, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    @Test fun `the intent of a request the loop already took leaves nothing behind that drops a later request`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        // Pass A runs to its end at once; pass B parks at its gate; pass C (later) runs to its end.
        MeetingPassRuntime.depsFactory = { if (calls.incrementAndGet() == 2) countingDeps(speech, CountingTurns()) else deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        var acceptedB: String? = "not asked"; var gapA = 0
        val watcherA = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // Pass A has settled with its result and the loop has not taken the monitor yet: request B is accepted here, and the loop will take it.
                if (gapA == 0 && ui.noteId == "m1" && !ui.running && ui.result is PassResult.Saved) {
                    gapA++; acceptedB = MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {})
                }
            }
        }
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val job = MeetingPassRuntime.jobForTest()!!
        try { held.runUntil { speech.calls == 1 } } finally { watcherA.cancel() }
        assertEquals(1, gapA); assertNull(acceptedB)
        // B's own intent arrives now, while B runs on the job that took it: it finds the job running and ignores it, and nothing is waiting for it.
        service.send(Intent(app, MeetingPassService::class.java), 2)
        var acceptedC: String? = "not asked"; var gapB = 0
        val watcherB = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                if (gapB == 0 && ui.noteId == "m1" && !ui.running && ui.result == null) {
                    gapB++; acceptedC = MeetingPassRuntime.start(app, PassRequest("m1", 4), visible = { true }, starter = {})
                }
            }
        }
        try { MeetingPassRuntime.cancel(); held.runUntilEnded(job) } finally { watcherB.cancel() }
        assertEquals("request C was accepted in the gap of B's cancel", 1, gapB); assertNull(acceptedC)
        assertTrue("C is still waiting for its own intent, not dropped", MeetingPassRuntime.state.value.running)
        service.send(Intent(app, MeetingPassService::class.java), 3)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertTrue("C's intent ran it", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals(4, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    /** Pass one runs to its end on an old instance, which Android has not destroyed yet; pass two is then running on a new instance, parked at its gate. */
    private fun secondPassOnANewInstance(): Triple<org.robolectric.android.controller.ServiceController<MeetingPassService>, HeldDispatcher, GateSpeech> {
        val heldOld = HeldDispatcher()
        MeetingPassService.dispatcherForTest = heldOld
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val old = Robolectric.buildService(MeetingPassService::class.java).create()
        old.get().send(Intent(app, MeetingPassService::class.java), 1)
        heldOld.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals(1, meetings.listPasses("m1", 0).size)
        MeetingPassRuntime.acknowledge()
        val heldNew = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = heldNew
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        MeetingPassRuntime.depsFactory = { countingDeps(speech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        Robolectric.buildService(MeetingPassService::class.java).create().get().send(Intent(app, MeetingPassService::class.java), 2)
        assertEquals("pass two reached its speech gate", 1, speech.calls); assertTrue(MeetingPassRuntime.state.value.running)
        return Triple(old, heldNew, speech)
    }

    @Test fun `an old service instance destroyed while the next pass runs does not abandon that pass`() {
        val (old, held, _) = secondPassOnANewInstance()
        old.destroy()
        assertFalse("the new pass is not marked as abandoned", MeetingPassRuntime.abandonedForTest())
        MeetingPassRuntime.cancel()
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        // Cancelled and not abandoned: it settles like a Cancel (an earlier pass exists, so the meeting is ready again) instead of staying `finding`.
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        assertEquals(1, meetings.listPasses("m1", 0).size)
    }

    @Test fun `an old service instance that gets Android's time limit while the next pass runs does not abandon that pass`() {
        val (old, held, _) = secondPassOnANewInstance()
        old.get().onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertFalse("the new pass is not marked as abandoned", MeetingPassRuntime.abandonedForTest())
        // Pass one's own result notice is the only one under this tag; the pause notice would replace it.
        val posted = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification("m1", MeetingPassService.RESULT_ID)
        assertNotEquals("and the old instance posted no pause notice for the new pass", app.getString(R.string.meeting_pass_timeout_text), posted?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        MeetingPassRuntime.cancel()
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `the instance that owns the running pass still abandons it when it is destroyed`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        MeetingPassRuntime.depsFactory = { countingDeps(speech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val owner = Robolectric.buildService(MeetingPassService::class.java).create()
        owner.get().send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals(1, speech.calls)
        owner.destroy()
        assertTrue(MeetingPassRuntime.abandonedForTest())
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals("nothing was written: the meeting stays `finding`", MeetingStatus.FINDING, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `a request accepted while a pass ends on Android's time limit is released and the stop is for the newest start`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        cancelWithAStartInTheGap(held, service, deliver = true, end = { service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) })
        // The accepted request cleared the abandoned mark when it began (it belongs to the pass before), so the request is not abandoned either.
        assertFalse(MeetingPassRuntime.abandonedForTest())
        assertFalse("the screen is not left on a pass that never runs", MeetingPassRuntime.state.value.running)
        assertEquals(MeetingPassRuntime.NO_SERVICE, notRunMessage(MeetingPassRuntime.state.value.result))
        assertNull("nothing is left pending", MeetingPassRuntime.take())
        assertEquals("the job's end stopped the service for the newest start", 2, shadowOf(service).stopSelfId)
        MeetingPassRuntime.depsFactory = { countingDeps(openGate(), CountingTurns()) }
        assertNull("another tap is accepted, not BUSY", MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        MeetingPassRuntime.cancel()
    }

    @Test fun `Android's time limit in the gap, while a request waits and no job has taken it, abandons nothing`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        cancelWithAStartInTheGap(held, service, deliver = false, inGap = { service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) })
        // The waiting request is marked running, but no job of this instance runs it: the instance owns no running pass, so no mark is set for the request's own instance to meet.
        assertFalse("the waiting request is not abandoned", MeetingPassRuntime.abandonedForTest())
        assertTrue("the request is still waiting for its own start", MeetingPassRuntime.state.value.running)
        assertTrue(MeetingPassRuntime.hasPending())
    }

    @Test fun `destroying the service in the gap, while a request waits and no job has taken it, abandons nothing`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        cancelWithAStartInTheGap(held, service, deliver = false, inGap = { service.onDestroy() })
        assertFalse("the waiting request is not abandoned", MeetingPassRuntime.abandonedForTest())
        assertTrue("the request is still waiting for its own start", MeetingPassRuntime.state.value.running)
        assertTrue(MeetingPassRuntime.hasPending())
    }

    @Test fun `a job that was cancelled as its pass ended takes no next request, which waits for its own start on the next instance`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        val ran = java.util.concurrent.atomic.AtomicInteger()
        MeetingPassRuntime.depsFactory = { ran.incrementAndGet(); deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        var accepted: String? = "not asked"; var gap = 0
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // Pass one has settled with its result and the loop has not taken the monitor yet: request R is accepted and Android ends this instance.
                if (gap == 0 && ui.noteId == "m1" && !ui.running && ui.result is PassResult.Saved) {
                    gap++; accepted = MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {})
                    service.onDestroy()
                }
            }
        }
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val job = MeetingPassRuntime.jobForTest()!!
        try { held.runUntilEnded(job) } finally { watcher.cancel() }
        assertEquals(1, gap); assertNull(accepted)
        assertEquals("the cancelled job did not start request R", 1, ran.get())
        assertTrue("R is still waiting for its own start, not lost", MeetingPassRuntime.hasPending())
        assertTrue(MeetingPassRuntime.state.value.running); assertNull(MeetingPassRuntime.state.value.result)
        // R's own start reaches the next instance, which runs it.
        val heldNext = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = heldNext
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        Robolectric.buildService(MeetingPassService::class.java).create().get().send(Intent(app, MeetingPassService::class.java), 2)
        heldNext.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertTrue("R ran on the next instance", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals(3, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    @Test fun `a job that was cancelled as its pass ended takes no next request, and one whose start it already swallowed is released`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        val ran = java.util.concurrent.atomic.AtomicInteger()
        MeetingPassRuntime.depsFactory = { ran.incrementAndGet(); deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        var accepted: String? = "not asked"; var gap = 0
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // Pass one has settled with its result and the loop has not taken the monitor yet: request R is accepted and Android ends this instance.
                if (gap == 0 && ui.noteId == "m1" && !ui.running && ui.result is PassResult.Saved) {
                    gap++; accepted = MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {})
                    service.onStartCommand(Intent(app, MeetingPassService::class.java), 0, 2); service.onDestroy()
                }
            }
        }
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val job = MeetingPassRuntime.jobForTest()!!
        try { held.runUntilEnded(job) } finally { watcher.cancel() }
        assertEquals(1, gap); assertNull(accepted)
        assertEquals("the cancelled job did not start request R", 1, ran.get())
        assertFalse("R's only start was spent while the job ran, so it is let go", MeetingPassRuntime.hasPending())
        assertFalse("the screen is not left on a pass that never runs", MeetingPassRuntime.state.value.running)
        assertEquals(MeetingPassRuntime.NO_SERVICE, notRunMessage(MeetingPassRuntime.state.value.result))
    }

    @Test fun `a Cancel intent for an instance whose loop has ended stops it for its own id`() {
        val service = instanceAfterAPass(queued = false)
        assertEquals("the loop's end stopped it for pass one's start", 1, shadowOf(service).stopSelfId)
        service.send(Intent(app, MeetingPassService::class.java).setAction(MeetingPassService.ACTION_CANCEL), 2)
        assertEquals("a Cancel that made the earlier stop stale stops it for its own id", 2, shadowOf(service).stopSelfId)
    }

    @Test fun `a Cancel intent for an instance that runs a pass does not stop it`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        MeetingPassRuntime.depsFactory = { countingDeps(speech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals(1, speech.calls)
        service.send(Intent(app, MeetingPassService::class.java).setAction(MeetingPassService.ACTION_CANCEL), 2)
        assertFalse("the job's own end stops the service, not the Cancel intent", shadowOf(service).isStoppedBySelf)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals(2, shadowOf(service).stopSelfId)
    }

    /**
     * Pass one ran to its end on this instance. With [queued] the instance then saw one more start (a Cancel tap, id 2) and a request is accepted after that, its start
     * still queued in Android; without it, nothing runs and pass one's result is still in the state, as the last pass left it.
     */
    private fun instanceAfterAPass(queued: Boolean): MeetingPassService {
        val held = HeldDispatcher()
        MeetingPassService.dispatcherForTest = held
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        if (!queued) return service
        MeetingPassRuntime.acknowledge()
        service.send(Intent(app, MeetingPassService::class.java).setAction(MeetingPassService.ACTION_CANCEL), 2)
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        return service
    }

    @Test fun `Android's time limit on an instance whose job has ended stops it for its newest start, so a queued start still arrives`() {
        val service = instanceAfterAPass(queued = true)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
        // A stop without an id would ignore the start Android has queued (id 3) and drop it: the id keeps Android from stopping for a start it has not yet delivered.
        assertEquals("stopped for the newest start seen, with an id", 2, shadowOf(service).stopSelfId)
        assertFalse("this instance owns no running pass, so it marks nothing", MeetingPassRuntime.abandonedForTest())
        assertTrue("the queued request is still waiting for its own start", MeetingPassRuntime.state.value.running)
        // Its start arrives after the time limit is used up, so Android refuses the promotion: the request is let go, not left running.
        MeetingPassService.foregroundStarter = { _, _, _, _ -> throw SecurityException("time limit used up") }
        service.send(Intent(app, MeetingPassService::class.java), 3)
        assertFalse("the screen is not left on a pass that never runs", MeetingPassRuntime.state.value.running)
        assertNull("nothing is left pending", MeetingPassRuntime.take())
        assertEquals("the refused start stops the service for its own id", 3, shadowOf(service).stopSelfId)
        assertNull("the person can tap again, not BUSY", MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
    }

    @Test fun `Android's time limit on an instance that owns no running pass marks nothing and posts nothing, and still stops it`() {
        val service = instanceAfterAPass(queued = false)
        // Nothing runs, and the state still names pass one's meeting from its result: no pass was cut short.
        assertFalse(MeetingPassRuntime.state.value.running); assertEquals("m1", MeetingPassRuntime.state.value.noteId)
        val notes = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        val before = notes.allNotifications.size
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertFalse("no abandoned mark is left to hit the next pass", MeetingPassRuntime.abandonedForTest())
        assertEquals("no pause notice for a pass nobody cut short", before, notes.allNotifications.size)
        assertTrue("it still stops itself, as Android requires", shadowOf(service).isStoppedBySelf)
    }

    @Test fun `Android's time limit on the instance that owns the running pass abandons it and says it paused`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        MeetingPassRuntime.depsFactory = { countingDeps(speech, CountingTurns()) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals(1, speech.calls)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(MeetingPassRuntime.abandonedForTest())
        assertTrue(shadowOf(service).isStoppedBySelf)
        // The notice carries no meeting text, is private, and a tap opens the meeting.
        val n = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification("m1", MeetingPassService.RESULT_ID)!!
        assertEquals(app.getString(R.string.meeting_pass_timeout_text), n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertEquals(Routes.MEETING, shadowOf(n.contentIntent).savedIntent.getStringExtra("screen"))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertEquals("nothing was written: the meeting stays `finding`", MeetingStatus.FINDING, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `a start swallowed for a request the loop then took is not remembered for a later request in a cancel gap`() {
        val held = HeldDispatcher(runFirstStepInline = true)
        MeetingPassService.dispatcherForTest = held
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        val speech = GateSpeech(listOf(SpeechStepInfo("This phone", "p", EngineNetwork.NONE, true)), CompletableDeferred<Unit>())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        // Pass A runs to its end at once; pass B parks at its gate; pass C (later) runs to its end.
        MeetingPassRuntime.depsFactory = { if (calls.incrementAndGet() == 2) countingDeps(speech, CountingTurns()) else deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        var acceptedB: String? = "not asked"; var gapA = 0
        val watcherA = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // Pass A has settled and the loop has not taken the monitor yet: request B is accepted and its intent reaches the service here. The job still runs, so the
                // intent is ignored and the service remembers it swallowed one; the loop then takes B itself, which spends that memory.
                if (gapA == 0 && ui.noteId == "m1" && !ui.running && ui.result is PassResult.Saved) {
                    gapA++; acceptedB = MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {})
                    service.onStartCommand(Intent(app, MeetingPassService::class.java), 0, 2)
                }
            }
        }
        service.send(Intent(app, MeetingPassService::class.java), 1)
        val job = MeetingPassRuntime.jobForTest()!!
        try { held.runUntil { speech.calls == 1 } } finally { watcherA.cancel() }
        assertEquals(1, gapA); assertNull(acceptedB)
        var acceptedC: String? = "not asked"; var gapB = 0
        val watcherB = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            MeetingPassRuntime.state.collect { ui ->
                // B is cancelled and settled: request C is accepted in B's gap and its own intent has not arrived.
                if (gapB == 0 && ui.noteId == "m1" && !ui.running && ui.result == null) {
                    gapB++; acceptedC = MeetingPassRuntime.start(app, PassRequest("m1", 4), visible = { true }, starter = {})
                }
            }
        }
        try { MeetingPassRuntime.cancel(); held.runUntilEnded(job) } finally { watcherB.cancel() }
        assertEquals("request C was accepted in the gap of B's cancel", 1, gapB); assertNull(acceptedC)
        assertTrue("C is still waiting for its own intent: B's swallowed start was spent when the loop took B", MeetingPassRuntime.state.value.running)
        assertNull("C was not shown as refused", MeetingPassRuntime.state.value.result)
        service.send(Intent(app, MeetingPassService::class.java), 3)
        held.runUntilEnded(MeetingPassRuntime.jobForTest()!!)
        assertTrue("C's own intent ran it", MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals(4, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    @Test fun `a second request that arrives after a pass ended is run by the service`() {
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        waitUntilIdle()
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        MeetingPassRuntime.acknowledge()
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 3), visible = { true }, starter = {}))
        service.send(Intent(app, MeetingPassService::class.java), 2)
        waitUntilIdle()
        assertEquals(2, meetings.listPasses("m1", 0).size)
        assertEquals(3, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    @Test fun `notRunMessage names a pass that did not send`() {
        assertEquals(MeetingPassRuntime.FLOW_CHANGED, notRunMessage(PassResult.FlowChanged))
        assertEquals(MeetingPassRuntime.NEEDS_CONFIRM, notRunMessage(PassResult.NeedsConfirm))
        assertEquals("gone", notRunMessage(PassResult.Refused("gone")))
        assertNull(notRunMessage(PassResult.Saved("m1", "p", "phone_words"))); assertNull(notRunMessage(null))
    }

    @Test fun `an abandon between queued passes does not leak into the next one`() {
        MeetingPassRuntime.abandon()
        assertTrue(MeetingPassRuntime.abandonedForTest())
        MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {}, privateBlocked = { false })
        assertFalse("a new request starts clean, and execute no longer resets it", MeetingPassRuntime.abandonedForTest())
    }

    @Test fun `one job at a time`() {
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {}))
        assertEquals(MeetingPassRuntime.BUSY, MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {}))
    }

    @Test fun `a refused service start leaves nothing running`() {
        val refusal = MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = { throw IllegalStateException("not allowed") })
        assertEquals(MeetingPassRuntime.NO_SERVICE, refusal)
        assertFalse(MeetingPassRuntime.state.value.running); assertNull(MeetingPassRuntime.take())
    }

    @Test fun `the request is taken once, from memory`() {
        MeetingPassRuntime.start(app, PassRequest("m1", 3, resume = true), visible = { true }, starter = {})
        val (request, plain) = MeetingPassRuntime.take()!!
        assertEquals("m1", request.noteId); assertEquals(3, request.speakers); assertTrue(request.resume); assertFalse(plain)
        assertNull(MeetingPassRuntime.take())
    }

    @Test fun `a stray intent with nothing in memory runs nothing and the service ends`() {
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertEquals("it still reached startForeground, as a started foreground service must", listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC), started)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `the service runs the pass as data sync with a Cancel action and saves the result`() {
        val release = CompletableDeferred<Unit>().apply { complete(Unit) }
        MeetingPassRuntime.depsFactory = { deps(release) }
        val notes = mutableListOf<Notification>()
        MeetingPassService.foregroundStarter = { _, _, n, type -> started += type; notes += n }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        waitUntilIdle()
        assertEquals(listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC), started)
        assertEquals("Finding who spoke", notes.first().extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(listOf("Cancel"), notes.first().actions.map { it.title.toString() })
        assertTrue(MeetingPassRuntime.state.value.result is PassResult.Saved)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        assertEquals(1, meetings.listPasses("m1", 0).size)
    }

    @Test fun `the user's Cancel settles the meeting as failed`() {
        val release = CompletableDeferred<Unit>()
        MeetingPassRuntime.depsFactory = { deps(release) }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        waitForCall(release)
        service.send(Intent(app, MeetingPassService::class.java).setAction(MeetingPassService.ACTION_CANCEL), 2)
        waitUntilIdle()
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FAILED, record.status); assertEquals(MeetingPassRunner.STOPPED, record.pending?.failure)
    }

    @Test fun `Android's time limit writes nothing and leaves finding for Finish finding speakers`() {
        val release = CompletableDeferred<Unit>()
        MeetingPassRuntime.depsFactory = { deps(release) }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        waitForCall(release)
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        waitUntilIdle()
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals("nothing was written: the view offers Finish finding speakers", MeetingStatus.FINDING, record.status)
        assertEquals("words", record.pending?.step); assertNull(record.pending?.failure)
        assertTrue(meetings.listPasses("m1", 0).isEmpty())
        // The next app open resumes only by the user's tap, which is a new request.
        assertEquals(ViewMode.FINISH, viewMode(record, recordings.get("m1"), running = false))
    }

    @Test fun `when Android refuses the promotion nothing runs, nothing stays marked running and the meeting is untouched`() {
        MeetingPassService.foregroundStarter = { _, _, _, _ -> throw SecurityException("not allowed") }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        assertFalse(MeetingPassRuntime.state.value.running); assertNull(MeetingPassRuntime.take())
        assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("m1", 0)!!.status)
        assertNull("the user can try again at once", MeetingPassRuntime.start(app, PassRequest("m1"), visible = { true }, starter = {}))
    }

    @Test fun `the manifest declares the service as data sync and not exported`() {
        val info = app.packageManager.getServiceInfo(android.content.ComponentName(app, MeetingPassService::class.java), PackageManager.GET_META_DATA)
        assertFalse(info.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, info.foregroundServiceType)
    }

    private fun waitForCall(release: CompletableDeferred<Unit>) {
        // The pass is inside its first speech call when the diarization and the part loop have started.
        val end = System.currentTimeMillis() + 20_000
        while (meetings.getMeeting("m1", 0)?.pending?.step != "words" && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals("words", meetings.getMeeting("m1", 0)?.pending?.step)
    }

    @Test fun `the Speakers are ready notice opens that meeting's view through the app's own setting`() {
        MeetingPassRuntime.depsFactory = { deps(CompletableDeferred<Unit>().apply { complete(Unit) }) }
        MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {})
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.send(Intent(app, MeetingPassService::class.java), 1)
        waitUntilIdle()
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        // waitUntilIdle joined the whole service job, and the notice is posted inside it, so the notice is already there.
        val posted = shadowOf(manager).getNotification("m1", MeetingPassService.RESULT_ID)
        assertNotNull("the result is tagged with its meeting", posted)
        assertEquals(Routes.MEETING, shadowOf(posted.contentIntent).savedIntent.getStringExtra("screen"))
        assertEquals("the Meeting screen opens this meeting's view", "m1", app.appPrefs().getString(MeetingPassWorker.PENDING_PREF, null))
    }

    @Test fun `starting a pass by hand takes the stale Charging notice away`() {
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel("x", "x", android.app.NotificationManager.IMPORTANCE_LOW))
        manager.notify(MeetingPassWorker.NOTIFICATION_ID, android.app.Notification.Builder(app, "x").setSmallIcon(R.drawable.ic_mic).build())
        assertNotNull(shadowOf(manager).getNotification(MeetingPassWorker.NOTIFICATION_ID))
        assertNull(MeetingPassRuntime.start(app, PassRequest("m1", 2), visible = { true }, starter = {}))
        assertNull(shadowOf(manager).getNotification(MeetingPassWorker.NOTIFICATION_ID))
    }
}
