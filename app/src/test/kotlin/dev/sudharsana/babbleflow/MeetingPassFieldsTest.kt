package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The two optional fields M6 adds to the stored contract: `pending.maybe_billed` and a pass's `truncated` (ADR-011 section 3, D5). */
class MeetingPassFieldsTest {
    private fun record(pending: MeetingPending?) = MeetingRecord("n1", MeetingStatus.FINDING, 5, pending = pending)
    private fun passJson(extra: JSONObject.() -> Unit = {}): JSONObject = SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 1)),
        segments = listOf(SpeakerSegment("A", 0, 10, "Hi."))).json().apply(extra)

    @Test fun `maybe billed is written only when true, and reads back`() {
        assertFalse(record(MeetingPending("s", 1)).json().getJSONObject("pending").has("maybe_billed"))
        val json = record(MeetingPending("s", 1, "timeout", maybeBilled = true)).json()
        assertTrue(json.getJSONObject("pending").getBoolean("maybe_billed"))
        assertEquals(MeetingPending("s", 1, "timeout", true), MeetingValidator.record("n1", json)!!.pending)
    }

    @Test fun `an older record without the field reads as not billed`() {
        val json = record(MeetingPending("s", 1)).json()
        assertFalse(MeetingValidator.record("n1", json)!!.pending!!.maybeBilled)
    }

    @Test fun `maybe billed must be a real boolean`() {
        for (bad in listOf("true", 1, "yes")) {
            val json = record(MeetingPending("s")).json().apply { getJSONObject("pending").put("maybe_billed", bad) }
            assertNull("$bad", MeetingValidator.record("n1", json))
        }
    }

    @Test fun `truncated is written only when true, and reads back`() {
        assertFalse(passJson().has("truncated"))
        assertFalse(MeetingValidator.pass("n1", "p1", passJson())!!.truncated)
        val cut = MeetingValidator.pass("n1", "p1", passJson { put("truncated", true) })!!
        assertTrue(cut.truncated); assertTrue(cut.json().getBoolean("truncated"))
    }

    @Test fun `truncated must be a real boolean`() {
        for (bad in listOf("true", 1, "false")) assertNull("$bad", MeetingValidator.pass("n1", "p1", passJson { put("truncated", bad) }))
    }

    @Test fun `the earlier writer of kept parts round trips and is bounded`() {
        val json = record(MeetingPending("plain", otherWriter = "a/b@PRIVATE@h")).json()
        assertEquals("a/b@PRIVATE@h", MeetingValidator.record("n1", json)!!.pending!!.otherWriter)
        assertEquals("an unknown writer stays marked", "", MeetingValidator.record("n1", record(MeetingPending("plain", otherWriter = "")).json())!!.pending!!.otherWriter)
        assertNull(MeetingValidator.record("n1", record(MeetingPending("plain")).json())!!.pending!!.otherWriter)
        assertNull(MeetingValidator.record("n1", record(MeetingPending("plain", otherWriter = "x".repeat(1_001))).json()))
    }

    @Test fun `the flow of a pass round trips and is bounded`() {
        val json = record(MeetingPending("words", flow = "WORDS|s:phone|p:a/b")).json()
        assertEquals("WORDS|s:phone|p:a/b", MeetingValidator.record("n1", json)!!.pending!!.flow)
        assertNull(MeetingValidator.record("n1", record(MeetingPending("words")).json())!!.pending!!.flow)
        assertNull(MeetingValidator.record("n1", record(MeetingPending("words", flow = "x".repeat(1_001))).json()))
    }
}
