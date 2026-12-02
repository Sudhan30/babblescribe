package dev.sudharsana.babbleflow

/**
 * Instruction reuse for the on phone engine (onphone-speed, PR S3b), kept free of the runtime so the rules are unit tested: [LiteRtLocalPolish]
 * supplies the two runtime calls, [create] and [copy].
 *
 * One template per instruction text, made the first time that text is asked for and kept until [close] (the engine closing). A template is created
 * with the instructions already read (`prefillPrefaceOnInit`) and is never handed out, so its saved state holds the instructions and no user text, by
 * construction. Each request gets a copy of it; the copy is the only thing a request sends to, cancels or closes. If any runtime call here throws,
 * reuse is off for the rest of this engine's life and the request runs on a plain conversation, so a runtime that cannot copy costs nothing but the
 * attempt. The next engine load starts with a new, empty set.
 */
internal class PromptReuse<C : AutoCloseable>(
    /** Makes a conversation for [system]. [prefill] is true for a template: read the instructions now. */
    private val create: (system: String, prefill: Boolean) -> C,
    /** Copies a template (`Conversation.clone()`). */
    private val copy: (C) -> C,
    private val maxTemplates: Int = MAX_TEMPLATES,
) : AutoCloseable {
    /** The conversation a request uses, whether it is a copy of a template ([reused]) and how long getting it took ([prepareMs]: a template build counts, kept apart from the request's own times). */
    class Lease<C>(val conversation: C, val reused: Boolean, val prepareMs: Long = 0)

    /** Thrown by the request body when it failed before the model produced its first token: the one failure a plain conversation may still answer. Unwrapped by [run]. */
    class BeforeFirstToken(cause: Throwable) : RuntimeException(cause)

    private val lock = Any()
    private val templates = LinkedHashMap<String, C>()
    private var broken = false
    private var closed = false

    /** A conversation for one request. Never throws for a runtime failure of reuse itself; a failure of the plain path propagates as it always did. */
    fun acquire(system: String, reuse: Boolean, clock: () -> Long = System::nanoTime): Lease<C> {
        val t0 = clock()
        if (reuse) copyOf(system)?.let { return Lease(it, true, (clock() - t0) / 1_000_000) }
        return Lease(create(system, false), false, (clock() - t0) / 1_000_000)
    }

    /**
     * Runs [block] on a conversation for [system]. A copy that fails before its first token (a runtime that copies fine but cannot run the copy, seen as a
     * fault only clones hit) turns reuse off for this engine and the request is tried once more on a plain conversation, so the host never reads the failure as
     * a broken processor. Not retried when [cancelled] is true. [block] throws [BeforeFirstToken] for that failure and closes its own conversation.
     */
    fun <R> run(system: String, reuse: Boolean, cancelled: () -> Boolean = { false }, block: (Lease<C>) -> R): R {
        val lease = acquire(system, reuse)
        val first = runCatching { block(lease) }
        val error = first.exceptionOrNull() ?: return first.getOrThrow()
        if (error !is BeforeFirstToken) throw error
        if (!lease.reused || cancelled()) throw error.cause ?: error
        markBroken()
        try { return block(acquire(system, false)) } catch (e: BeforeFirstToken) { throw e.cause ?: e }
    }

    private fun markBroken() = synchronized(lock) {
        broken = true
        templates.values.forEach { runCatching { it.close() } }; templates.clear()
    }

    private fun copyOf(system: String): C? = synchronized(lock) {
        if (broken || closed) return null
        try {
            val template = templates.remove(system) ?: create(system, true)
            templates[system] = template // most recent last
            while (templates.size > maxTemplates) templates.keys.first().let { oldest -> templates.remove(oldest)?.let { runCatching { it.close() } } }
            copy(template)
        } catch (t: Throwable) {
            broken = true
            templates.values.forEach { runCatching { it.close() } }; templates.clear()
            null
        }
    }

    /** Templates held now (for tests). */
    val size: Int get() = synchronized(lock) { templates.size }
    /** True once reuse failed on this engine and is off until the next load. */
    val isBroken: Boolean get() = synchronized(lock) { broken }

    override fun close() = synchronized(lock) {
        closed = true
        templates.values.forEach { runCatching { it.close() } }; templates.clear()
    }

    companion object { const val MAX_TEMPLATES = 4 }
}
