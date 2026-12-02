package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** ADR-011 section 3, "Meeting status": one test per row of the table and one per refused pair. */
class MeetingStatusTest {
    private val s = MeetingStatus
    private fun ok(from: String?, to: String) = assertTrue("$from -> $to", s.canMove(from, to))

    @Test fun `none to recording`() = ok(null, s.RECORDING)
    @Test fun `recording to recorded`() = ok(s.RECORDING, s.RECORDED)
    @Test fun `recording to interrupted`() = ok(s.RECORDING, s.INTERRUPTED)
    @Test fun `interrupted to recording`() = ok(s.INTERRUPTED, s.RECORDING)
    @Test fun `interrupted to recorded`() = ok(s.INTERRUPTED, s.RECORDED)
    @Test fun `recorded to finding`() = ok(s.RECORDED, s.FINDING)
    @Test fun `finding to ready when the pass or the plain transcript is saved, or an earlier pass stays`() = ok(s.FINDING, s.READY)
    @Test fun `finding to failed when no pass exists`() = ok(s.FINDING, s.FAILED)
    @Test fun `finding to finding for a killed pass`() = ok(s.FINDING, s.FINDING)
    @Test fun `ready to finding for find who spoke again`() = ok(s.READY, s.FINDING)
    @Test fun `failed to finding for retry`() = ok(s.FAILED, s.FINDING)

    @Test fun `every other pair is refused`() {
        val allowed = setOf(
            null to s.RECORDING, s.RECORDING to s.RECORDED, s.RECORDING to s.INTERRUPTED, s.INTERRUPTED to s.RECORDING, s.INTERRUPTED to s.RECORDED,
            s.RECORDED to s.FINDING, s.FINDING to s.READY, s.FINDING to s.FAILED, s.FINDING to s.FINDING, s.READY to s.FINDING, s.FAILED to s.FINDING,
        )
        val froms: List<String?> = listOf<String?>(null) + s.ALL
        var refused = 0
        for (from in froms) for (to in s.ALL) {
            if (from to to in allowed) continue
            assertFalse("$from -> $to must be refused", s.canMove(from, to)); refused++
        }
        assertEquals("7 states by 6 targets, minus the 11 allowed pairs", 7 * 6 - 11, refused)
    }

    @Test fun `a closed meeting never reopens and recorded never skips to ready`() {
        for (closed in listOf(s.FINDING, s.READY, s.FAILED)) { assertFalse(s.canMove(closed, s.RECORDING)); assertFalse(s.canMove(closed, s.INTERRUPTED)); assertFalse(s.canMove(closed, s.RECORDED)) }
        assertFalse(s.canMove(s.RECORDED, s.READY)); assertFalse(s.canMove(s.RECORDED, s.FAILED))
        assertFalse("an unknown status moves nowhere", s.canMove("bogus", s.FINDING))
        assertFalse(s.canMove(s.RECORDED, "bogus"))
    }
}
