package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class RecordingRowsTest {
    private fun rec(status: String) = VoiceRecording("r1", 500, 16000, status = status)

    @Test fun `a take cut short with no live job is marked interrupted`() {
        assertEquals("interrupted", staleReconciled(rec("recording")) { false }!!.status)
        assertEquals("interrupted", staleReconciled(rec("transcribing")) { false }!!.status)
    }

    @Test fun `a live job keeps its recording from being marked interrupted`() {
        // A running share import is live under its recording id, so Library leaves it alone.
        LiveWork.register("r1", LiveKind.SHARE_IMPORT)
        try {
            assertNull(staleReconciled(rec("transcribing"), LiveWork::isLive))
            assertNull(staleReconciled(rec("recording"), LiveWork::isLive))
        } finally { LiveWork.unregister("r1") }
        assertNotNull("a dead one is marked", staleReconciled(rec("transcribing"), LiveWork::isLive))
    }

    @Test fun `a live job for another recording changes nothing`() {
        assertEquals("interrupted", staleReconciled(rec("recording")) { it == "other" }!!.status)
    }

    @Test fun `finished statuses are never touched`() {
        for (s in listOf("saved", "complete", "interrupted", "synthetic")) assertNull(s, staleReconciled(rec(s)) { false })
    }
}
