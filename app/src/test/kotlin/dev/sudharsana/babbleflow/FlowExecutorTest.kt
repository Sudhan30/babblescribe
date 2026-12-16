package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Test

/** Scripted engine: [script] gets the zero based call number. Records every call and deadline. */
class FakeEngine(
    network: EngineNetwork = EngineNetwork.CLOUD, maxSeconds: Int? = null,
    private val script: suspend (Int) -> SpeechOutcome = { SpeechOutcome.Text("ok", null) },
) : SpeechEngine {
    override val caps = EngineCaps(maxSeconds, null, true, true, null, network)
    var calls = 0
    val deadlines = mutableListOf<StepDeadline>()
    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome {
        deadlines += deadline
        return script(calls++)
    }
}

fun failed(kind: FailureKind, retryAfterMs: Long? = null, note: String = "note $kind", status: Int? = null,
           delivery: Delivery = Delivery.NOT_SENT) = SpeechOutcome.Failed(kind, delivery, retryAfterMs, status, note)

@OptIn(ExperimentalCoroutinesApi::class)
class FlowExecutorTest {
    private val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 8 } // one second
    private val req get() = SpeechRequest(pcm, setOf("en"), emptyList())
    private fun step(name: String, engine: SpeechEngine, enabled: Boolean = true, skipInPrivate: Boolean = false, languages: Set<String>? = null) =
        RouteStep(FlowStep(name, enabled, skipInPrivate, languages, addedAt = 1), name, "model-$name", engine)
    private fun route(steps: List<RouteStep>, privateTake: Boolean = false, cloudAllowed: Boolean = true, onEmpty: OnEmpty = OnEmpty.STOP) =
        StudioRoute(false, "m", "p", steps = steps, run = FlowRun(), privateTake = privateTake, cloudAllowed = cloudAllowed, onEmpty = onEmpty)
    private fun exec(route: StudioRoute, chunk: Int = 1, waits: MutableList<Long> = mutableListOf()) =
        runBlocking { FlowExecutor { waits += it }.execute(route, route.steps, route.run!!, req, chunk) }

    @Test fun `sticky index sends later chunks to the step that last worked`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) };val b = FakeEngine()
        val r = route(listOf(step("a", a), step("b", b)))
        assertTrue(exec(r, 1) is SpeechOutcome.Text);assertTrue(exec(r, 2) is SpeechOutcome.Text);assertTrue(exec(r, 3) is SpeechOutcome.Text)
        assertEquals(1, a.calls);assertEquals(3, b.calls);assertEquals(1, r.run!!.sticky)
    }
    @Test fun `the failure that is kept names its step and carries the refusal flag`() {
        fun refused() = FakeEngine { SpeechOutcome.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, status = 404, note = "raw", modelHint = true) }
        // The refused step is the best failure: BAD_REQUEST outranks OFFLINE.
        val a = refused();val b = FakeEngine { failed(FailureKind.OFFLINE) }
        val out = exec(route(listOf(step("a", a), step("b", b)))) as SpeechOutcome.Failed
        assertTrue(out.modelHint);assertEquals("s-a", out.stepId);assertEquals(1, b.calls)
        // A higher ranked failure from another step wins and carries no flag and its own step.
        val key = exec(route(listOf(step("a", refused()), step("b", FakeEngine { failed(FailureKind.KEY_REJECTED) })))) as SpeechOutcome.Failed
        assertFalse(key.modelHint);assertEquals("s-b", key.stepId)
        // One failed step keeps today's words, with the step added.
        val only = exec(route(listOf(step("a", refused())))) as SpeechOutcome.Failed
        assertEquals("raw", only.note);assertEquals("s-a", only.stepId)
        // A step that moved on to a working one leaves no failure at all.
        assertTrue(exec(route(listOf(step("a", refused()), step("b", FakeEngine())))) is SpeechOutcome.Text)
    }
    @Test fun `every non empty failure kind moves on to the next step exactly once`() {
        listOf(FailureKind.OFFLINE, FailureKind.KEY_REJECTED, FailureKind.QUOTA_EXHAUSTED, FailureKind.TOO_LONG, FailureKind.BAD_REQUEST,
            FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE, FailureKind.RATE_LIMITED).forEach { kind ->
            val a = FakeEngine { failed(kind, retryAfterMs = 100) };val b = FakeEngine()
            // a later step exists, so even a short Retry-After must not wait or repeat a
            assertTrue("$kind", exec(route(listOf(step("a", a), step("b", b)))) is SpeechOutcome.Text)
            assertEquals("$kind", 1, a.calls);assertEquals("$kind", 1, b.calls)
        }
    }
    @Test fun `a short rate limit waits once only on the last eligible step`() {
        val waits = mutableListOf<Long>()
        val a = FakeEngine { if (it == 0) failed(FailureKind.RATE_LIMITED, 1000) else SpeechOutcome.Text("late", null) }
        assertEquals("late", (exec(route(listOf(step("a", a))), waits = waits) as SpeechOutcome.Text).text)
        assertEquals(listOf(1000L), waits);assertEquals(2, a.calls)
        // A disabled later step does not count as eligible.
        val a2 = FakeEngine { if (it == 0) failed(FailureKind.RATE_LIMITED, 1500) else SpeechOutcome.Text("late", null) }
        assertTrue(exec(route(listOf(step("a", a2), step("off", FakeEngine(), enabled = false)))) is SpeechOutcome.Text);assertEquals(2, a2.calls)
    }
    @Test fun `a long or unknown Retry-After never waits and a second rate limit is final`() {
        val waits = mutableListOf<Long>()
        val slow = FakeEngine { failed(FailureKind.RATE_LIMITED, 2000) }
        assertTrue(exec(route(listOf(step("a", slow))), waits = waits) is SpeechOutcome.Failed);assertEquals(1, slow.calls)
        val unknown = FakeEngine { failed(FailureKind.RATE_LIMITED) }
        exec(route(listOf(step("a", unknown))), waits = waits);assertEquals(1, unknown.calls)
        val twice = FakeEngine { failed(FailureKind.RATE_LIMITED, 500) }
        exec(route(listOf(step("a", twice))), waits = waits);assertEquals(2, twice.calls);assertTrue(waits.isEmpty().not() && waits.size == 1)
    }
    @Test fun `empty text stops the flow by default and can try the next step`() {
        val a = FakeEngine { failed(FailureKind.EMPTY, delivery = Delivery.MAYBE_PROCESSED) };val b = FakeEngine()
        assertEquals(FailureKind.EMPTY, (exec(route(listOf(step("a", a), step("b", b)))) as SpeechOutcome.Failed).kind);assertEquals(0, b.calls)
        val a2 = FakeEngine { failed(FailureKind.EMPTY) };val b2 = FakeEngine()
        assertTrue(exec(route(listOf(step("a", a2), step("b", b2)), onEmpty = OnEmpty.TRY_NEXT)) is SpeechOutcome.Text);assertEquals(1, b2.calls)
    }
    @Test fun `a cancelled outcome stops and so does cancelling the coroutine`() = runTest {
        val a = FakeEngine { failed(FailureKind.CANCELLED) };val b = FakeEngine()
        assertEquals(FailureKind.CANCELLED, (exec(route(listOf(step("a", a), step("b", b)))) as SpeechOutcome.Failed).kind);assertEquals(0, b.calls)
        val gate = CompletableDeferred<SpeechOutcome>();val slow = FakeEngine { gate.await() };val next = FakeEngine()
        val r = route(listOf(step("slow", slow), step("next", next)))
        val job = launch { FlowExecutor().execute(r, r.steps, r.run!!, req, 1) }
        advanceUntilIdle();job.cancel();advanceUntilIdle()
        assertTrue(job.isCancelled);assertEquals(1, slow.calls);assertEquals(0, next.calls)
    }
    @Test fun `when every step fails the most informative failure is returned`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE, note = "Unable to reach it") };val b = FakeEngine { failed(FailureKind.KEY_REJECTED, note = "Server rejected the pairing token", status = 401) }
        val out = exec(route(listOf(step("a", a), step("b", b)))) as SpeechOutcome.Failed
        assertEquals(FailureKind.KEY_REJECTED, out.kind);assertEquals("b: Server rejected the pairing token", out.note)
        val single = exec(route(listOf(step("a", FakeEngine { failed(FailureKind.SERVER_ERROR, note = "Transcription server returned HTTP 503") })))) as SpeechOutcome.Failed
        assertEquals("Transcription server returned HTTP 503", single.note)
    }
    @Test fun `a step that may have been billed taints the failure a retry will read`() {
        val maybe = FakeEngine { failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, delivery = Delivery.MAYBE_PROCESSED) }
        val busy = FakeEngine { failed(FailureKind.RATE_LIMITED) }
        val out = exec(route(listOf(step("a", maybe), step("b", busy)))) as SpeechOutcome.Failed
        assertEquals(FailureKind.RATE_LIMITED, out.kind);assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
        val clean = exec(route(listOf(step("a", FakeEngine { failed(FailureKind.OFFLINE) }), step("b", busy)))) as SpeechOutcome.Failed
        assertEquals(Delivery.NOT_SENT, clean.delivery)
    }
    @Test fun `a cancelled step after a billed one still reads as maybe processed`() {
        val maybe = FakeEngine { failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, delivery = Delivery.MAYBE_PROCESSED) }
        val timedOut = FakeEngine { failed(FailureKind.CANCELLED) }
        val out = exec(route(listOf(step("a", maybe), step("b", timedOut)))) as SpeechOutcome.Failed
        assertEquals(FailureKind.CANCELLED, out.kind);assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
        val single = exec(route(listOf(step("a", FakeEngine { failed(FailureKind.CANCELLED) })))) as SpeechOutcome.Failed
        assertEquals(Delivery.NOT_SENT, single.delivery)
    }
    @Test fun `an empty answer that may have been billed taints a later failure when empty tries the next step`() {
        val empty = FakeEngine { failed(FailureKind.EMPTY, delivery = Delivery.MAYBE_PROCESSED) }
        val offline = FakeEngine { failed(FailureKind.OFFLINE) }
        val out = exec(route(listOf(step("a", empty), step("b", offline)), onEmpty = OnEmpty.TRY_NEXT)) as SpeechOutcome.Failed
        assertEquals(FailureKind.OFFLINE, out.kind);assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
    }
    @Test fun `phone and my server only makes zero calls to cloud engines`() {
        val cloud = FakeEngine(EngineNetwork.CLOUD);val mine = FakeEngine(EngineNetwork.PRIVATE);val phone = FakeEngine(EngineNetwork.NONE)
        val r = route(listOf(step("cloud", cloud), step("mine", mine), step("phone", phone)), cloudAllowed = false)
        assertTrue(exec(r) is SpeechOutcome.Text);assertEquals(0, cloud.calls);assertEquals(1, mine.calls)
        val only = FakeEngine(EngineNetwork.CLOUD)
        val out = exec(route(listOf(step("cloud", only)), cloudAllowed = false)) as SpeechOutcome.Failed
        assertEquals(0, only.calls);assertTrue(out.note.contains("Phone and my server only"))
    }
    @Test fun `filters skip without a request and are traced`() {
        fun engines() = List(5) { FakeEngine(maxSeconds = if (it == 3) 0 else null) }
        fun steps(e: List<FakeEngine>) = listOf(step("off", e[0], enabled = false), step("priv", e[1], skipInPrivate = true),
            step("lang", e[2], languages = setOf("ta")), step("long", e[3]), step("ok", e[4]))
        val e = engines();val open = route(steps(e))
        assertTrue(exec(open) is SpeechOutcome.Text)
        assertEquals(1, e[1].calls) // not a private take, so skipInPrivate does not apply
        assertEquals(listOf("disabled"), open.run!!.trace().filter { it.outcome == "skipped" }.mapNotNull { it.failure })
        val p = engines();val private = route(steps(p), privateTake = true)
        assertTrue(exec(private) is SpeechOutcome.Text)
        assertEquals(listOf(0, 0, 0, 0, 1), p.map { it.calls })
        assertTrue(private.run!!.trace().isEmpty()) // private takes keep no trace
        val t = engines();val traced = route(steps(t).drop(1).take(3) + step("ok", t[4]))
        exec(traced.copy(privateTake = false, steps = traced.steps.filterNot { it.name == "priv" }))
        assertEquals(listOf("language", "too_long"), traced.run!!.trace().filter { it.outcome == "skipped" }.mapNotNull { it.failure })
    }
    @Test fun `deadlines are short while a later step exists and unchanged for the last or only step`() {
        val mine = FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) }
        val cloud = FakeEngine(EngineNetwork.CLOUD) { failed(FailureKind.OFFLINE) }
        val last = FakeEngine(EngineNetwork.CLOUD)
        exec(route(listOf(step("mine", mine), step("cloud", cloud), step("last", last))))
        assertEquals(StepDeadline(2_500, 8_500), mine.deadlines.single())
        assertEquals(StepDeadline(5_000, 8_500), cloud.deadlines.single())
        assertEquals(StepDeadline.SINGLE_STEP, last.deadlines.single())
        val only = FakeEngine();exec(route(listOf(step("only", only))))
        assertEquals(StepDeadline.SINGLE_STEP, only.deadlines.single())
    }
}
