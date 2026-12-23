package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The one rule the bar (and the tile) use to decide whether a new take would replace something the user can still use. */
class QuickTakeGateTest {
    private val text = StudioText("Hello.", language = "en")
    private val saved = StudioState(phase = StudioPhase.READY, text = text, entryId = "n")

    @Test fun `a saved unedited result is safe`() = assertFalse(saved.holdsUnsavedText)
    @Test fun `an idle recorder is safe`() = assertFalse(StudioState().holdsUnsavedText)
    @Test fun `a result with no saved note is unsaved`() = assertTrue(saved.copy(entryId = null).holdsUnsavedText)
    @Test fun `an unsaved result already copied by a quick take is safe`() = assertFalse(saved.copy(entryId = null, quickCapture = true, copyPending = false, deliveredText = text.text).holdsUnsavedText)
    @Test fun `a quick result whose copy failed is unsaved`() = assertTrue(saved.copy(entryId = null, quickCapture = true, copyPending = false).holdsUnsavedText)
    @Test fun `a quick take result still waiting to be copied is unsaved`() = assertTrue(saved.copy(entryId = null, quickCapture = true, copyPending = true).holdsUnsavedText)
    @Test fun `an unsaved Recorder result that was never delivered stays unsaved`() = assertTrue(saved.copy(entryId = null, quickCapture = false).holdsUnsavedText)
    @Test fun `an edited draft is unsaved`() = assertTrue(saved.copy(draftDirty = true).holdsUnsavedText)
    @Test fun `a save in flight is unsaved`() = assertTrue(saved.copy(saving = true).holdsUnsavedText)
    @Test fun `a copy still pending is unsaved`() = assertTrue(saved.copy(copyPending = true).holdsUnsavedText)
    @Test fun `a cleanup retry on a result that is not saved is unsaved`() = assertTrue(saved.copy(entryId = null, cleanupRetry = true, deliveredText = text.text).holdsUnsavedText)
    @Test fun `a cleanup retry on a saved take is safe`() = assertFalse(saved.copy(cleanupRetry = true).holdsUnsavedText)
    @Test fun `a cleanup retry on a saved take too long for the note's own polishing is unsaved`() =
        assertTrue(saved.copy(text = text.copy(text = "a".repeat(TidyRun.MAX_CHARS + 1)), cleanupRetry = true).holdsUnsavedText)
    @Test fun `a failed take that can be retried is unsaved`() = assertTrue(StudioState(phase = StudioPhase.ERROR, retry = true).holdsUnsavedText)
    @Test fun `a failed take with no retry is safe`() = assertFalse(StudioState(phase = StudioPhase.ERROR, retry = false).holdsUnsavedText)

    @Test fun `the gate asks and starts nothing for a retryable error`() {
        var started = 0
        val gate = QuickTakeGate()
        assertFalse(gate.guard(StudioState(phase = StudioPhase.ERROR, retry = true)) { started++; true })
        assertEquals(0, started); assertTrue(gate.asking)
    }

    @Test fun `the gate starts when nothing is unsaved`() {
        var started = 0
        val gate = QuickTakeGate()
        assertTrue(gate.guard(saved) { started++; true })
        assertEquals(1, started); assertFalse(gate.asking)
    }
}
