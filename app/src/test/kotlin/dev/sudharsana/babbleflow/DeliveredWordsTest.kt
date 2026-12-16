package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * When the floating mic and the voice keyboard may start a new take over a finished one. The rule keeps only what is lost: words that exist nowhere but the
 * screen (and the audio of a failed take that Retry still needs). It does not refuse when the note is saved, or when a surface confirmed it delivered the words.
 *
 * The table, for a result on the Recorder (asker = the surface that delivered it, "other" = the other surface):
 *
 *   history  private  delivery                        retry polishing   asker   other
 *   on       no       none                            no                NONE    NONE      saved in Notes
 *   on       no       none                            yes               NONE    NONE      saved in Notes
 *   on       no       still saving                    no                BLOCK   BLOCK     the save is not done
 *   off/any  yes/no   copy or insert confirmed        no                NONE    NONE      words are in a field or on the clipboard
 *   off/any  yes/no   copy or insert confirmed        yes               NONE    BLOCK     the delivered words are kept; the retry is the other's
 *   off/any  yes/no   copy failed                     no                BLOCK   BLOCK     words only on screen
 *   off/any  yes/no   field changed, nothing inserted no                BLOCK   BLOCK     words only on screen
 *   off/any  yes/no   copy not yet attempted          no                BLOCK   BLOCK     still waiting to be copied
 *   off/any  yes/no   confirmed, then text changed    yes (new words)   BLOCK   BLOCK     the new words were never delivered
 *   off/any  yes/no   confirmed, then edited          no                DRAFT   DRAFT     an edited draft always holds
 *   failed take with temporary audio, Retry on        TEMPORARY_AUDIO for both
 *   failed take with audio kept in Notes, Retry on    NONE
 *   failed take with no Retry                         NONE
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeliveredWordsTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get() = RuntimeEnvironment.getApplication()
    private lateinit var history: TranscriptRepository
    private val words = StudioText("Hello.", language = "en")
    private val other = mapOf(SURFACE_OVERLAY to SURFACE_KEYBOARD, SURFACE_KEYBOARD to SURFACE_OVERLAY)

    private fun held(s: StudioState, asker: String, temporary: Boolean = false) = s.heldFor(asker, temporary)
    private fun result(entryId: String? = null, delivered: Boolean = false, source: String, quick: Boolean = true, copyPending: Boolean = false) =
        StudioState(phase = StudioPhase.READY, text = words, entryId = entryId, source = source, quickCapture = quick, copyPending = copyPending, deliveredText = if (delivered) words.text else null)

    @Test fun `the table, row by row, on the state alone`() {
        for (asker in listOf(SURFACE_OVERLAY, SURFACE_KEYBOARD)) {
            val o = other.getValue(asker)
            // history on, note saved
            assertEquals(TakeHold.NONE, held(result("n", source = asker), asker))
            assertEquals(TakeHold.NONE, held(result("n", source = asker).copy(cleanupRetry = true), asker))
            assertEquals(TakeHold.NONE, held(result("n", source = o), asker))
            assertEquals("still saving", TakeHold.UNSAVED_TEXT, held(result("n", source = asker).copy(saving = true), asker))
            // copy or insert confirmed: the asker's own result is free, the other surface's is not
            assertEquals(TakeHold.NONE, held(result(delivered = true, source = asker), asker))
            assertEquals(TakeHold.NONE, held(result(delivered = true, source = asker).copy(cleanupRetry = true), asker))
            assertEquals("the other surface's delivered words are in a field or on the clipboard too", TakeHold.NONE, held(result(delivered = true, source = o), asker))
            assertEquals("a pending polishing Retry belongs to the surface that delivered it", TakeHold.UNSAVED_TEXT, held(result(delivered = true, source = o).copy(cleanupRetry = true), asker))
            // copy failed, field changed, copy not attempted
            assertEquals("copy failed or field changed", TakeHold.UNSAVED_TEXT, held(result(source = asker), asker))
            assertEquals("copy not yet attempted", TakeHold.UNSAVED_TEXT, held(result(source = asker, copyPending = true), asker))
            // Retry polishing changed the words after delivery
            val polished = result(delivered = true, source = asker).copy(text = words.copy(text = "Hello, there."), cleanupRetry = false)
            assertEquals("new words never delivered", TakeHold.UNSAVED_TEXT, held(polished, asker))
            // an edited draft always holds
            assertEquals(TakeHold.DRAFT, held(result(delivered = true, source = asker).copy(draftDirty = true), asker))
            assertEquals(TakeHold.DRAFT, held(result("n", source = asker).copy(draftDirty = true), asker))
            // failed takes
            val failed = StudioState(phase = StudioPhase.ERROR, retry = true, source = asker)
            assertEquals(TakeHold.TEMPORARY_AUDIO, held(failed, asker, temporary = true))
            assertEquals(TakeHold.NONE, held(failed, asker, temporary = false))
            assertEquals(TakeHold.NONE, held(failed.copy(retry = false), asker, temporary = true))
        }
    }

    // The same table, driven through the real delivery calls.

    private class Mic : StudioAudioSource {
        lateinit var done: (CapturedAudio) -> Unit
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { done = onComplete }
        override fun stop() {}; override fun cancel() {}
    }
    @Before fun setup() {
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        c.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "dw-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }
    private suspend fun TestScope.settle(controller: StudioController) {
        repeat(1000) { runCurrent(); if (controller.state.value.phase == StudioPhase.READY) return; Thread.sleep(10) }
        fail("never ready: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    private suspend fun TestScope.finished(source: String, private: Boolean, text: String = "part"): StudioController {
        val mic = Mic()
        val route = StudioRoute(false, "m", "First", steps = listOf(RouteStep(FlowStep("s0", addedAt = 1), "Step 0", "model-0", FakeEngine { SpeechOutcome.Text(text, null) })), run = FlowRun())
        val controller = main.own(StudioController(c, history, { mic }, RoutedSpeech(c), { route }, { true }))
        if (private) controller.privateSession(true)
        controller.start(copyOnReady = true, source = source)
        mic.done(CapturedAudio(TestPcm.speech1s())); runCurrent(); settle(controller)
        return controller
    }

    @Test fun `a confirmed copy frees the floating mic, a failed copy does not`() = runTest(dispatcher) {
        val ok = finished(SURFACE_OVERLAY, private = true)
        assertEquals("before the copy", TakeHold.UNSAVED_TEXT, ok.takeHeldFor(SURFACE_OVERLAY))
        ok.consumeClipboardText(); ok.clipboardFinished(true)
        assertEquals(TakeHold.NONE, ok.takeHeldFor(SURFACE_OVERLAY)); ok.close()
        val failed = finished(SURFACE_OVERLAY, private = true)
        failed.consumeClipboardText(); failed.clipboardFinished(false)
        assertEquals("copy failed: the words are on screen only", TakeHold.UNSAVED_TEXT, failed.takeHeldFor(SURFACE_OVERLAY)); failed.close()
    }
    @Test fun `an insert frees the keyboard, a changed field does not`() = runTest(dispatcher) {
        val inserted = finished(SURFACE_KEYBOARD, private = true)
        inserted.consumeClipboardText(); inserted.keyboardDelivered(true)
        assertEquals(TakeHold.NONE, inserted.takeHeldFor(SURFACE_KEYBOARD)); inserted.close()
        val changed = finished(SURFACE_KEYBOARD, private = true)
        changed.consumeClipboardText(); changed.keyboardDelivered(false)
        assertEquals("the field changed: nothing was inserted", TakeHold.UNSAVED_TEXT, changed.takeHeldFor(SURFACE_KEYBOARD)); changed.close()
    }
    @Test fun `a saved note never holds, delivered or not`() = runTest(dispatcher) {
        val saved = finished(SURFACE_OVERLAY, private = false)
        assertNotNull(saved.state.value.entryId)
        saved.consumeClipboardText(); saved.clipboardFinished(false)
        assertEquals(TakeHold.NONE, saved.takeHeldFor(SURFACE_OVERLAY)); saved.close()
    }
    @Test fun `words that change after delivery hold again`() = runTest(dispatcher) {
        val c1 = finished(SURFACE_OVERLAY, private = true)
        c1.consumeClipboardText(); c1.clipboardFinished(true)
        assertEquals(TakeHold.NONE, c1.takeHeldFor(SURFACE_OVERLAY))
        c1.acceptEdits("Hello, edited.")
        assertEquals("the edited words were never delivered", TakeHold.UNSAVED_TEXT, c1.takeHeldFor(SURFACE_OVERLAY)); c1.close()
    }
    @Test fun `a handled voice command frees the next take, and only the take it was run for`() = runTest(dispatcher) {
        val cmd = finished(SURFACE_OVERLAY, private = true)
        val take = cmd.state.value.sessionId
        cmd.consumeClipboardText()
        cmd.commandHandled("another-take")
        assertEquals("an answer for another take marks nothing", TakeHold.UNSAVED_TEXT, cmd.takeHeldFor(SURFACE_OVERLAY))
        cmd.commandHandled(take)
        assertEquals(TakeHold.NONE, cmd.takeHeldFor(SURFACE_OVERLAY)); cmd.close()
    }
    @Test fun `a trailing command with dictated words frees the next take only when its answer was placed`() = runTest(dispatcher) {
        // Placement is what injectText reported: nothing (service off or replaced), the clipboard only, or the field as well.
        val refused = finished(SURFACE_OVERLAY, private = true)
        refused.consumeClipboardText(); refused.commandPlaced(refused.state.value.sessionId, Placement.NONE)
        assertEquals("the command failed: the dictated words exist only on screen", TakeHold.UNSAVED_TEXT, refused.takeHeldFor(SURFACE_OVERLAY)); refused.close()
        for (placement in listOf(Placement.CLIPBOARD, Placement.INSERTED)) {
            val placed = finished(SURFACE_OVERLAY, private = true)
            placed.consumeClipboardText(); placed.commandPlaced(placed.state.value.sessionId, placement)
            assertEquals("$placement", TakeHold.NONE, placed.takeHeldFor(SURFACE_OVERLAY)); placed.close()
        }
        val late = finished(SURFACE_OVERLAY, private = true)
        late.consumeClipboardText(); late.commandPlaced("an older take", Placement.INSERTED)
        assertEquals("a late answer never marks a newer take", TakeHold.UNSAVED_TEXT, late.takeHeldFor(SURFACE_OVERLAY)); late.close()
    }
    @Test fun `only an insert or a copy counts as the words having reached somewhere`() {
        assertFalse(Placement.NONE.reached); assertTrue(Placement.CLIPBOARD.reached); assertTrue(Placement.INSERTED.reached)
    }
}
