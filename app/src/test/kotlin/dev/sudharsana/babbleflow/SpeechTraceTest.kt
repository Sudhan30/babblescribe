package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechTraceTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val key = "sk-FIXTURE-KEY-123"
    private val url = "https://api.example.com/v1/audio?key=$key&token=abc"
    private val body = "{\"error\":{\"message\":\"RAW PROVIDER BODY\"}}"
    private val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 8 }

    private fun step(name: String, e: SpeechEngine) = RouteStep(FlowStep(name, addedAt = 1), name, "m-$name", e, key = key)

    private fun runTrace(chunks: Int = 3): FlowRun {
        val a = FakeEngine { failed(FailureKind.SERVER_ERROR, note = "$url $body", status = 503, delivery = Delivery.MAYBE_PROCESSED) }
        val b = FakeEngine { SpeechOutcome.Text("the secret transcript words", "en") }
        val route = StudioRoute(false, "m", "p", steps = listOf(step("A", a), step("B", b)), run = FlowRun())
        runBlocking { for (i in 1..chunks) FlowExecutor().execute(route, route.steps, route.run!!, SpeechRequest(pcm, setOf("en"), emptyList()), i) }
        return route.run!!
    }

    @Test fun `consecutive identical rows merge and the first failure is a distinct row`() {
        val rows = runTrace().trace()
        assertEquals(listOf("failed", "ok"), rows.map { it.outcome })
        assertEquals(1, rows[0].chunkTo);assertEquals(1, rows[1].chunkFrom);assertEquals(3, rows[1].chunkTo)
        assertEquals(3000L, rows[1].audioMs);assertTrue(rows[0].maybePaid);assertEquals(503, rows[0].status);assertEquals("SERVER_ERROR", rows[0].failure)
    }
    @Test fun `the producer is the step with the most audio`() {
        assertEquals(FlowRun.Producer("B", "m-B", false), runTrace().producer())
    }
    @Test fun `rows are capped at 64`() {
        val run = FlowRun()
        repeat(200) { run.record(SpeechStepRow(it, it, "p$it", "m", "ok", null, null, 1, 1, false)) }
        assertEquals(SpeechStepRow.MAX_ROWS, run.trace().size)
    }
    @Test fun `the trace round trips through the encrypted entry payload`() {
        val rows = runTrace().trace()
        val entry = TranscriptEntry(text = "hello", speechSteps = rows)
        val back = TranscriptEntry.fromJson(org.json.JSONObject(entry.json().toString()))
        assertEquals(rows, back.speechSteps);assertFalse(back.mixed)
        val two = rows + rows.last().copy(profile = "C")
        assertTrue(TranscriptEntry(text = "x", speechSteps = two).mixed)
        assertTrue(TranscriptEntry.fromJson(org.json.JSONObject(TranscriptEntry(text = "x").json().toString())).speechSteps.isEmpty())
    }
    @Test fun `the serialized trace holds no key, URL query, provider body or transcript text`() {
        val run = runTrace()
        val json = SpeechStepRow.listToJson(run.trace()).toString() + TranscriptEntry(text = "hello", original = "the secret transcript words", speechSteps = run.trace()).json().getJSONArray("speech_steps")
        listOf(key, "?key=", "token=abc", "RAW PROVIDER BODY", "api.example.com", "secret transcript").forEach { assertFalse(it, json.contains(it)) }
    }
    @Test fun `speechStepLine reads as plain text`() {
        val rows = runTrace().trace()
        assertTrue(speechStepLine(c, rows[0]).contains("Failed, server error (HTTP 503), may have been charged"))
        assertTrue(speechStepLine(c, rows[1]).startsWith("Parts 1 to 3 · B · m-B · Done in"))
    }
}
