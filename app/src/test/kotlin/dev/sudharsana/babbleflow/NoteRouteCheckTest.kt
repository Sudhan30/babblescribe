package dev.sudharsana.babbleflow

import org.junit.Assert.*
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** The note route's missing check: a notice shows when the id names nothing Notes can open. */
class NoteRouteCheckTest {
    private fun note(id: String) = TranscriptEntry(id = id, createdAt = 1_000, text = "words of $id")
    private fun audioOnly(id: String) = NoteRow(NotesIndex.TAKE + id, null, VoiceRecording(id, 500, 16000, status = "saved"), null, RowState.NOT_TRANSCRIBED, 500, false)

    private fun missing(id: String, entries: List<TranscriptEntry>, rows: List<NoteRow>?, disk: Set<String>, refresh: suspend () -> List<NoteRow>?) =
        runBlocking { NoteRouteCheck.isMissing(id, entries, rows, { it in disk }, refresh) }

    @Test fun `a saved note is never missing and nothing is read or built`() {
        assertFalse(runBlocking { NoteRouteCheck.isMissing("n1", listOf(note("n1")), emptyList(), { fail("disk read"); false }, { fail("refresh"); null }) })
    }
    @Test fun `a recording that has an index row is not missing and nothing is rebuilt`() {
        assertFalse(missing("r1", emptyList(), listOf(audioOnly("r1")), setOf("r1")) { fail("refresh"); null })
    }
    @Test fun `stale rows and the recording on disk, a fresh build adds it, so it is not missing`() {
        assertFalse(missing("r2", emptyList(), listOf(audioOnly("r1")), setOf("r1", "r2")) { listOf(audioOnly("r1"), audioOnly("r2")) })
    }
    @Test fun `stale rows and the recording on disk while a take records, the refresh cannot run, so it is not missing`() {
        assertFalse(missing("r2", emptyList(), listOf(audioOnly("r1")), setOf("r2")) { null })
    }
    @Test fun `rows built, on disk, and still absent after a fresh build is missing`() {
        assertTrue(missing("r2", emptyList(), listOf(audioOnly("r1")), setOf("r2")) { listOf(audioOnly("r1")) })
    }
    @Test fun `before the first build a recording on disk is found by the forced build`() {
        assertFalse(missing("r1", emptyList(), null, setOf("r1")) { listOf(audioOnly("r1")) })
    }
    @Test fun `not on disk anywhere is missing without a rebuild`() {
        assertTrue(missing("gone", emptyList(), listOf(audioOnly("r1")), emptySet()) { fail("refresh"); null })
        assertTrue(missing("gone", emptyList(), null, emptySet()) { fail("refresh"); null })
    }
}
