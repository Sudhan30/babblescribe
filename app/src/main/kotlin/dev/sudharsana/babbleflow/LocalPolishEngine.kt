package dev.sudharsana.babbleflow

/** CPU and GPU are the only backends of the on phone polishing engine (design onphone-polishing section 5). */
enum class LocalPolishBackend { CPU, GPU }

/** One finished model call. [decodeTokens] and [tokensPerSecond] are null when the runtime reports no benchmark. */
data class LocalPolishReply(
    val text: String,
    val firstTokenMs: Long,
    val totalMs: Long,
    val decodeTokens: Int?,
    val tokensPerSecond: Double?,
    /** The request ran on a copy of the saved instructions (onphone-speed S3b), not on a conversation that read them itself. False when reuse is off, failed or is not offered. */
    val reused: Boolean = false,
    /** Time spent getting the conversation (a template build counts), apart from [firstTokenMs] and [totalMs] so those stay comparable with reuse off. */
    val prepareMs: Long = 0,
)

class LocalPolishTimeout(deadlineMs: Long) : IllegalStateException("The model did not answer within $deadlineMs ms")

/** A loaded on phone model. Blocking: call it from a worker thread. One request at a time. */
interface LocalPolishEngine : AutoCloseable {
    val backend: LocalPolishBackend
    /**
     * Runs one section. [maxOutputTokens] stops a runaway answer; [deadlineMs] bounds the whole call, because the runtime can hold a request
     * for ever (seen on a GPU backend whose OpenCL library is missing). Throws [LocalPolishTimeout] at the deadline, and any runtime failure as is.
     */
    fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply
    /** [polish] with [reuse] (the switch and the flag, decided by the app): start from saved instructions when the runtime can. An engine that cannot ignores it. */
    fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long, reuse: Boolean): LocalPolishReply = polish(system, user, maxOutputTokens, deadlineMs)
    /** Stops the request in flight, if any. Safe from any thread. */
    fun cancel()
}

/** Loads a model file into an engine. The one implementation that touches the runtime is [LiteRtLocalPolish]. */
fun interface LocalPolishLoader {
    /**
     * Blocking, can take seconds. Throws when the file cannot be loaded on [backend]. [thinkingOff] makes the engine send `enable_thinking = false`
     * with every message (LiteRT LM 0.19.1 `extraContext`, a template variable), for models that think by default.
     */
    fun load(modelPath: String, backend: LocalPolishBackend, cacheDir: String, thinkingOff: Boolean): LocalPolishEngine
}
