package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** onphone-speed S3a: the warm-up decision is pure, and what it sends holds no user text. */
class LocalPolishWarmupTest {
    private val gib = 1024L * 1024 * 1024
    private fun warm(
        total: Long = 8 * gib, avail: Long = 3 * gib, speechReady: Boolean = true, phoneFirst: Boolean = true, allowed: Boolean = true,
        skip: LocalPolishPlan.Skip? = null, meeting: Boolean = false, switchOn: Boolean = true,
    ) = LocalPolishWarmup.shouldWarm(total, avail, speechReady, phoneFirst, allowed, skip, meeting, switchOn)

    @Test fun `every condition holding warms`() { assertTrue(warm()) }

    @Test fun `memory thresholds are 7 GiB total and 2_5 GiB free, inclusive`() {
        assertTrue(warm(total = 7 * gib)); assertFalse("under 7 GiB", warm(total = 7 * gib - 1)); assertFalse(warm(total = 6 * gib))
        assertTrue(warm(avail = 5 * gib / 2)); assertFalse("under 2.5 GiB free", warm(avail = 5 * gib / 2 - 1)); assertFalse(warm(avail = 0))
    }

    @Test fun `each other condition on its own turns the warm-up off`() {
        assertFalse("the speech preload has not finished", warm(speechReady = false))
        assertFalse("a cloud or server step is the first eligible one", warm(phoneFirst = false))
        assertFalse("phone polishing is not allowed for this take", warm(allowed = false))
        assertFalse("a meeting", warm(meeting = true))
        assertFalse("the speed switch or flag is off", warm(switchOn = false))
        LocalPolishPlan.Skip.entries.forEach { assertFalse("skipped for ${it.name}", warm(skip = it)) }
    }

    @Test fun `what is sent is the real phone prompt, one word, one token and the first request deadline`() {
        val user = JSONObject(LocalPolishPlan.WARMUP_USER)
        assertEquals("Hello", user.getString("target")); assertEquals(LocalPolishPlan.WARMUP_CHARS, user.getString("target").length)
        assertEquals("", user.getString("before_context")); assertEquals("", user.getString("after_context")); assertEquals(0, user.getJSONArray("dictionary").length())
        assertEquals(1, LocalPolishPlan.WARMUP_MAX_TOKENS)
        val deadline = LocalPolishWarmup.deadlineMs(PolishPrompts.phone())
        assertTrue("it includes the engine start", deadline >= LocalPolishPlan.ENGINE_START_MS)
        assertTrue(deadline in LocalPolishPlan.MIN_DEADLINE_MS..LocalPolishPlan.MAX_DEADLINE_MS)
    }

    private class Runner(val markerCurrent: Boolean = true, val warm: Boolean = false, val onReady: suspend () -> Unit = {}) : LocalPhoneRunner {
        class Call(val model: String, val system: String, val user: String, val maxTokens: Int, val deadlineMs: Long)
        val calls = mutableListOf<Call>(); var verifiedCalls = 0
        var lastGuard: (() -> Boolean)? = null
        // Whatever re-hashes (verified) is never what the warm-up uses: counting it proves the warm-up cannot reach the file lock.
        override suspend fun verified(modelId: String): Boolean { verifiedCalls++; return true }
        override suspend fun ready(modelId: String): Boolean { onReady(); return markerCurrent }
        override fun engineProbablyWarm() = warm
        override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result {
            calls += Call(modelId, system, user, maxTokens, deadlineMs); return LocalPolishHost.Result(1, LocalPolishHost.Kind.TIMEOUT)
        }
        override suspend fun polishGuarded(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long, beforeSend: () -> Boolean): LocalPolishHost.Result {
            lastGuard = beforeSend; return if (beforeSend()) polish(modelId, system, user, maxTokens, deadlineMs) else LocalPolishHost.Result(1, LocalPolishHost.Kind.CANCELLED)
        }
        override fun conditions() = LocalPolishPlan.Conditions(0, 80, false, false, false)
    }

    @Test fun `the warm-up sends the instructions of the take's own style, so the template it builds is the one the take copies`() = runBlocking {
        val e4b = LocalPolishModels.GEMMA_4_E4B
        val polished = Runner(); LocalPolishWarmup.send(polished, e4b.id, styleId = PolishStyles.POLISHED)
        assertEquals(PolishPrompts.phoneFor(PolishStyles.POLISHED, e4b), polished.calls.single().system)
        assertNotEquals(PolishPrompts.phone(), polished.calls.single().system)
        // A model that only does Light gets the Light prompt whatever style was chosen.
        val e2b = Runner(); LocalPolishWarmup.send(e2b, LocalPolishModels.GEMMA_4_E2B.id, styleId = PolishStyles.POLISHED)
        assertEquals(PolishPrompts.phone(), e2b.calls.single().system)
    }

    @Test fun `send makes one ordinary request, and ignores whatever comes back`() = runBlocking {
        val ok = Runner()
        assertTrue(LocalPolishWarmup.send(ok, "gemma-4-e2b-it-litertlm-1"))      // an answer of TIMEOUT is not an error here
        val call = ok.calls.single()
        assertEquals(PolishPrompts.phone(), call.system); assertEquals(LocalPolishPlan.WARMUP_USER, call.user); assertEquals(1, call.maxTokens)
        assertEquals(LocalPolishWarmup.deadlineMs(call.system), call.deadlineMs)
    }

    @Test fun `a stale marker sends nothing and never re-hashes or takes the file lock`() = runBlocking {
        val stale = Runner(markerCurrent = false)
        assertFalse(LocalPolishWarmup.send(stale, "gemma-4-e2b-it-litertlm-1"))
        assertTrue(stale.calls.isEmpty()); assertEquals("the re-hashing check is never called by a warm-up", 0, stale.verifiedCalls)
        assertEquals("a current marker also never calls it", 0, Runner().also { LocalPolishWarmup.send(it, "m") }.verifiedCalls)
    }

    @Test fun `an engine that probably still runs gets no warm-up`() = runBlocking {
        val warm = Runner(warm = true)
        assertFalse(LocalPolishWarmup.send(warm, "gemma-4-e2b-it-litertlm-1")); assertTrue(warm.calls.isEmpty())
    }

    @Test fun `a Stop during the readiness check means nothing is sent`() = runBlocking {
        var wanted = true
        val runner = Runner(onReady = { wanted = false })              // the take ends while the check runs
        assertFalse(LocalPolishWarmup.send(runner, "gemma-4-e2b-it-litertlm-1", stillWanted = { wanted })); assertTrue(runner.calls.isEmpty())
        assertTrue("and while the take goes on it is sent", LocalPolishWarmup.send(Runner(), "gemma-4-e2b-it-litertlm-1", stillWanted = { true }))
    }

    @Test fun `an unreadable battery level stops the warm-up only, not a real request`() {
        val unknown = LocalPolishPlan.Conditions(0, -1, false, false, false)
        assertNull("a real request goes ahead on an unreadable level", LocalPolishPlan.skip(unknown))
        assertNotNull("a warm-up does not", LocalPolishWarmup.skip(unknown))
        assertNull(LocalPolishWarmup.skip(LocalPolishPlan.Conditions(0, 80, false, false, false)))
        assertNotNull(LocalPolishWarmup.skip(LocalPolishPlan.Conditions(0, 10, false, false, false)))
        assertNull("charging with a known level is fine", LocalPolishWarmup.skip(LocalPolishPlan.Conditions(0, 10, true, false, false)))
    }

    @Test fun `the guard is handed to the runner so the connection can ask again inside its lock`() = runBlocking {
        var wanted = true
        val runner = Runner()
        assertTrue(LocalPolishWarmup.send(runner, "gemma-4-e2b-it-litertlm-1", stillWanted = { wanted }))
        wanted = false
        assertFalse("the runner sees the take's answer now, not the one at the time of sending", runner.lastGuard!!())
    }

    @Test fun `the free memory needed follows the model file, a quarter more, and never falls below the 2_5 GiB floor`() {
        val e2b = LocalPolishModels.GEMMA_4_E2B.bytes; val e4b = LocalPolishModels.GEMMA_4_E4B.bytes
        assertEquals(e2b * 125 / 100, LocalPolishWarmup.requiredAvailableBytes(e2b)); assertEquals(e4b * 125 / 100, LocalPolishWarmup.requiredAvailableBytes(e4b))
        assertTrue(LocalPolishWarmup.requiredAvailableBytes(e4b) > LocalPolishWarmup.requiredAvailableBytes(e2b))
        assertEquals("a small model", LocalPolishWarmup.MIN_AVAILABLE_BYTES, LocalPolishWarmup.requiredAvailableBytes(1_000_000_000L))
        assertEquals("unknown size", LocalPolishWarmup.MIN_AVAILABLE_BYTES, LocalPolishWarmup.requiredAvailableBytes(0L))
        assertEquals(LocalPolishWarmup.MIN_AVAILABLE_BYTES, LocalPolishWarmup.requiredAvailableBytes(-5L))
    }

    @Test fun `a warm-up needs the model's own free memory, so enough for the small model is not enough for the large one`() {
        val e2b = LocalPolishModels.GEMMA_4_E2B.bytes; val e4b = LocalPolishModels.GEMMA_4_E4B.bytes
        fun warm(avail: Long, bytes: Long) = LocalPolishWarmup.shouldWarm(8 * gib, avail, true, true, true, null, false, true, modelBytes = bytes)
        val between = LocalPolishWarmup.requiredAvailableBytes(e2b) + 1
        assertTrue(warm(between, e2b)); assertFalse("the large model needs more", warm(between, e4b))
        assertFalse("free memory under the model's need", warm(LocalPolishWarmup.requiredAvailableBytes(e2b) - 1, e2b))
        assertTrue(warm(LocalPolishWarmup.requiredAvailableBytes(e4b), e4b))
        assertTrue("with no model size the floor still applies", warm(LocalPolishWarmup.MIN_AVAILABLE_BYTES, 0L)); assertFalse(warm(LocalPolishWarmup.MIN_AVAILABLE_BYTES - 1, 0L))
    }
}
