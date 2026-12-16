package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** The polishing flow's fallback rules (ADR-004 section 3), driven with fakes: no network, no clock, no sleeping. */
class PolishExecutorTest {
    private var now = 1_000_000L
    private val waits = mutableListOf<Long>()

    /** A step that answers from a script: the nth call (from 0) throws the nth entry when it is an exception, else returns "ok". */
    private class Script(vararg val answers: Any?) {
        var calls = 0
        fun next(): String {
            val a = answers.getOrNull(calls) ?: answers.lastOrNull() ?: "ok"
            calls++
            if (a is Throwable) throw a
            return a as? String ?: "ok"
        }
    }

    private fun info(name: String, cloud: Boolean = true, paired: Boolean = false) = PolishStepInfo(name, "model-$name", cloud, paired)
    private fun executor(vararg steps: PolishStepInfo, cloudOff: Boolean = false) =
        PolishExecutor(steps.toList(), cloudOff, wait = { waits += it; now += it }, now = { now })

    private suspend fun PolishExecutor.section(scripts: List<Script>) = run { i -> scripts[i].next() }
    private fun <T> PolishOutcome<T>.text() = (this as PolishOutcome.Ok).value

    private val rejected get() = IllegalArgumentException("guard")
    private fun http(code: Int, retryAfterMs: Long? = null, quota: Boolean = false, outcome: String = "") =
        CleanupHttpException(code, outcome, "", retryAfterMs, quota)

    @Before fun clock() { LabelGate.clock = { now } }
    @After fun release() { LabelGate.release(); LabelGate.clock = { System.nanoTime() / 1_000_000 } }

    @Test fun `a guard rejection moves to the next step for that section and leaves the step's health alone`() = runBlocking {
        val a = Script(rejected, rejected)
        val b = Script()
        val e = executor(info("A"), info("B"))
        assertEquals("ok", e.section(listOf(a, b)).text())
        assertEquals("ok", e.section(listOf(a, b)).text())
        // The sticky step is B after the first section, so A is not asked again: a rejection never kills a step, but sticking does.
        assertEquals(1, a.calls)
        assertEquals(2, b.calls)
        assertEquals(1, e.sticky)
    }

    @Test fun `a rejection on every step fails the section and each step is asked again on the next one`() = runBlocking {
        val a = Script(rejected)
        val b = Script(rejected)
        val e = executor(info("A"), info("B"))
        assertTrue(e.section(listOf(a, b)) is PolishOutcome.Failed)
        assertTrue(e.section(listOf(a, b)) is PolishOutcome.Failed)
        assertEquals(2, a.calls)
        assertEquals(2, b.calls)
        assertTrue("rejections never exhaust the flow", !e.exhausted())
    }

    @Test fun `the run sticks to the step that last worked`() = runBlocking {
        val a = Script(http(500), "ok")
        val b = Script()
        val e = executor(info("A"), info("B"))
        e.section(listOf(a, b))
        e.section(listOf(a, b))
        e.section(listOf(a, b))
        assertEquals(1, a.calls)
        assertEquals(3, b.calls)
    }

    @Test fun `a rejected key skips the step for the rest of the run`() = runBlocking {
        val a = Script(http(401), "ok")
        val b = Script(rejected)
        val e = executor(info("A"), info("B"))
        e.section(listOf(a, b))
        e.section(listOf(a, b))
        assertEquals("A asked once only", 1, a.calls)
        assertEquals(2, b.calls)
    }

    @Test fun `a used up allowance skips the step for the rest of the run`() = runBlocking {
        val a = Script(http(402), "ok")
        val b = Script(rejected)
        val e = executor(info("A"), info("B"))
        e.section(listOf(a, b))
        e.section(listOf(a, b))
        assertEquals(1, a.calls)
        val quota = Script(http(429, quota = true), "ok")
        val e2 = executor(info("Q"), info("B"))
        e2.section(listOf(quota, Script(rejected)))
        e2.section(listOf(quota, Script(rejected)))
        assertEquals(1, quota.calls)
    }

    @Test fun `a step that is not set up is skipped for the rest of the run`() = runBlocking {
        val a = Script(http(503, outcome = "unconfigured"), "ok")
        val b = Script(rejected)
        val e = executor(info("A", cloud = false, paired = true), info("B"))
        e.section(listOf(a, b))
        e.section(listOf(a, b))
        assertEquals(1, a.calls)
    }

    @Test fun `a prompt the server refuses and an unsupported custom style skip the step`() = runBlocking {
        val prompt = Script(CleanupHttpException(422, "", "", null, false, "prompt"), "ok")
        val e = executor(info("P"), info("B"))
        e.section(listOf(prompt, Script(rejected)))
        e.section(listOf(prompt, Script(rejected)))
        assertEquals(1, prompt.calls)
        val custom = Script(CleanupFailure("custom_unsupported"), "ok")
        val e2 = executor(info("C"), info("B"))
        e2.section(listOf(custom, Script(rejected)))
        e2.section(listOf(custom, Script(rejected)))
        assertEquals(1, custom.calls)
    }

    @Test fun `a refused model skips the step after the first section`() = runBlocking {
        val refused = Script(CleanupHttpException(404, "", "", null, false, "", true), "ok")
        val e = executor(info("R"), info("B"))
        e.section(listOf(refused, Script(rejected)))
        e.section(listOf(refused, Script(rejected)))
        assertEquals("asked for the first section only, not for the second", 1, refused.calls)
        // One failure is enough, also for a step that stands alone: the run then has no step left to ask.
        val alone = Script(CleanupHttpException(400, "", "", null, false, "", true), "ok")
        val e2 = executor(info("S"))
        assertTrue(e2.section(listOf(alone)) is PolishOutcome.Failed)
        assertTrue(e2.exhausted())
        assertEquals(1, alone.calls)
    }

    @Test fun `a context length error and a rate limit never drop a working step`() = runBlocking {
        // The strict rule never flags a "maximum context length" answer, so the executor sees a plain 400 and keeps the step for the next section.
        val long = Script(CleanupHttpException(400, "", "This model's maximum context length is 8192 tokens"), "ok")
        val e = executor(info("L"))
        assertTrue(e.section(listOf(long)) is PolishOutcome.Failed)
        assertTrue("one 400 does not end the step", !e.exhausted())
        assertEquals("ok", e.section(listOf(long)).text())
        assertEquals(2, long.calls)
        val busy = Script(http(429, retryAfterMs = 30_000), "ok")
        val e2 = executor(info("B"))
        assertTrue(e2.section(listOf(busy)) is PolishOutcome.Failed)
        now += 30_001
        assertEquals("ok", e2.section(listOf(busy)).text())
        assertEquals(2, busy.calls)
    }

    @Test fun `a rate limit cools the step until Retry-After and then asks it again`() = runBlocking {
        val a = Script(http(429, retryAfterMs = 30_000), "ok")
        val e = executor(info("A"))
        assertTrue(e.section(listOf(a)) is PolishOutcome.Failed)
        assertEquals("a long Retry-After is never waited out", emptyList<Long>(), waits)
        assertTrue(e.exhausted())
        val before = a.calls
        assertTrue("cooling: no request", e.section(listOf(a)) is PolishOutcome.Failed)
        assertEquals(before, a.calls)
        now += 30_001
        assertEquals("ok", e.section(listOf(a)).text())
    }

    @Test fun `a rate limit without Retry-After cools for 60 seconds`() = runBlocking {
        val a = Script(http(429), "ok")
        val e = executor(info("A"))
        e.section(listOf(a))
        now += 59_000
        assertTrue(e.exhausted())
        now += 2_000
        assertTrue(!e.exhausted())
    }

    @Test fun `a short Retry-After is waited out once and only on the last eligible step`() = runBlocking {
        val last = Script(http(429, retryAfterMs = 1_000), "ok")
        val e = executor(info("A"))
        assertEquals("ok", e.section(listOf(last)).text())
        assertEquals(listOf(1_000L), waits)
        assertEquals(2, last.calls)

        waits.clear()
        val first = Script(http(429, retryAfterMs = 1_000), "ok")
        val second = Script()
        val e2 = executor(info("A"), info("B"))
        assertEquals("ok", e2.section(listOf(first, second)).text())
        assertTrue("a step with a later one never waits", waits.isEmpty())
        assertEquals(1, first.calls)
    }

    @Test fun `a Retry-After over one and a half seconds is not waited out even on the last step`() = runBlocking {
        val a = Script(http(429, retryAfterMs = 1_501), "ok")
        val e = executor(info("A"))
        assertTrue(e.section(listOf(a)) is PolishOutcome.Failed)
        assertTrue(waits.isEmpty())
        assertEquals(1, a.calls)
    }

    @Test fun `two server errors or timeouts in a row skip the step`() = runBlocking {
        val a = Script(http(500))
        val e = executor(info("A"))
        e.section(listOf(a))
        assertTrue(!e.exhausted())
        e.section(listOf(a))
        assertTrue(e.exhausted())
        e.section(listOf(a))
        assertEquals("the third section sends nothing", 2, a.calls)

        val t = Script(java.io.InterruptedIOException("timeout"))
        val e2 = executor(info("T"))
        e2.section(listOf(t))
        e2.section(listOf(t))
        e2.section(listOf(t))
        assertEquals(2, t.calls)
    }

    @Test fun `a success resets the count of failures in a row`() = runBlocking {
        val a = Script(http(500), "ok", http(500), "ok", http(500))
        val e = executor(info("A"))
        repeat(5) { e.section(listOf(a)) }
        assertEquals("never two failures in a row, so never skipped", 5, a.calls)
        assertTrue(!e.exhausted())
    }

    @Test fun `an offline step on the user's own network is skipped after one failure and a cloud step after two`() = runBlocking {
        val own = Script(IOException("no route"))
        val e = executor(info("Own", cloud = false))
        e.section(listOf(own))
        assertTrue(e.exhausted())
        assertEquals(1, own.calls)

        val cloud = Script(IOException("no route"))
        val e2 = executor(info("Cloud"))
        e2.section(listOf(cloud))
        assertTrue(!e2.exhausted())
        e2.section(listOf(cloud))
        assertTrue(e2.exhausted())
        assertEquals(2, cloud.calls)
    }

    @Test fun `requests never exceed sections times eligible steps`() = runBlocking {
        val scripts = List(3) { Script(rejected) }
        val e = executor(info("A"), info("B"), info("C"))
        repeat(5) { e.section(scripts) }
        assertEquals(15, e.requests)
        assertEquals(15, scripts.sumOf { it.calls })
    }

    @Test fun `when every step is skipped for the run the remaining sections send nothing`() = runBlocking {
        val scripts = listOf(Script(http(401)), Script(http(403)))
        val e = executor(info("A"), info("B"))
        e.section(scripts)
        assertTrue(e.exhausted())
        val out = e.section(scripts) as PolishOutcome.Failed
        assertNull(out.error)
        assertEquals(2, e.requests)
    }

    @Test fun `cloud steps are skipped when the gate is on and a private step is still asked`() = runBlocking {
        val cloud = Script()
        val paired = Script()
        val e = executor(info("Cloud"), info("Server", cloud = false, paired = true), cloudOff = true)
        assertEquals("ok", e.section(listOf(cloud, paired)).text())
        assertEquals("a cloud step never runs under Phone and my server only, or in a private take", 0, cloud.calls)
        assertEquals(1, paired.calls)
        assertEquals(PolishStepRow.SKIPPED, e.rows().first { it.profile == "Cloud" }.outcome)
        assertEquals("cloud_off", e.rows().first { it.profile == "Cloud" }.failure)
    }

    @Test fun `with the gate off the same cloud step is asked first`() = runBlocking {
        val cloud = Script()
        val paired = Script()
        val e = executor(info("Cloud"), info("Server", cloud = false, paired = true), cloudOff = false)
        e.section(listOf(cloud, paired))
        assertEquals(1, cloud.calls)
        assertEquals(0, paired.calls)
    }

    @Test fun `a flow of only cloud steps is exhausted at once when the gate is on`() = runBlocking {
        val cloud = Script()
        val e = executor(info("Cloud"), cloudOff = true)
        assertTrue(e.exhausted())
        val out = e.section(listOf(cloud)) as PolishOutcome.Failed
        assertNull(out.error)
        assertEquals(0, cloud.calls)
    }

    @Test fun `the paired step waits for a running Themes job instead of moving to the cloud`() = runBlocking {
        var polls = 0
        LabelGate.hold(20_000) { ++polls >= 3 }
        val paired = Script(http(429), "on my server")
        val cloud = Script()
        val e = executor(info("Server", cloud = false, paired = true), info("Cloud"))
        assertEquals("on my server", e.section(listOf(paired, cloud)).text())
        assertEquals("asked once more, never a third time", 2, paired.calls)
        assertEquals(0, cloud.calls)
        assertEquals(3, polls)
        assertEquals(3, waits.size)
    }

    @Test fun `without a Themes job a busy paired server cools and the cloud step takes over`() = runBlocking {
        val paired = Script(http(429, retryAfterMs = 20_000))
        val cloud = Script()
        val e = executor(info("Server", cloud = false, paired = true), info("Cloud"))
        assertEquals("ok", e.section(listOf(paired, cloud)).text())
        assertEquals(1, paired.calls)
        assertEquals(1, cloud.calls)
    }

    @Test fun `a Themes job that never frees up does not stall polishing or ask the server a third time`() = runBlocking {
        LabelGate.hold(60_000) { null }
        val paired = Script(http(429))
        val cloud = Script()
        val e = executor(info("Server", cloud = false, paired = true), info("Cloud"))
        assertEquals("ok", e.section(listOf(paired, cloud)).text())
        assertEquals(2, paired.calls)
        assertEquals(1, cloud.calls)
    }

    @Test fun `the trace names who polished, who failed and who was skipped, and the producer is the busiest step`() = runBlocking {
        val a = Script(http(401))
        val b = Script()
        val e = executor(info("A"), info("B"), info("C", cloud = true), cloudOff = false)
        e.section(listOf(a, b, Script()))
        e.section(listOf(a, b, Script()))
        val rows = e.rows()
        assertEquals(listOf("A", "B"), rows.map { it.profile })
        assertEquals(PolishStepRow.FAILED, rows[0].outcome)
        assertEquals(PolishStepRow.OK, rows[1].outcome)
        assertEquals(2, rows[1].sections)
        assertEquals(1, e.producer())
        assertNotNull(rows[0].failure)
    }

    @Test fun `the best failure is the one that needs the owner to act`() = runBlocking {
        val a = Script(http(500))
        val b = Script(http(401))
        val e = executor(info("A"), info("B"))
        val out = e.section(listOf(a, b)) as PolishOutcome.Failed
        assertEquals(1, out.step)
        assertEquals(2, out.failedSteps)
    }

    @Test fun `trace rows survive the history JSON round trip and are cut to the contract`() {
        val row = PolishStepRow("OpenRouter", "m", PolishStepRow.OK, null, 3)
        assertEquals(listOf(row), PolishStepRow.listFromJson(PolishStepRow.listToJson(listOf(row))))
        val long = PolishStepRow("x".repeat(500), "m".repeat(500), "weird", "OFFLINE", 999_999_999).clamped()
        assertTrue(long.valid())
        assertEquals(PolishStepRow.FAILED, long.outcome)
    }

    // Security audit fixes

    @Test fun `the check before a request runs before every request and its failure ends the run, not the step`() = runBlocking {
        var checks = 0
        val a = Script(http(500))
        val b = Script()
        val e = PolishExecutor(listOf(info("A"), info("B")), false, wait = { waits += it; now += it }, now = { now }) {
            checks++
            if (checks == 2) throw IllegalStateException("flow changed")
        }
        val failure = runCatching { e.run { i -> listOf(a, b)[i].next() } }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("B never got a request after the check failed", 0, b.calls)
        assertEquals(1, a.calls)
    }

    @Test fun `the check also runs before the request that follows a short rate limit wait`() = runBlocking {
        var checks = 0
        val a = Script(http(429, retryAfterMs = 1_000), "ok")
        val e = PolishExecutor(listOf(info("A")), false, wait = { waits += it; now += it }, now = { now }) {
            checks++
            if (checks == 2) throw IllegalStateException("flow changed during the wait")
        }
        assertTrue(runCatching { e.run { a.next() } }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, a.calls)
    }

    @Test fun `the check also runs after the wait for a Themes job`() = runBlocking {
        LabelGate.hold(20_000) { true }
        var checks = 0
        val paired = Script(http(429), "ok")
        val e = PolishExecutor(listOf(info("Server", cloud = false, paired = true)), false, wait = { waits += it; now += it }, now = { now }) {
            checks++
            if (checks == 2) throw IllegalStateException("flow changed during the wait")
        }
        assertTrue(runCatching { e.run { paired.next() } }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, paired.calls)
    }

    @Test fun `an outer timeout is not a step failure and the next step is not asked`() {
        val second = Script()
        val result = runCatching {
            runBlocking {
                kotlinx.coroutines.withTimeout(50) {
                    val e = executor(info("A"), info("B"))
                    e.run { i -> if (i == 0) { kotlinx.coroutines.delay(10_000); "late" } else second.next() }
                }
            }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(0, second.calls)
    }

    @Test fun `a step's own timeout is still only that step's failure`() = runBlocking {
        val a = Script(kotlinx.coroutines.withTimeoutOrNull(1) { kotlinx.coroutines.delay(1_000) } ?: java.io.InterruptedIOException("timeout"))
        val own = suspend { kotlinx.coroutines.withTimeout(5) { kotlinx.coroutines.delay(10_000); "late" } }
        val b = Script()
        val e = executor(info("A"), info("B"))
        assertEquals("ok", e.run { i -> if (i == 0) own() else b.next() }.text())
        assertEquals(1, b.calls)
        assertNotNull(a)
    }

    @Test fun `a row from a backup drops an unknown failure word and strips control and direction characters`() {
        val json = org.json.JSONArray()
            .put(org.json.JSONObject().put("profile", "Good").put("model", "m").put("outcome", "failed").put("failure", "SERVER_ERROR").put("sections", 0))
            .put(org.json.JSONObject().put("profile", "Evil").put("model", "m").put("outcome", "failed").put("failure", "<script>").put("sections", 0))
            .put(org.json.JSONObject().put("profile", "Ab\u202Ec\u0007d").put("model", "x\u2066y").put("outcome", "ok").put("sections", 1))
        val rows = PolishStepRow.listFromJson(json)
        assertEquals(listOf("Good", "Abcd"), rows.map { it.profile })
        assertEquals("xy", rows[1].model)
        assertTrue(rows.all { it.valid() })
        assertTrue(!PolishStepRow("Ab\u202Ec", "m", "ok", null, 1).valid())
        assertTrue(!PolishStepRow("A", "m", "failed", "free text", 0).valid())
        assertTrue(PolishStepRow("A", "m", "skipped", "cloud_off", 0).valid())
    }

    @Test fun `the connection id travels with a row and is cut to its contract`() {
        val row = PolishStepRow("A", "m", "ok", null, 1, "p_7f3a")
        assertEquals("p_7f3a", PolishStepRow.fromJson(row.json())?.connection)
        assertEquals("", PolishStepRow.fromJson(row.copy(connection = "").json())?.connection)
        assertEquals(PolishStepRow.MAX_ID, row.copy(connection = "x".repeat(500)).clamped().connection.length)
    }
}
