package dev.sudharsana.babbleflow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What kind of job a live id belongs to. */
enum class LiveKind {
    TAKE,
    /** A take whose audio the microphone threads are still storing. It can outlast the controller's session ([TAKE]): Stop, then Cancel. */
    TAKE_WRITE,
    /** The take while it records or is transcribed. Narrower than [TAKE], which lasts while a result or an error is on screen. */
    TAKE_RUNNING,
    MEETING_PASS, LABEL_RUN, SHARE_IMPORT,
}

/** One live job: the id a screen or a delete rule compares against (a recording id, a note id or a run id) and its kind. */
data class LiveJob(val id: String, val kind: LiveKind)

/**
 * The one process wide record of live work: the dictation controller's take, a meeting pass, a label run and a share import.
 * Everything that asks "is this recording in use right now" reads it here, so a new kind of job needs no change in Library, delete or the busy states.
 *
 * Register with [run] where a job's lifetime is a block, so a throw cannot leave a stale id. A take lives in the controller's state flow, which
 * keeps the record in step with the session id (see `StudioController`).
 */
object LiveWork {
    private val mutable = MutableStateFlow<Set<LiveJob>>(emptySet())

    /** Every live job, for screens that redraw when it changes. */
    val jobs: StateFlow<Set<LiveJob>> get() = mutable

    /** Marks [id] live as [kind]. Registering the same pair twice is one entry. A blank id is ignored. */
    fun register(id: String, kind: LiveKind) {
        if (id.isBlank()) return
        val job = LiveJob(id, kind)
        while (true) { val now = mutable.value; if (mutable.compareAndSet(now, now + job)) return }
    }

    /** Ends [id]'s entry of [kind], or every entry of [id] when [kind] is null. Ending what is not live does nothing. */
    fun unregister(id: String, kind: LiveKind? = null) {
        while (true) {
            val now = mutable.value
            val next = now.filterTo(HashSet()) { !(it.id == id && (kind == null || it.kind == kind)) }
            if (next.size == now.size || mutable.compareAndSet(now, next)) return
        }
    }

    /** Runs [block] with [id] live, and ends it however [block] ends. */
    inline fun <T> run(id: String, kind: LiveKind, block: () -> T): T {
        register(id, kind)
        try { return block() } finally { unregister(id, kind) }
    }

    /** Whether any job of any kind has [id]. */
    fun isLive(id: String): Boolean = id.isNotBlank() && mutable.value.any { it.id == id }

    /** The ids of every live job, as one snapshot. */
    fun ids(): Set<String> = mutable.value.mapTo(HashSet()) { it.id }

    /**
     * The ids whose audio a job is working on now. A take the controller only holds (a failed take, a result on screen) is not one: its saved audio
     * is listed in Notes like any other.
     */
    fun busyIds(): Set<String> = busyIds(mutable.value)

    fun busyIds(jobs: Set<LiveJob>): Set<String> = jobs.filter { it.kind != LiveKind.TAKE }.mapTo(HashSet()) { it.id }

    /** Whether [id] is in [busyIds]. */
    fun isBusy(id: String): Boolean = mutable.value.any { it.id == id && it.kind != LiveKind.TAKE }

    /** Whether a job other than a take has [id]. A take keeps its own phase rules in [NoteDeletion]. */
    fun isLiveOutsideTake(id: String): Boolean = id.isNotBlank() && mutable.value.any { it.id == id && it.kind != LiveKind.TAKE && it.kind != LiveKind.TAKE_RUNNING }

    /** Whether a take with [id] is running: recording, being transcribed, or its audio still being stored. */
    fun isTakeRunning(id: String): Boolean = mutable.value.any { it.id == id && (it.kind == LiveKind.TAKE_RUNNING || it.kind == LiveKind.TAKE_WRITE) }

    /** Whether a take is live: a session the controller holds, from the moment recording starts until the session is cleared. */
    fun takeLive(): Boolean = mutable.value.any { it.kind == LiveKind.TAKE }

    /** Test only: forgets every job. */
    internal fun clearForTest() { mutable.value = emptySet() }
}
