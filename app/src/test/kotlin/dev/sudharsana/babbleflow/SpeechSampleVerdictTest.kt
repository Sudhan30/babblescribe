package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechSampleResult.Verdict
import org.junit.Assert.*
import org.junit.Test

/** [SpeechSample.explain] is pure: each outcome gives one verdict and one note, and the sentence behind the note holds no HTTP code and none of the service's words. */
class SpeechSampleVerdictTest {
    private val marker = "ZEBRAMARKER"
    private val connection = Connection("c1", "Together", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.invalid/v1")
    private val paired = Connection(PAIRED_SERVER_ID, "My server", ConnectionKind.PAIRED, "https://gpu.example.invalid/v1")

    private fun failed(
        kind: FailureKind, status: Int? = null, note: String = "$marker engine words", modelHint: Boolean = false, addressRefused: Boolean = false,
        jsonAnswer: Boolean = false,
    ) = SpeechOutcome.Failed(kind, Delivery.MAYBE_PROCESSED, status = status, note = note, modelHint = modelHint, addressRefused = addressRefused, jsonAnswer = jsonAnswer)

    private fun explain(o: SpeechOutcome, c: Connection = connection) = SpeechSample.explain(o, c)

    private fun check(expectedVerdict: Verdict, expectedNote: ConnectionNote, o: SpeechOutcome, c: Connection = connection) {
        val r = explain(o, c)
        assertEquals(o.toString(), expectedVerdict, r.verdict)
        assertEquals(o.toString(), expectedNote, r.note)
        assertEquals("the name is the connection's own", c.name.trim(), r.name)
    }

    @Test fun `the sample reads the strict refusal and a look alike is not a rejected model`() {
        fun outcome(status: Int, body: String, model: String = "whisper-large-v3") =
            OpenAiTranscriptionEngine.classify(status, okhttp3.Headers.headersOf(), body, model = model)
        // Refused: the model_not_found code, the param model, and a 404 that names the model the sample asked for.
        check(Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED, outcome(404, """{"error":{"code":"model_not_found"}}"""))
        check(Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED, outcome(400, """{"error":{"message":"Invalid model","param":"model"}}"""))
        check(Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED, outcome(404, """{"detail":"Model whisper-large-v3 not found"}"""))
        // Not refused: these said "model" and the loose rule called them a rejected model.
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(400, """{"error":{"message":"This model's maximum context length is 4097 tokens","code":"context_length_exceeded"}}"""))
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(400, """{"error":{"message":"Unsupported language xx for model whisper-large-v3","param":"language"}}"""))
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(422, """{"error":{"message":"Check the model, language and WAV format"}}"""))
        // A JSON 404 that is not a refusal proves the request reached the service's API: the general words, never the address words.
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(404, """{"error":{"message":"No endpoints found matching your data policy for this model"}}"""))
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(404, """{"detail":"Model whisper-large-v3-turbo not found"}"""))
        check(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, outcome(405, """{"error":{"message":"Method not allowed"}}"""))
        // A 404 that is HTML, plain text or empty is an address problem, also when it says "model" and the step's model id.
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(404, "<html>model whisper-large-v3</html>"))
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(404, ""))
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(404, "Not Found"))
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(405, "<html>Method Not Allowed</html>"))
        // A JSON that is not an error object (a list, a bare string, a page that happens to be JSON) is not an answer of the service's API.
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(404, "[]"))
        check(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, outcome(404, """{"status":"not found"}"""))
    }

    @Test fun `nothing from the body reaches the verdict, only whether it was a JSON error`() {
        fun outcome(status: Int, body: String) = OpenAiTranscriptionEngine.classify(status, okhttp3.Headers.headersOf(), body, model = "whisper-large-v3")
        val secret = "ZEBRAWORDS-in-the-body"
        for (body in listOf("""{"error":{"message":"$secret"}}""", """{"detail":"$secret"}""", "<html>$secret</html>", secret)) {
            val o = outcome(404, body)
            assertFalse(body, o.note.contains(secret))
            assertFalse(body, o.toString().contains(secret))
            val r = explain(o)
            assertFalse(body, r.toString().contains(secret))
            assertEquals(connection.name, r.name)
        }
        // The same status with a different body text gives the same answer whenever the shape is the same.
        assertEquals(explain(outcome(404, """{"error":{"message":"one"}}""")), explain(outcome(404, """{"error":{"message":"two two two"}}""")))
        assertEquals(explain(outcome(404, "one")), explain(outcome(404, "<b>two</b>")))
        // The flag is that yes or no, and only that.
        assertTrue(outcome(404, """{"error":{"message":"x"}}""").jsonAnswer)
        assertFalse(outcome(404, "<html>x</html>").jsonAnswer)
        assertFalse(outcome(404, "").jsonAnswer)
    }

    @Test fun `every verdict is reachable and each outcome picks its note`() {
        val seen = mutableSetOf<Verdict>()
        fun go(v: Verdict, n: ConnectionNote, o: SpeechOutcome, c: Connection = connection) { check(v, n, o, c); seen += v }
        go(Verdict.WORKS, ConnectionNote.WORKS, SpeechOutcome.Text("hi", null))
        go(Verdict.WORKS, ConnectionNote.WORKS_SILENT, failed(FailureKind.EMPTY))
        go(Verdict.BLOCKED, ConnectionNote.NOT_SENT_ADDRESS, failed(FailureKind.BAD_REQUEST, addressRefused = true))
        go(Verdict.BLOCKED, ConnectionNote.NOT_SENT_THIS_PHONE_ONLY, failed(FailureKind.OFFLINE, note = PhoneOnly.REFUSED, addressRefused = true))
        go(Verdict.KEY_REJECTED, ConnectionNote.KEY_NOT_ACCEPTED, failed(FailureKind.KEY_REJECTED, 401))
        go(Verdict.KEY_REJECTED, ConnectionNote.TOKEN_NOT_ACCEPTED, failed(FailureKind.KEY_REJECTED, 401), paired)
        go(Verdict.OUT_OF_CREDIT, ConnectionNote.OUT_OF_CREDIT, failed(FailureKind.QUOTA_EXHAUSTED, 402))
        go(Verdict.BUSY, ConnectionNote.BUSY, failed(FailureKind.RATE_LIMITED, 429))
        for (code in listOf(400, 404, 422)) go(Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED, failed(FailureKind.BAD_REQUEST, code, modelHint = true))
        for (code in listOf(404, 405)) go(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, failed(FailureKind.BAD_REQUEST, code))
        for (code in listOf(404, 405)) go(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, failed(FailureKind.BAD_REQUEST, code, jsonAnswer = true))
        for (code in listOf(400, 422)) go(Verdict.OTHER, ConnectionNote.NOT_ACCEPTED, failed(FailureKind.BAD_REQUEST, code))
        for (code in listOf(500, 502, 503)) go(Verdict.SERVICE_PROBLEM, ConnectionNote.SERVICE_PROBLEM, failed(FailureKind.SERVER_ERROR, code))
        go(Verdict.TIMEOUT, ConnectionNote.TOOK_TOO_LONG, failed(FailureKind.OFFLINE, note = "timeout"))
        go(Verdict.TIMEOUT, ConnectionNote.TOOK_TOO_LONG, failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, note = "Read timed out"))
        go(Verdict.OFFLINE, ConnectionNote.CANNOT_REACH, failed(FailureKind.OFFLINE))
        go(Verdict.OTHER, ConnectionNote.UNUSUAL_ANSWER, failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, 200))
        go(Verdict.OTHER, ConnectionNote.DID_NOT_GO_THROUGH, failed(FailureKind.TOO_LONG))
        assertEquals("a verdict nothing can produce is dead code", Verdict.entries.toSet(), seen)
    }

    @Test fun `ok is true only for a pass`() {
        assertTrue(explain(SpeechOutcome.Text("hi", null)).ok)
        assertTrue(explain(failed(FailureKind.EMPTY)).ok)
        assertFalse(explain(failed(FailureKind.KEY_REJECTED, 401)).ok)
        assertFalse(explain(failed(FailureKind.OFFLINE)).ok)
    }

    @Test fun `a name is trimmed and capped at 40 characters`() {
        assertEquals("x".repeat(40), explain(failed(FailureKind.KEY_REJECTED, 401), connection.copy(name = "  " + "x".repeat(60))).name)
    }

    @Test fun `the result holds no word of the engine's note and no HTTP code`() {
        val outcomes = listOf(
            failed(FailureKind.BAD_REQUEST, 400), failed(FailureKind.BAD_REQUEST, 404), failed(FailureKind.SERVER_ERROR, 503), failed(FailureKind.KEY_REJECTED, 401),
            failed(FailureKind.RATE_LIMITED, 429), failed(FailureKind.OFFLINE), failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, 200), failed(FailureKind.BAD_REQUEST, addressRefused = true),
        )
        for (o in outcomes) assertFalse(o.toString(), explain(o).toString().contains(marker))
    }

    @Test fun `a refusal by On this phone only is not blamed on the address`() {
        // The engine stamps the same flag for two causes. A server on the person's own network refused by the switch must not be told its address is wrong.
        val phoneOnly = failed(FailureKind.OFFLINE, note = PhoneOnly.REFUSED, addressRefused = true)
        assertEquals(ConnectionNote.NOT_SENT_THIS_PHONE_ONLY, explain(phoneOnly).note)
        assertNotEquals(ConnectionNote.NOT_SENT_ADDRESS, explain(phoneOnly).note)
        assertEquals(ConnectionNote.NOT_SENT_ADDRESS, explain(failed(FailureKind.BAD_REQUEST, addressRefused = true)).note)
    }

    @Test fun `the engine's own two refusals reach the matching note`() {
        // Tied to the producers, so a change to either refusal cannot silently fall into the other note.
        val bySwitch = OpenAiTranscriptionEngine.classifyFailure(PhoneOnlyRefused(), bodySent = false, cancelled = false)
        assertEquals(ConnectionNote.NOT_SENT_THIS_PHONE_ONLY, explain(bySwitch).note)
        val byAddress = OpenAiTranscriptionEngine.addressRefused("192.0.2.1")
        assertEquals(ConnectionNote.NOT_SENT_ADDRESS, explain(byAddress).note)
        assertEquals(ConnectionNote.NOT_SENT_ADDRESS, explain(OpenAiTranscriptionEngine.classifyFailure(PrivateAddressRefused("x"), bodySent = false, cancelled = false)).note)
    }

    @Test fun `a sample that never started says why by note`() {
        assertEquals(SpeechSampleResult(Verdict.OTHER, ConnectionNote.KEY_CHARACTERS, ""), SpeechSampleResult.refused(ConnectionProblem(ConnectionNote.KEY_CHARACTERS, marker)))
        assertEquals(SpeechSampleResult(Verdict.OTHER, ConnectionNote.KEY_NEEDED_FOR, "Eleven"), SpeechSampleResult.refused(ConnectionProblem(ConnectionNote.KEY_NEEDED_FOR, marker, "Eleven")))
        val other = SpeechSampleResult.refused(IllegalStateException(marker))
        assertEquals(ConnectionNote.CHECK_CONNECTION, other.note)
        assertFalse(other.toString().contains(marker))
    }
}
