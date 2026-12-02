package dev.sudharsana.babbleflow

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The logic of the `:polish` process (design onphone-polishing section 6), apart from Android so it can be tested with a fake engine, a fake clock
 * and a fake process exit. One request at a time. The engine is loaded on the first request and kept for [LocalPolishPlan.IDLE_MS].
 *
 * Two rules come from the security review of the spike. The deadline and the cancel never close a conversation while a native call runs (a use after
 * free risk): they end the process. And a model file is handed to the runtime only after [modelPath] has verified it (size, marker, or a re hash);
 * the file is untrusted input to a native parser, and this process boundary is what contains it.
 *
 * Nothing here logs or stores text. The request text lives in the call and nowhere else.
 */
internal class LocalPolishHost(
    private val loader: LocalPolishLoader,
    /** Verifies the installed file of a catalog model id and returns its path, or null (not installed, damaged, unknown id, in use). */
    private val modelPath: (String) -> String?,
    private val cacheDir: String,
    private val backends: BackendMemory,
    private val timers: Timers,
    private val worker: Executor,
    /** Ends the process. Everything native goes with it. */
    private val exit: () -> Unit,
    private val idleMs: Long = LocalPolishPlan.IDLE_MS,
    private val cancelGraceMs: Long = LocalPolishPlan.CANCEL_GRACE_MS,
    /** Runs the runtime's own cancel off the caller's thread: it is a native call, and the caller's thread must stay free for the grace timer. */
    private val canceller: Executor = Executor { Thread(it, "local-polish-cancel").start() },
    /** Closes the engine at idle or on memory pressure, off the main thread: a close can block, and the process must still exit. */
    private val closer: Executor = Executor { Thread(it, "local-polish-close").start() },
    private val closeGraceMs: Long = LocalPolishPlan.CLOSE_GRACE_MS,
    private val contextTokens: Int = LocalPolishPlan.CONTEXT_TOKENS,
    /** Monotonic nanoseconds, for the engine start time. Tests pass a fake. */
    private val nanoTime: () -> Long = System::nanoTime,
    /** The catalog entry of a model id, for its runtime options. An id that is not in it gets the plain defaults (GPU first, no thinking switch, engine kept). */
    private val catalog: (String) -> LocalPolishModel? = LocalPolishModels::find,
) {
    interface Cancelable { fun cancel() }
    fun interface Timers { fun after(delayMs: Long, task: Runnable): Cancelable }
    /** Which backend worked last on this build and driver, so a bad GPU driver is not tried again on every take. */
    interface BackendMemory {
        fun preferred(): LocalPolishBackend?
        /**
         * Remembers the backend and starts the GPU timeout count again, so a GPU success (the first of each process remembers it) resets the count; the
         * choice and the count live together and go together on an app update.
         */
        fun remember(backend: LocalPolishBackend)
        /** First requests on a GPU engine that timed out, over process restarts, since the last GPU success. */
        fun gpuFirstTimeouts(): Int
        /** Counts one more and returns the new count. Durable before it returns: the process ends right after. */
        fun addGpuFirstTimeout(): Int
    }

    data class Request(val id: Int, val modelId: String, val system: String, val user: String, val maxTokens: Int, val deadlineMs: Long, val reuse: Boolean = false) {
        override fun toString() = "Request(id=$id, model=$modelId)" // never the text
    }
    /**
     * [PROCESS_DIED] is set by the client when the `:polish` process ended under a request (the deadline, a native crash or the system).
     * [REFUSED] is a request outside the bounds; [TOO_LARGE] is a section that could pass the context window. Both answer at once, with no engine work.
     */
    enum class Kind {
        OK, NOT_INSTALLED, ENGINE_FAILED, TIMEOUT, CANCELLED, BUSY, PROCESS_DIED, REFUSED, TOO_LARGE,
        /** The process is on its way out (idle exit or memory trim) and cannot take a request. The client waits for it to be gone and asks a fresh one. */
        SHUTTING_DOWN,
    }
    /**
     * [engineStartMs] is the time this request spent starting the engine (0 when it was already running); [warm] is true when the engine was running
     * when the request arrived. Both are set on an answered request and carry no text.
     */
    data class Result(val id: Int, val kind: Kind, val reply: LocalPolishReply? = null, val backend: LocalPolishBackend? = null, val engineStartMs: Long = 0, val warm: Boolean = false) {
        override fun toString() = "Result(id=$id, kind=$kind, backend=$backend, engineStartMs=$engineStartMs, warm=$warm)"
    }

    private fun fresh(modelId: String) = catalog(modelId)?.freshEnginePerTake == true
    private fun preferredBackend(modelId: String) = catalog(modelId)?.preferredBackend ?: LocalPolishBackend.GPU

    private val lock = Any()
    private var engine: LocalPolishEngine? = null
    private var engineModel: String? = null
    /** Requests this engine has answered (or failed): a GPU engine that fails its very first one is the "starts but never works" case. */
    private var engineServed = 0
    /** A close is running outside the lock. A cancel that finds it set ends the process instead of touching the engine. */
    private var closing = false
    /** Runtime cancels in flight on other threads. A close never starts while one runs: the process ends instead. */
    private var nativeCancels = 0
    private var running: Running? = null
    private var idle: Cancelable? = null
    /** Set once the process is on its way out (idle exit or memory trim): a request that arrives now is told BUSY, not killed mid answer. */
    private var shuttingDown = false
    /** The backend last written to [backends] by this process, so it is written when it changes and not on every request. */
    private var rememberedBackend: LocalPolishBackend? = null

    private class Running(val request: Request, val reply: (Result) -> Unit) {
        var sent = false
        var cancelled = false
        /** The request is the first one a GPU engine gets after it starts (or the one that starts it): a timeout of it counts toward the CPU rule. */
        var gpuFirst = false
        var watchdog: Cancelable? = null
        var grace: Cancelable? = null
    }

    fun submit(request: Request, reply: (Result) -> Unit) {
        // Out of bounds, or too big for the context window: an answer at once, never silence and never engine work.
        if (request.deadlineMs !in LocalPolishPlan.MIN_DEADLINE_MS..LocalPolishPlan.MAX_DEADLINE_MS || request.maxTokens !in 1..LocalPolishPlan.MAX_OUTPUT_TOKENS) {
            reply(Result(request.id, Kind.REFUSED)); return
        }
        if (LocalPolishPlan.estimateTokens(request.system) + LocalPolishPlan.estimateTokens(request.user) + request.maxTokens > contextTokens) {
            reply(Result(request.id, Kind.TOO_LARGE)); return
        }
        val run: Running
        var warm = false
        synchronized(lock) {
            if (running != null) { reply(Result(request.id, Kind.BUSY)); return }
            // Not busy: another run holds the engine for a moment, which is a wait. A process that is leaving is a different answer, so the client does
            // not treat it as a wait or as a failure of the step.
            if (shuttingDown) { reply(Result(request.id, Kind.SHUTTING_DOWN)); return }
            idle?.cancel(); idle = null
            warm = engine != null && engineModel == request.modelId && !fresh(request.modelId)
            run = Running(request, reply).also { running = it }
            // The whole request, engine start included, has this long. At the end the process dies: no close in the middle of a native call.
            run.watchdog = timers.after(request.deadlineMs) { countGpuFirstTimeout(run); finish(run, Result(request.id, Kind.TIMEOUT), exitProcess = true) }
        }
        // The engine's own timeout is clearly shorter than the watchdog, so a slow section ends as a plain failure and the process survives.
        val engineDeadline = request.deadlineMs - minOf(5_000L, request.deadlineMs / 5)
        worker.execute {
            var startMs = 0L
            val result = try {
                // A load that starts on the GPU is part of a GPU first request: a hang in it is the watchdog's to count.
                // A request the watchdog already ended (the process is on its way out) does not start and cannot count a second time.
                val live = synchronized(lock) {
                    if (!run.sent) run.gpuFirst = backends.preferred() != LocalPolishBackend.CPU && preferredBackend(request.modelId) == LocalPolishBackend.GPU && !fresh(request.modelId) && (engine == null || (engine?.backend == LocalPolishBackend.GPU && engineServed == 0))
                    !run.sent
                }
                if (!live) return@execute
                val startedAt = nanoTime()
                var e = ensureEngine(request.modelId) ?: return@execute finish(run, Result(request.id, Kind.NOT_INSTALLED))
                if (!warm) startMs = ((nanoTime() - startedAt) / 1_000_000).coerceAtLeast(0)
                val first = synchronized(lock) { engineServed == 0 }
                synchronized(lock) { if (!run.sent) run.gpuFirst = e.backend == LocalPolishBackend.GPU && first && preferredBackend(request.modelId) == LocalPolishBackend.GPU && !fresh(request.modelId) }
                val answer = try {
                    e.polish(request.system, request.user, request.maxTokens, engineDeadline, request.reuse)
                } catch (t: Throwable) {
                    // A GPU engine can start and fail every request (seen with a missing OpenCL library). Only the very first request of an engine
                    // says so: a per request failure (a native error, a slow section) must never change the backend. A timeout never does.
                    if (e.backend != LocalPolishBackend.GPU || !first || run.cancelled || t is LocalPolishTimeout) throw t
                    synchronized(lock) { run.gpuFirst = false } // the retry is on CPU: its timeout says nothing about the GPU
                    if (!dropEngine()) throw t
                    val retryAt = nanoTime()
                    e = ensureEngine(request.modelId, cpuOnly = true) ?: throw t
                    startMs += ((nanoTime() - retryAt) / 1_000_000).coerceAtLeast(0)
                    e.polish(request.system, request.user, request.maxTokens, engineDeadline, request.reuse)
                } finally { synchronized(lock) { engineServed++ } }
                // The backend is remembered only once it has actually answered: a CPU retry that fails too must not pin this build to CPU.
                // A model measured on CPU never writes the shared memory: it would pin the Gemma models to CPU too.
                if (preferredBackend(request.modelId) == LocalPolishBackend.GPU && rememberedBackend != e.backend) { backends.remember(e.backend); rememberedBackend = e.backend }
                // Reasoning text never reaches the guards or the user; an empty result is the caller's cue to keep the original words.
                Result(request.id, Kind.OK, answer.copy(text = ThinkingText.strip(answer.text)), e.backend, startMs, warm)
            } catch (t: Throwable) {
                // The engine's own deadline fired: a native call may still be running, so no cancel and no close. The process ends (and answers
                // TIMEOUT), the next request starts clean, and the backend is left alone.
                if (t is LocalPolishTimeout) { countGpuFirstTimeout(run); return@execute finish(run, Result(request.id, Kind.TIMEOUT), exitProcess = true) }
                // Never include the message: a runtime error may quote the input.
                Result(request.id, if (run.cancelled) Kind.CANCELLED else Kind.ENGINE_FAILED)
            }
            finish(run, result)
        }
    }

    /** Stops the running request: first the runtime's own cancel, and if the call has not ended after the grace time (or a close is running), the process. */
    fun cancel(id: Int) {
        val run: Running
        val toCancel: LocalPolishEngine?
        var kill = false
        synchronized(lock) {
            run = running?.takeIf { it.request.id == id && !it.sent } ?: return
            run.cancelled = true
            if (closing) kill = true // a native close is in flight: a cancel on that engine would be a use after free
            run.grace = timers.after(cancelGraceMs) { finish(run, Result(id, Kind.CANCELLED), exitProcess = true) }
            toCancel = if (kill) null else engine?.also { nativeCancels++ }
        }
        if (kill) { finish(run, Result(id, Kind.CANCELLED), exitProcess = true); return }
        if (toCancel != null) canceller.execute { try { runCatching { toCancel.cancel() } } finally { synchronized(lock) { nativeCancels-- } } }
    }

    /** The system wants memory back: with nothing running, drop the engine and the process now. A running call is left to its deadline. */
    fun trim() = shutDown()

    /**
     * The one exception to "a timeout never pins a backend": the first request after a GPU engine starts. A GPU that hangs instead of failing would
     * otherwise time out every section for ever, because the backend is remembered only after a request answers. Two such timeouts in a row, across
     * process restarts and with no GPU success between, remember CPU. A timeout of any later request never counts. At most once per request.
     */
    private fun countGpuFirstTimeout(run: Running) {
        val counts = synchronized(lock) { run.gpuFirst.also { run.gpuFirst = false } }
        if (!counts) return
        if (backends.addGpuFirstTimeout() >= GPU_FIRST_TIMEOUT_LIMIT) backends.remember(LocalPolishBackend.CPU)
    }

    private fun finish(run: Running, result: Result, exitProcess: Boolean = false) {
        synchronized(lock) {
            if (run.sent) return
            run.sent = true
            run.watchdog?.cancel(); run.grace?.cancel()
            if (running === run) running = null
            if (!exitProcess) idle = timers.after(idleMs) { shutDown() }
        }
        runCatching { run.reply(result) }
        if (exitProcess) exit()
    }

    /**
     * Idle exit and memory trim. The engine is closed on its own thread and the process exits when the close ends or after [closeGraceMs], whichever
     * comes first: a close that blocks must never keep the native memory (and an unresponsive process) alive.
     */
    private fun shutDown() {
        val old: LocalPolishEngine?
        synchronized(lock) {
            if (running != null) return
            idle?.cancel(); idle = null
            shuttingDown = true
            if (nativeCancels > 0 || closing) { old = null } else { old = detach() }
        }
        val done = AtomicBoolean(false)
        fun leave() { if (done.compareAndSet(false, true)) exit() }
        timers.after(closeGraceMs) { leave() }
        if (old == null) { leave(); return }
        closer.execute { try { runCatching { old.close() } } finally { synchronized(lock) { closing = false }; leave() } }
    }

    /** Forgets the engine and marks the close as running. Call under the lock. */
    private fun detach(): LocalPolishEngine? {
        val e = engine; engine = null; engineModel = null; engineServed = 0
        if (e != null) closing = true
        return e
    }

    /**
     * Forgets the engine under the lock and closes it outside it. A close can block inside the runtime (seen on a GPU backend after errors), and the
     * deadline timer needs the lock to answer and end the process: no native call may ever run while the lock is held. Returns false (and ends the
     * process) when a runtime cancel is in flight: closing under it would be a use after free.
     */
    private fun dropEngine(): Boolean {
        var kill = false
        val old = synchronized(lock) { if (nativeCancels > 0) { kill = true; null } else detach() }
        if (kill) { exit(); return false }
        try { runCatching { old?.close() } } finally { synchronized(lock) { closing = false } }
        return true
    }

    /** Verifies and loads the model, GPU first unless the last start on this build fell back to CPU. Null when the model is not installed. */
    private fun ensureEngine(modelId: String, cpuOnly: Boolean = false): LocalPolishEngine? {
        // A model that carries state between conversations never reuses its engine: it is closed here and loaded again, between requests only
        // (the request that runs holds `running`, so no native call is in flight, and dropEngine ends the process if a cancel still is).
        synchronized(lock) { if (engine != null && engineModel == modelId && !fresh(modelId)) return engine }
        val path = modelPath(modelId) ?: return null
        if (!dropEngine()) return null
        val first = preferredBackend(modelId)
        val other = if (first == LocalPolishBackend.GPU) LocalPolishBackend.CPU else LocalPolishBackend.GPU
        val order = if (cpuOnly || backends.preferred() == LocalPolishBackend.CPU) listOf(LocalPolishBackend.CPU) else listOf(first, other)
        var failure: Throwable? = null
        for (backend in order) {
            try {
                val loaded = loader.load(path, backend, cacheDir, catalog(modelId)?.thinkingOff == true)
                synchronized(lock) { engine = loaded; engineModel = modelId; engineServed = 0 }
                return loaded
            } catch (t: Throwable) { failure = t }
        }
        throw failure ?: IllegalStateException("No backend")
    }

    companion object {
        /** First GPU requests in a row that must time out before CPU is remembered. */
        const val GPU_FIRST_TIMEOUT_LIMIT = 2
    }
}
