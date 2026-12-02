package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

/**
 * The overlay's running voice command. A cancelled job never runs its callback, so any cancel that nobody asked [release] for puts the
 * overlay back to idle through [reset]; otherwise it would keep ignoring taps. Normal completion resets through the callback itself.
 * Touch it from the main thread only; [post] must run its task there.
 */
internal class CommandRun(private val post: (Runnable) -> Unit, private val reset: () -> Unit) {
    private var job: Job? = null
    private var generation = 0L

    /** A response posted to the UI must still belong to this run when it is delivered. */
    fun begin(): Long { release(); return generation }
    fun accepts(ticket: Long): Boolean = generation == ticket
    val active get() = job?.isActive == true

    fun track(next: Job?) {
        job = next
        next?.invokeOnCompletion { cause ->
            if (cause is CancellationException) post(Runnable { if (job === next) { job = null; reset() } })
        }
    }

    /** The overlay is going idle or being torn down by its own code: cancel without asking for another reset. */
    fun release() {
        generation++
        val running = job
        job = null
        running?.cancel()
    }
}
