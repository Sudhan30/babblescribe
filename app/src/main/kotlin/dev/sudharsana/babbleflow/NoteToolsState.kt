package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** What a finished Create draft run holds until the user decides: the draft and everything Use draft needs from the moment the run started. */
internal class DraftPreview(val text: String, val format: DraftFormat, val input: String, val base: DraftBase?, val model: String)

/** The Keep my words and Rewrite review that follows a chip run. [tab] is which side the review shows. */
internal class TidyReview(val result: TidyResult, val base: DraftBase) {
    var tab by mutableStateOf("after")
}

/**
 * One tool's work: its [preview], [busy] flag, [message] and the running job. A lane runs one job at a time, and the claim is taken before anything
 * is launched, so a double tap, a recomposition or a second composable can never send a second paid request. The job lives in [scope], not in
 * the composable that started it, so the tools can leave composition (a sheet closing) while it runs.
 */
internal class ToolLane<P : Any>(private val scope: CoroutineScope) {
    var preview by mutableStateOf<P?>(null)
    var busy by mutableStateOf(false)
        private set
    /** True while any job holds the lane, including one that does not show [busy] (a Keep). The page counts it as work in progress. */
    var held by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
    private val gate = AtomicBoolean(false)
    private var job: Job? = null
    private var generation = 0

    /**
     * Runs [block] in the lane's scope unless a job already holds the lane (then nothing runs and this returns false). [showsBusy] false keeps [busy]
     * off for work that must not change what the screen shows (keeping a result), while the claim still blocks a second job.
     */
    fun launch(showsBusy: Boolean = true, block: suspend () -> Unit): Boolean {
        if (!gate.compareAndSet(false, true)) return false
        val mine = ++generation
        held = true
        if (showsBusy) busy = true
        job = scope.launch {
            try { block() } finally {
                // A cancelled job must not release a claim a newer job now holds.
                if (mine == generation) { busy = false; held = false; gate.set(false) }
            }
        }
        return true
    }

    /** Stops the running job and drops what it would have shown. Safe to call when nothing runs. */
    fun cancel() {
        generation++
        job?.cancel()
        job = null
        busy = false
        held = false
        gate.set(false)
        preview = null
    }
}

/**
 * The rewrite tools' state for ONE note. [noteId] is the key: a result is written only into the state of the note whose text started the run.
 * The two lanes are independent, as they were when each tool held its own local state. [editorText] mirrors the note's editor so a finished run
 * can tell whether the input changed meanwhile.
 */
internal class NoteToolsState(val noteId: String, scope: CoroutineScope) {
    val draft = ToolLane<DraftPreview>(scope)
    val tidy = ToolLane<TidyReview>(scope)
    /** The text a draft would be made from: the note page writes it, so an edit made while the tools are closed is seen by a running job. */
    var editorText by mutableStateOf("")
    /** The "Use original transcript" switch, kept here so closing the tools does not change what the next draft is made from. */
    var useOriginal by mutableStateOf(false)
    /** Text a finished Keep put into the note. The page applies it to its editor and clears it; no job calls into a composition. */
    var keptText by mutableStateOf<String?>(null)

    fun cancel() { draft.cancel(); tidy.cancel() }
}

/**
 * Scoped to the note page's back stack entry. It holds the state of ONE note, the one the page shows: asking for another note cancels and drops
 * every other state, so no job outlives its note. Leaving through a tab pops the page with its state saved, which keeps this holder, so
 * [rememberNoteToolsState] also cancels when the page leaves composition for good (not for a rotation). Clearing the holder cancels everything.
 * Nothing here is saved, so a recreated process starts with no job and sends nothing.
 */
internal class NoteToolsHolder : ViewModel() {
    private val states = HashMap<String, NoteToolsState>()

    fun stateFor(noteId: String): NoteToolsState {
        states.keys.filter { it != noteId }.forEach { states.remove(it)?.cancel() }
        return states.getOrPut(noteId) { NoteToolsState(noteId, viewModelScope) }
    }

    /** The state of [noteId] if it exists, without touching any other. For readers that must not move the holder to another note. */
    fun peek(noteId: String): NoteToolsState? = states[noteId]

    override fun onCleared() {
        states.values.forEach { it.cancel() }
        states.clear()
    }
}

/** The state for [noteId], kept while the note page stays on the back stack, whatever happens to the tools composable. */
@Composable internal fun rememberNoteToolsState(noteId: String): NoteToolsState {
    val holder: NoteToolsHolder = viewModel()
    val state = remember(holder, noteId) { holder.stateFor(noteId) }
    val context = LocalContext.current
    // A rotation destroys the composition but keeps the work; anything else (the page popped, a tab switch with saved state) ends it.
    DisposableEffect(state) {
        onDispose { if (!context.findActivity()?.isChangingConfigurations.let { it == true }) state.cancel() }
    }
    return state
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Applies what the tools' jobs produced to the note page: a kept text goes into the editor and a message into the page's message line. It runs in
 * the page, not in the tools, so it still works while the tools are closed and no job ever calls into a composition.
 */
@Composable internal fun ApplyToolResults(state: NoteToolsState, onKept: (String) -> Unit, onMessage: (String) -> Unit) {
    val kept = state.keptText
    LaunchedEffect(kept) { if (kept != null) { onKept(kept); state.keptText = null } }
    val note = state.tidy.message
    LaunchedEffect(note) { if (note.isNotBlank()) { onMessage(note); state.tidy.message = String() } }
}

/** A state that lives only as long as the calling composable, for tools used outside a note (the Studio screen). */
@Composable internal fun rememberLocalToolsState(): NoteToolsState {
    val scope = rememberCoroutineScope()
    return remember(scope) { NoteToolsState("", scope) }
}
