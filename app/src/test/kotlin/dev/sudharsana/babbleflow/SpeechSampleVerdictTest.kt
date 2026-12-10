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
    ) = SpeechOutcome.Failed(kind, Delivery.MAYBE_PROCESSED, status = status, note = note, modelHint = modelHint, addressRefused = addressRefused)

    private fun explain(o: SpeechOutcome, c: Connection = connection) = SpeechSample.explain(o, c)

    private fun check(expectedVerdict: Verdict, expectedNote: ConnectionNote, o: SpeechOutcome, c: Connection = connection) {
        val r = explain(o, c)
        assertEquals(o.toString(), expectedVerdict, r.verdict)
        assertEquals(o.toString(), expectedNote, r.note)
        assertEquals("the name is the connection's own", c.name.trim(), r.name)
    }

    @Test fun `every verdict is reachable and each outcome picks its note`() {
        val seen = mutableSetOf<Verdict>()
        fun go(v: Verdict, n: ConnectionNote, o: SpeechOutcome, c: Connection = connection) { check(v, n, o, c); seen += v }
        go(Verdict.WORKS, ConnectionNote.WORKS, SpeechOutcome.Text("hi", null))
        go(Verdict.WORKS, ConnectionNote.WORKS_SILENT, failed(FailureKind.EMPTY))
        go(Verdict.BLOCKED, ConnectionNote.NOT_SENT_ADDRESS, failed(FailureKind.BAD_REQUEST, addressRefused = true))
        go(Verdict.KEY_REJECTED, ConnectionNote.KEY_NOT_ACCEPTED, failed(FailureKind.KEY_REJECTED, 401))
        go(Verdict.KEY_REJECTED, ConnectionNote.TOKEN_NOT_ACCEPTED, failed(FailureKind.KEY_REJECTED, 401), paired)
        go(Verdict.OUT_OF_CREDIT, ConnectionNote.OUT_OF_CREDIT, failed(FailureKind.QUOTA_EXHAUSTED, 402))
        go(Verdict.BUSY, ConnectionNote.BUSY, failed(FailureKind.RATE_LIMITED, 429))
        for (code in listOf(400, 404, 422)) go(Verdict.MODEL_REJECTED, ConnectionNote.MODEL_NOT_ACCEPTED, failed(FailureKind.BAD_REQUEST, code, modelHint = true))
        for (code in listOf(404, 405)) go(Verdict.WRONG_ADDRESS, ConnectionNote.WRONG_ADDRESS, failed(FailureKind.BAD_REQUEST, code))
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

    @Test fun `a sample that never started says why by note`() {
        assertEquals(SpeechSampleResult(Verdict.OTHER, ConnectionNote.KEY_CHARACTERS, ""), SpeechSampleResult.refused(ConnectionProblem(ConnectionNote.KEY_CHARACTERS, marker)))
        assertEquals(SpeechSampleResult(Verdict.OTHER, ConnectionNote.KEY_NEEDED_FOR, "Eleven"), SpeechSampleResult.refused(ConnectionProblem(ConnectionNote.KEY_NEEDED_FOR, marker, "Eleven")))
        val other = SpeechSampleResult.refused(IllegalStateException(marker))
        assertEquals(ConnectionNote.CHECK_CONNECTION, other.note)
        assertFalse(other.toString().contains(marker))
    }
}
