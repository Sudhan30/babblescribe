package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one rule the floating mic and the voice keyboard share before they start a take: [heldFor]. Each of the three blocking cases is pinned alone, so
 * dropping one fails exactly its own test, and the two cases that must not block are pinned beside them. The quick settings tile ([tileAction]) keeps in line:
 * whatever a surface refuses, the tile opens the app for.
 */
class TakeHoldTest {
    private val text = StudioText("Hello.", language = "en")
    /** A result in the Recorder's hands: saved, unedited, nothing waiting. */
    private val savedStudio = StudioState(phase = StudioPhase.READY, text = text, entryId = "n", source = "studio")
    private val surfaces = listOf(SURFACE_OVERLAY, SURFACE_KEYBOARD)

    private fun held(state: StudioState, asker: String, temporary: Boolean = false) = state.heldFor(asker, temporary)

    // The three blocking cases.

    @Test fun `an unsaved result of the Recorder blocks both surfaces`() {
        val unsaved = savedStudio.copy(entryId = null)
        for (asker in surfaces) assertEquals(asker, TakeHold.UNSAVED_TEXT, held(unsaved, asker))
    }

    @Test fun `a result still saving, waiting to be copied or waiting on Retry polishing blocks`() {
        for (asker in surfaces) {
            assertEquals(TakeHold.UNSAVED_TEXT, held(savedStudio.copy(saving = true), asker))
            assertEquals(TakeHold.UNSAVED_TEXT, held(savedStudio.copy(copyPending = true), asker))
            assertEquals(TakeHold.UNSAVED_TEXT, held(savedStudio.copy(entryId = null, cleanupRetry = true), asker))
            // A saved take keeps its words and audio in Notes, so a polishing Retry alone never blocks; saving or waiting to be copied still does.
            assertEquals(TakeHold.NONE, held(savedStudio.copy(cleanupRetry = true), asker))
            assertEquals(TakeHold.UNSAVED_TEXT, held(savedStudio.copy(cleanupRetry = true, saving = true), asker))
            assertEquals(TakeHold.DRAFT, held(savedStudio.copy(cleanupRetry = true, draftDirty = true), asker))
        }
    }

    @Test fun `an edited draft blocks, even on a saved result and even on the surface's own result`() {
        for (asker in surfaces) {
            assertEquals(asker, TakeHold.DRAFT, held(savedStudio.copy(draftDirty = true), asker))
            val own = savedStudio.copy(source = asker, quickCapture = true, copyPending = false, deliveredText = text.text, draftDirty = true)
            assertEquals("$asker own", TakeHold.DRAFT, held(own, asker))
        }
    }

    @Test fun `a failed take with a temporary recording and Retry blocks`() {
        val failed = StudioState(phase = StudioPhase.ERROR, retry = true, source = "studio", sessionId = "s")
        for (asker in surfaces) assertEquals(asker, TakeHold.TEMPORARY_AUDIO, held(failed, asker, temporary = true))
        // The take's own surface is not exempt: its recording is the only copy too.
        for (asker in surfaces) assertEquals("$asker own", TakeHold.TEMPORARY_AUDIO, held(failed.copy(source = asker), asker, temporary = true))
    }

    // The cases that must not block.

    @Test fun `a saved take whose audio stays in Notes does not block`() {
        for (asker in surfaces) {
            assertEquals(TakeHold.NONE, held(savedStudio, asker))
            // A failed take with Retry whose recording is kept in Notes is not lost by a new take either.
            assertEquals(TakeHold.NONE, held(StudioState(phase = StudioPhase.ERROR, retry = true, entryId = "n", source = "studio"), asker, temporary = false))
        }
    }

    @Test fun `a failed take with no Retry does not block`() {
        for (asker in surfaces) assertEquals(TakeHold.NONE, held(StudioState(phase = StudioPhase.ERROR, retry = false), asker, temporary = true))
    }

    @Test fun `the surface's own delivered result does not block, even unsaved or waiting on Retry polishing`() {
        for (asker in surfaces) {
            val ownDelivered = StudioState(phase = StudioPhase.READY, text = text, entryId = null, source = asker, quickCapture = true, copyPending = false, deliveredText = text.text)
            assertEquals(asker, TakeHold.NONE, held(ownDelivered, asker))
            assertEquals("$asker polishing retry", TakeHold.NONE, held(ownDelivered.copy(cleanupRetry = true), asker))
            assertEquals("$asker saving", TakeHold.NONE, held(ownDelivered.copy(saving = true), asker))
        }
    }

    @Test fun `a result that still waits to be delivered blocks even for its own surface`() {
        for (asker in surfaces) {
            val own = StudioState(phase = StudioPhase.READY, text = text, entryId = null, source = asker, quickCapture = true, copyPending = true)
            assertEquals(asker, TakeHold.UNSAVED_TEXT, held(own, asker))
        }
    }

    @Test fun `the result of the other surface is not the asker's own`() {
        // Cleanup retry on a delivered keyboard result is exempt only for the keyboard: the floating mic did not deliver it.
        val keyboardDelivered = StudioState(phase = StudioPhase.READY, text = text, entryId = null, source = "keyboard", quickCapture = true, deliveredText = text.text, cleanupRetry = true)
        assertEquals(TakeHold.NONE, held(keyboardDelivered, SURFACE_KEYBOARD))
        assertEquals(TakeHold.UNSAVED_TEXT, held(keyboardDelivered, SURFACE_OVERLAY))
        val overlayDelivered = keyboardDelivered.copy(source = "overlay")
        assertEquals(TakeHold.NONE, held(overlayDelivered, SURFACE_OVERLAY))
        assertEquals(TakeHold.UNSAVED_TEXT, held(overlayDelivered, SURFACE_KEYBOARD))
    }

    @Test fun `an idle recorder and a running take are not this rule's business`() {
        for (asker in surfaces) {
            assertEquals(TakeHold.NONE, held(StudioState(), asker))
            for (phase in listOf(StudioPhase.RECORDING, StudioPhase.PROCESSING)) {
                assertEquals("$phase", TakeHold.NONE, held(savedStudio.copy(phase = phase, entryId = null, draftDirty = true, retry = true), asker, temporary = true))
            }
        }
    }

    // The tile and the gate stay in line.

    @Test fun `whatever a surface refuses, the tile opens the app and the Recorder's gate asks`() {
        val bools = listOf(false, true)
        var refused = 0
        for (phase in listOf(StudioPhase.READY, StudioPhase.ERROR)) for (entry in listOf(null, "n")) for (source in listOf("studio", "keyboard", "overlay"))
            for (withText in bools) for (quick in bools) for (copy in bools) for (saving in bools) for (cleanup in bools) for (draft in bools) for (retry in bools)
                for (asker in surfaces) for (temporary in bools) {
                    val s = StudioState(phase = phase, text = if (withText) text else null, entryId = entry, source = source, quickCapture = quick,
                        copyPending = copy, saving = saving, cleanupRetry = cleanup, draftDirty = draft, retry = retry, deliveredText = if (quick && !copy && withText) text.text else null)
                    if (s.heldFor(asker, temporary) == TakeHold.NONE) continue
                    refused++
                    assertEquals("tile for $s", TileAction.OPEN, tileAction(s))
                    assertTrue("gate for $s", s.holdsUnsavedText)
                }
        assertTrue("the enumeration reaches refusing states", refused > 100)
    }

    @Test fun `the gate's answer is unchanged by splitting its text part`() {
        assertFalse(savedStudio.holdsUnsavedText)
        assertTrue(savedStudio.copy(draftDirty = true).holdsUnsavedText)
        assertTrue(savedStudio.copy(entryId = null).holdsUnsavedText)
        assertTrue(StudioState(phase = StudioPhase.ERROR, retry = true).holdsUnsavedText)
        assertFalse(savedStudio.copy(entryId = null, quickCapture = true, copyPending = false, deliveredText = text.text).holdsUnsavedText)
    }
}
