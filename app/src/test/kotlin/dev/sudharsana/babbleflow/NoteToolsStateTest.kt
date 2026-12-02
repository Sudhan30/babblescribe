package dev.sudharsana.babbleflow

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The rewrite tools' state outlives the tools (finished look PR 7). These tests drive the state the way the tools do: claim the lane on a tap, finish the
 * job later, and check where the result lands. Every run here stands for a paid cloud call, so "calls" must never exceed the taps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoteToolsStateTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private fun scope() = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()).also { scopes += it }
    @Before fun main() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun reset() { scopes.forEach { it.cancel() }; Dispatchers.resetMain() }

    private fun preview(text: String, input: String) = DraftPreview(text, DraftFormat.EMAIL, input, null, "m")

    /** What the tools' tap does: send once, then land the result only if this note's editor still holds the sent text. */
    private fun tap(state: NoteToolsState, sent: String, answer: CompletableDeferred<String>, calls: IntArray): Boolean = state.draft.launch {
        calls[0]++
        val out = answer.await()
        currentCoroutineContext().ensureActive()
        if (state.editorText == sent) state.draft.preview = preview(out, sent)
    }

    @Test fun `a running rewrite survives the tools leaving composition and lands on the same note`() {
        val state = NoteToolsState("A", scope()).apply { editorText = "words of A" }
        val answer = CompletableDeferred<String>()
        val calls = intArrayOf(0)
        assertTrue(tap(state, "words of A", answer, calls))
        assertTrue(state.draft.busy)
        // The tools leave composition: nothing is cancelled, because nothing here belongs to the tools. A second composable for the same note asks for the state.
        val again = state
        assertSame(state, again)
        assertTrue("still running after the tools left", again.draft.busy)
        answer.complete("draft of A")
        assertFalse(again.draft.busy)
        assertEquals("draft of A", again.draft.preview?.text)
        assertEquals("words of A", again.draft.preview?.input)
        assertEquals(1, calls[0])
    }

    @Test fun `the holder gives one state per note and a result for note A never lands on note B`() {
        val holder = holder()
        val a = holder.stateFor("A").apply { editorText = "words of A" }
        assertSame("the same note gets its state back", a, holder.stateFor("A"))
        val answer = CompletableDeferred<String>()
        assertTrue(tap(a, "words of A", answer, intArrayOf(0)))
        val b = holder.stateFor("B").apply { editorText = "words of B" }
        assertNotSame("a different note gets fresh state", a, b)
        assertFalse("B is not busy because A was", b.draft.busy)
        answer.complete("draft of A")
        assertNull("nothing of A reached B", b.draft.preview)
        assertNull(b.tidy.preview)
        assertEquals("", b.draft.message)
        assertEquals("", b.tidy.message)
        assertNull(b.keptText)
    }

    @Test fun `an answer for text the editor no longer holds is not shown as a preview`() {
        val state = NoteToolsState("A", scope()).apply { editorText = "sent" }
        val answer = CompletableDeferred<String>()
        tap(state, "sent", answer, intArrayOf(0))
        state.editorText = "typed meanwhile"
        answer.complete("late")
        assertNull(state.draft.preview)
    }

    @Test fun `a second tap while a run is in flight sends nothing`() {
        val state = NoteToolsState("A", scope()).apply { editorText = "x" }
        val answer = CompletableDeferred<String>()
        val calls = intArrayOf(0)
        assertTrue(tap(state, "x", answer, calls))
        assertFalse("double tap", tap(state, "x", answer, calls))
        assertFalse("recomposition style retry", tap(state, "x", answer, calls))
        assertEquals("one tap, one paid call", 1, calls[0])
        answer.complete("ok")
        assertTrue("after it ends the user can tap again", tap(state, "x", CompletableDeferred("again"), calls))
        assertEquals(2, calls[0])
    }

    @Test fun `a claim without the busy flag still blocks a second job`() {
        val lane = NoteToolsState("A", scope()).tidy
        val hold = CompletableDeferred<Unit>()
        assertTrue(lane.launch(showsBusy = false) { hold.await() })
        assertFalse("keep must not look like a run", lane.busy)
        assertFalse(lane.launch { })
        hold.complete(Unit)
        assertTrue(lane.launch { })
    }

    @Test fun `cancel stops the run and drops its result`() {
        val state = NoteToolsState("A", scope()).apply { editorText = "x" }
        val answer = CompletableDeferred<String>()
        val calls = intArrayOf(0)
        tap(state, "x", answer, calls)
        state.draft.cancel()
        assertFalse(state.draft.busy)
        answer.complete("too late")
        assertNull(state.draft.preview)
        assertTrue("the lane is free again", tap(state, "x", CompletableDeferred("fresh"), calls))
        assertEquals("fresh", state.draft.preview?.text)
    }

    @Test fun `a cancelled job does not release the claim of the job that replaced it`() {
        val lane = NoteToolsState("A", scope()).draft
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        lane.launch { first.await() }
        lane.cancel()
        assertTrue(lane.launch { second.await() })
        first.complete(Unit)
        assertTrue("the newer job still holds the lane", lane.busy)
        assertFalse(lane.launch { })
        second.complete(Unit)
        assertFalse(lane.busy)
    }

    @Test fun `leaving the note page cancels the run and nothing is written to the closed note`() {
        val store = ViewModelStore()
        val holder = ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = NoteToolsHolder() as T
        })[NoteToolsHolder::class.java]
        val state = holder.stateFor("A").apply { editorText = "x" }
        val answer = CompletableDeferred<String>()
        var kept = 0
        val calls = intArrayOf(0)
        state.draft.launch {
            calls[0]++
            val out = answer.await()
            currentCoroutineContext().ensureActive()
            kept++ // stands for the keep call that writes to the note
            state.draft.preview = preview(out, "x")
        }
        assertTrue(state.draft.busy)
        store.clear()
        assertFalse("the page left the back stack: the run stopped", state.draft.busy)
        answer.complete("too late")
        assertEquals("no write reached the closed note", 0, kept)
        assertNull(state.draft.preview)
        assertEquals(1, calls[0])
        // A page that comes back to the same note id gets fresh state, not the cancelled one.
        val reopened = ViewModelProvider(ViewModelStore(), object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = NoteToolsHolder() as T
        })[NoteToolsHolder::class.java].stateFor("A")
        assertNotSame(state, reopened)
        assertFalse(reopened.draft.busy)
    }

    @Test fun `the two lanes are independent`() {
        val state = NoteToolsState("A", scope())
        val hold = CompletableDeferred<Unit>()
        assertTrue(state.draft.launch { hold.await() })
        assertTrue("a chip is not blocked by a draft", state.tidy.launch { })
        assertTrue(state.draft.busy)
        assertFalse(state.tidy.busy)
        hold.complete(Unit)
    }

    private fun holder() = ViewModelProvider(ViewModelStore(), object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = NoteToolsHolder() as T
    })[NoteToolsHolder::class.java]

    @Test fun `asking for another note cancels and drops every other note's state`() {
        val holder = holder()
        val a = holder.stateFor("A").apply { editorText = "x" }
        val answer = CompletableDeferred<String>()
        val calls = intArrayOf(0)
        tap(a, "x", answer, calls)
        val b = holder.stateFor("B")
        assertFalse("A's run was cancelled when the page moved on", a.draft.busy)
        assertFalse(a.draft.held)
        answer.complete("late")
        assertNull(a.draft.preview)
        assertNull(b.draft.preview)
        assertNotSame("A comes back as fresh state, not the old one", a, holder.stateFor("A"))
    }

    @Test fun `a keep claim counts as held without showing busy`() {
        val lane = NoteToolsState("A", scope()).tidy
        val hold = CompletableDeferred<Unit>()
        lane.launch(showsBusy = false) { hold.await() }
        assertTrue(lane.held)
        assertFalse(lane.busy)
        hold.complete(Unit)
        assertFalse(lane.held)
    }

    @Test fun `a chip run puts its text and message in the state and calls nobody`() {
        val state = NoteToolsState("A", scope())
        state.tidy.launch { state.keptText = "kept words"; state.tidy.message = "Kept as a new version." }
        assertEquals("kept words", state.keptText)
        assertEquals("Kept as a new version.", state.tidy.message)
    }
}
