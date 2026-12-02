package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The optional sticky policy of [FlowExecutor]: Q6 of the share audio design. Dictation passes none and keeps its own rules (see FlowExecutorTest). */
class StickyFlowPolicyTest {
    private val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 8 }
    private val req get() = SpeechRequest(pcm, setOf("en"), emptyList())
    private var now = 0L
    private val waits = mutableListOf<Long>()
    private fun step(name: String, engine: SpeechEngine) = RouteStep(FlowStep(name, addedAt = 1), name, "model-$name", engine)
    private fun route(vararg steps: RouteStep) = StudioRoute(false, "m", "p", steps = steps.toList(), run = FlowRun())
    private fun policy(
        maxRetries: Int = 3, budgetMs: Long = 120_000, onSwitch: (String, String) -> Unit = { _, _ -> }, stop: () -> Boolean = { false },
        backoff: (Int) -> Long = { 5_000L * it },
    ) = StickyPolicy(maxRetries, budgetMs, backoff, { now }, onSwitch, stop)
    private fun exec(r: StudioRoute, p: StickyPolicy?, chunk: Int = 1) =
        runBlocking { FlowExecutor(wait = { waits += it; now += it }).execute(r, r.steps, r.run!!, req, chunk, p) }

    @Test fun `the same step is asked up to three more times before the next step`() {
        val a = FakeEngine { failed(FailureKind.SERVER_ERROR) }; val b = FakeEngine()
        assertTrue(exec(route(step("a", a), step("b", b)), policy()) is SpeechOutcome.Text)
        assertEquals(4, a.calls); assertEquals(1, b.calls); assertEquals(listOf(5_000L, 10_000L, 15_000L), waits)
    }

    @Test fun `a step that recovers on a retry keeps the piece and nothing is reported`() {
        val a = FakeEngine { if (it < 3) failed(FailureKind.OFFLINE) else SpeechOutcome.Text("a", null) }; val b = FakeEngine()
        var switched = false
        assertEquals("a", (exec(route(step("a", a), step("b", b)), policy(onSwitch = { _, _ -> switched = true })) as SpeechOutcome.Text).text)
        assertEquals(4, a.calls); assertEquals(0, b.calls); assertFalse(switched)
    }

    @Test fun `the switch is reported once with both names and the new step keeps later pieces`() {
        val a = FakeEngine { failed(FailureKind.DEADLINE_OR_BAD_RESPONSE) }; val b = FakeEngine()
        val seen = mutableListOf<Pair<String, String>>()
        val r = route(step("a", a), step("b", b)); val p = policy(onSwitch = { f, t -> seen += f to t })
        exec(r, p, 1); exec(r, p, 2); exec(r, p, 3)
        assertEquals(listOf("a" to "b"), seen); assertEquals(4, a.calls); assertEquals(3, b.calls); assertEquals(1, r.run!!.sticky)
    }

    @Test fun `a Retry-After is honoured and one past the budget moves on at once`() {
        val a = FakeEngine { if (it == 0) failed(FailureKind.RATE_LIMITED, retryAfterMs = 30_000) else SpeechOutcome.Text("a", null) }; val b = FakeEngine()
        exec(route(step("a", a), step("b", b)), policy())
        assertEquals(listOf(30_000L), waits); assertEquals(2, a.calls); assertEquals(0, b.calls)
        waits.clear(); now = 0
        val slow = FakeEngine { failed(FailureKind.RATE_LIMITED, retryAfterMs = 300_000) }; val next = FakeEngine()
        exec(route(step("a", slow), step("b", next)), policy())
        assertTrue("no wait past the budget", waits.isEmpty()); assertEquals(1, slow.calls); assertEquals(1, next.calls)
    }

    @Test fun `the retries never run past the budget in all`() {
        val a = FakeEngine { failed(FailureKind.SERVER_ERROR) }; val b = FakeEngine()
        exec(route(step("a", a), step("b", b)), policy(maxRetries = 10, budgetMs = 20_000, backoff = { 8_000L }))
        assertEquals("8 s and 8 s fit in 20 s, a third does not", listOf(8_000L, 8_000L), waits); assertEquals(3, a.calls)
    }

    @Test fun `a rejected key and a used up allowance move on at once`() {
        listOf(FailureKind.KEY_REJECTED, FailureKind.QUOTA_EXHAUSTED, FailureKind.BAD_REQUEST, FailureKind.TOO_LONG).forEach { kind ->
            val a = FakeEngine { failed(kind) }; val b = FakeEngine()
            assertTrue("$kind", exec(route(step("a", a), step("b", b)), policy()) is SpeechOutcome.Text)
            assertEquals("$kind", 1, a.calls)
        }
        assertTrue(waits.isEmpty())
    }

    @Test fun `with no step left, the last failure is returned after the retries`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) }
        val out = exec(route(step("a", a)), policy())
        assertTrue(out is SpeechOutcome.Failed && out.kind == FailureKind.OFFLINE); assertEquals(4, a.calls)
    }

    @Test fun `stop ends the retries and the flow with a cancelled outcome and nothing sent`() {
        val a = FakeEngine { failed(FailureKind.OFFLINE) }; val b = FakeEngine()
        var stopAfterWaits = 1
        val out = exec(route(step("a", a), step("b", b)), policy(stop = { waits.size >= stopAfterWaits }))
        assertTrue(out is SpeechOutcome.Failed && out.kind == FailureKind.CANCELLED)
        assertEquals("one retry wait, then stop before the second call", 1, a.calls); assertEquals(0, b.calls)
        val c = FakeEngine(); stopAfterWaits = 0
        val stopped = exec(route(step("c", c)), policy(stop = { true }))
        assertTrue(stopped is SpeechOutcome.Failed && stopped.kind == FailureKind.CANCELLED); assertEquals(0, c.calls)
    }

    @Test fun `without a policy dictation keeps its own rules and no retry happens`() {
        val a = FakeEngine { failed(FailureKind.SERVER_ERROR) }; val b = FakeEngine()
        assertTrue(exec(route(step("a", a), step("b", b)), null) is SpeechOutcome.Text)
        assertEquals(1, a.calls); assertTrue(waits.isEmpty())
        val rate = FakeEngine { if (it == 0) failed(FailureKind.RATE_LIMITED, 1000) else SpeechOutcome.Text("late", null) }
        exec(route(step("r", rate)), null)
        assertEquals("the one short wait of dictation is unchanged", listOf(1000L), waits)
    }
}
