package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The speech flow as a meeting pass uses it, over the real [FlowExecutor] with scripted engines: subsets, eligibility, the billed hook and the producer. */
class RoutedMeetingSpeechTest {
    private class Engine(network: EngineNetwork, wordTimes: Boolean, private val script: (Int, SpeechRequest) -> SpeechOutcome = { _, _ -> SpeechOutcome.Text("ok", "en", words = listOf(TimedWord("ok", 0, 400))) }) : SpeechEngine {
        override val caps = EngineCaps(null, null, true, true, null, network, wordTimes = wordTimes)
        var calls = 0
        val requests = mutableListOf<SpeechRequest>()
        override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome { requests += req; return script(calls++, req) }
    }
    private fun step(name: String, engine: SpeechEngine) = RouteStep(FlowStep(name, true, addedAt = 1), name, "model-$name", engine)
    private fun speech(vararg steps: RouteStep, cloudAllowed: Boolean = true): RoutedMeetingSpeech {
        val route = StudioRoute(false, "m", "p", steps = steps.toList(), run = FlowRun(), cloudAllowed = cloudAllowed, languages = setOf("en"))
        return RoutedMeetingSpeech(route)
    }
    private val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
    private fun part(s: RoutedMeetingSpeech, subset: Subset, wantTimes: Boolean = true, chunk: Int = 0) = runBlocking { s.part(pcm, chunk, wantTimes, subset) }

    @Test fun `eligible steps keep the flow order and the first one decides the mode`() {
        val s = speech(step("a", Engine(EngineNetwork.NONE, false)), step("b", Engine(EngineNetwork.CLOUD, true)))
        assertEquals(listOf("a", "b"), s.steps.map { it.name })
        assertEquals(PassPlan.TURNS, PassModeChoice.choose(s.steps))
        assertEquals("a", s.firstEligible()?.step?.name); assertEquals("b", s.firstBilled()?.step?.name)
    }

    @Test fun `Phone and my server only leaves a cloud step out before any request`() {
        val cloud = Engine(EngineNetwork.CLOUD, true); val phone = Engine(EngineNetwork.NONE, true)
        val s = speech(step("cloud", cloud), step("phone", phone), cloudAllowed = false)
        assertEquals(listOf("phone"), s.steps.map { it.name })
        assertTrue(part(s, Subset.TIMED) is PartResult.Text); assertEquals(0, cloud.calls)
    }

    @Test fun `words mode offers only the steps that give word times, and asks for them`() {
        val untimed = Engine(EngineNetwork.NONE, false); val timed = Engine(EngineNetwork.NONE, true)
        val s = speech(step("untimed", untimed), step("timed", timed))
        val result = part(s, Subset.TIMED) as PartResult.Text
        assertEquals(0, untimed.calls); assertEquals(1, timed.calls)
        assertTrue(timed.requests.single().wantTimes)
        assertEquals("timed", result.producer?.name); assertEquals(listOf("ok"), result.words?.map { it.text })
        assertTrue("the step that sat out is named in the trace", s.trace().any { it.profile == "untimed" && it.outcome == SpeechStepRow.SKIPPED && it.failure == "no_times" })
    }

    @Test fun `turn mode offers only steps that bill nothing per call, and never asks for times`() {
        val cloud = Engine(EngineNetwork.CLOUD, true); val priv = Engine(EngineNetwork.PRIVATE, false)
        val s = speech(step("cloud", cloud), step("server", priv))
        val result = part(s, Subset.FREE, wantTimes = false) as PartResult.Text
        assertEquals(0, cloud.calls); assertEquals(1, priv.calls)
        assertFalse(priv.requests.single().wantTimes); assertEquals("server", result.producer?.name)
    }

    @Test fun `the billed hook fires before a cloud step gets a chunk and never for the phone`() {
        val fired = mutableListOf<Int>()
        val cloud = Engine(EngineNetwork.CLOUD, true) { _, _ -> SpeechOutcome.Text("ok", "en", words = listOf(TimedWord("ok", 0, 400))) }
        val phone = Engine(EngineNetwork.NONE, true)
        val s = speech(step("cloud", cloud), step("phone", phone))
        s.onBilledSend = { fired += cloud.calls }
        part(s, Subset.TIMED)
        assertEquals("before the engine was called", listOf(0), fired)
        val onlyPhone = speech(step("phone", phone)); var count = 0; onlyPhone.onBilledSend = { count++ }
        part(onlyPhone, Subset.TIMED); assertEquals(0, count)
    }

    @Test fun `a failing step moves on and the producer is the step that answered`() {
        val broken = Engine(EngineNetwork.NONE, true) { _, _ -> SpeechOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, note = "broken") }
        val good = Engine(EngineNetwork.NONE, true)
        val s = speech(step("broken", broken), step("good", good))
        assertEquals("good", (part(s, Subset.TIMED) as PartResult.Text).producer?.name)
        // The next part starts where the last one worked.
        part(s, Subset.TIMED, chunk = 1); assertEquals(1, broken.calls)
        s.restart(); part(s, Subset.TIMED, chunk = 2); assertEquals("a restart starts at the first step again", 2, broken.calls)
    }

    @Test fun `a failure of every step is a failed part with the engine's own sentence`() {
        val broken = Engine(EngineNetwork.NONE, true) { _, _ -> SpeechOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, note = "The model stopped.") }
        val result = part(speech(step("broken", broken)), Subset.TIMED) as PartResult.Failed
        assertEquals(FailureKind.SERVER_ERROR, result.kind); assertEquals("The model stopped.", result.note)
    }

    @Test fun `a subset with no step is a bad request that sends nothing`() {
        val cloud = Engine(EngineNetwork.CLOUD, false)
        val result = part(speech(step("cloud", cloud)), Subset.FREE) as PartResult.Failed
        assertEquals(FailureKind.BAD_REQUEST, result.kind); assertEquals(0, cloud.calls)
    }

    @Test fun `Phone and my server only is read when each part is sent, not when the route was captured`() {
        val cloud = Engine(EngineNetwork.CLOUD, true); val phone = Engine(EngineNetwork.NONE, true)
        val s = speech(step("cloud", cloud), step("phone", phone))
        var allowed = true
        s.cloudAllowed = { allowed }
        part(s, Subset.TIMED, chunk = 0); assertEquals(1, cloud.calls)
        allowed = false
        s.restart()
        val result = part(s, Subset.TIMED, chunk = 1) as PartResult.Text
        assertEquals("the switch turned on mid pass: the next part skips the cloud step", 1, cloud.calls)
        assertEquals("phone", result.producer?.name)
    }

    @Test fun `a part goes only to the steps the user was shown`() {
        val shown = Engine(EngineNetwork.NONE, true); val added = Engine(EngineNetwork.NONE, true) { _, _ -> SpeechOutcome.Text("x", "en", words = listOf(TimedWord("x", 0, 100))) }
        val s = speech(step("shown", Engine(EngineNetwork.NONE, true) { _, _ -> SpeechOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, note = "no") }), step("added", added))
        s.restrictTo(setOf("shown/model-shown@NONE@"))
        val result = part(s, Subset.TIMED)
        assertEquals("a step added after the line was read is never used", 0, added.calls)
        assertTrue(result is PartResult.Failed)
    }

    @Test fun `a live Phone and my server only also holds the private address check`() {
        val seen = mutableListOf<Boolean>()
        val priv = Engine(EngineNetwork.PRIVATE, true) { _, req -> seen += req.privateOnly; SpeechOutcome.Text("x", "en", words = listOf(TimedWord("x", 0, 100))) }
        val s = speech(step("server", priv)); var allowed = true; s.cloudAllowed = { allowed }
        part(s, Subset.TIMED); allowed = false; part(s, Subset.TIMED, chunk = 1)
        assertEquals(listOf(false, true), seen)
    }
}
