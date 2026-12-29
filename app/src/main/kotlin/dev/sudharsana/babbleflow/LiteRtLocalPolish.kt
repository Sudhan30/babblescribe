package dev.sudharsana.babbleflow

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LogSeverity
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The only file that imports the LiteRT LM runtime (design onphone-polishing section 1: every call sits behind [LocalPolishEngine]).
 * Release builds never reference it yet, so R8 removes it there; PR 5 wires it to the polishing step.
 */
@OptIn(ExperimentalApi::class)
object LiteRtLocalPolish : LocalPolishLoader {
    /** The context window the engine starts with: the plan's, so the host's size check and the engine agree. */
    const val CONTEXT_TOKENS = LocalPolishPlan.CONTEXT_TOKENS

    override fun load(modelPath: String, backend: LocalPolishBackend, cacheDir: String, thinkingOff: Boolean): LocalPolishEngine {
        val native = when (backend) { LocalPolishBackend.CPU -> Backend.CPU(); LocalPolishBackend.GPU -> Backend.GPU() }
        // The runtime logs on its own: errors only, so what is being polished can not reach the system log.
        Engine.setNativeMinLogSeverity(LogSeverity.ERROR)
        val engine = Engine(EngineConfig(modelPath = modelPath, backend = native, maxNumTokens = CONTEXT_TOKENS, cacheDir = cacheDir))
        try {
            engine.initialize()
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        return Loaded(engine, backend, thinkingOff)
    }

    private class Loaded(private val engine: Engine, override val backend: LocalPolishBackend, private val thinkingOff: Boolean) : LocalPolishEngine {
        private val lifeLock = Any()
        private val live = AtomicReference<Conversation?>(null)

        /** One template per instruction text, made lazily (the first request, or the warm-up, pays one instruction read) and closed with the engine. */
        private val templates = PromptReuse<Conversation>(
            create = { system, prefill -> engine.createConversation(config(system, prefill)) },
            copy = { it.clone() },
        )

        // temperature 0 and top k 1: the app sends temperature 0 to every provider (design section 8). The template carries the same thinking switch as each message.
        private fun config(system: String, prefill: Boolean) = ConversationConfig(
            systemInstruction = Contents.of(system), samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0), prefillPrefaceOnInit = prefill,
            extraContext = extraContext,
        )

        /** The per message template variable is the route that works in 0.19.1: ThinkingConfig can be a silent no op (upstream issue 3415). An empty map changes nothing. */
        private val extraContext: Map<String, Any> = if (thinkingOff) mapOf("enable_thinking" to false) else emptyMap()

        /** Set by [cancel]; a cancel that lands while the conversation is still being made (nothing to cancel yet) is seen right after it. */
        @Volatile private var cancelRequested = false

        override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply = polish(system, user, maxOutputTokens, deadlineMs, false)

        override fun polish(system: String, user: String, maxOutputTokens: Int, deadlineMs: Long, reuse: Boolean): LocalPolishReply {
            cancelRequested = false
            val requestStart = System.nanoTime()
            return templates.run(system, reuse, { cancelRequested }) { lease ->
                if (cancelRequested) { runCatching { lease.conversation.close() }; throw java.util.concurrent.CancellationException("cancelled before the send") }
                // The deadline covers the template build too: only what is left of it is waited.
                val remainingMs = (deadlineMs - (System.nanoTime() - requestStart) / 1_000_000).coerceAtLeast(1)
                send(lease, user, maxOutputTokens, remainingMs)
            }
        }

        private fun send(lease: PromptReuse.Lease<Conversation>, user: String, maxOutputTokens: Int, deadlineMs: Long): LocalPolishReply {
            val conversation = lease.conversation
            // Set when the deadline fired: a native call may still be running, so the conversation is NOT closed (a use after free). The host ends
            // the whole process on LocalPolishTimeout instead.
            var abandoned = false
            live.set(conversation)
            try {
                // The clock starts here, as it always did: with reuse off the numbers are the ones before this change, and the template build is [LocalPolishReply.prepareMs].
                val started = System.nanoTime()
                var first = -1L
                var chunks = 0
                val text = StringBuilder()
                val failure = AtomicReference<Throwable?>(null)
                val done = CountDownLatch(1)
                try {
                    conversation.sendMessageAsync(user, object : MessageCallback {
                        override fun onMessage(message: Message) {
                            if (first < 0) first = (System.nanoTime() - started) / 1_000_000
                            text.append(message.toString())
                            // A chunk is about one token: past the budget, stop the runaway.
                            if (++chunks > maxOutputTokens) conversation.cancelProcess()
                        }
                        override fun onDone() { done.countDown() }
                        override fun onError(throwable: Throwable) { failure.set(throwable); done.countDown() }
                    }, extraContext)
                } catch (t: Throwable) { throw PromptReuse.BeforeFirstToken(t) }
                if (!done.await(deadlineMs, TimeUnit.MILLISECONDS)) {
                    abandoned = true
                    throw LocalPolishTimeout(deadlineMs)
                }
                failure.get()?.let { if (first < 0 && !cancelRequested) throw PromptReuse.BeforeFirstToken(it) else throw it }
                val total = (System.nanoTime() - started) / 1_000_000
                // The runtime's own benchmark object is not reachable from Kotlin in this version, so decode speed is counted from the
                // stream: each callback is one decode step, and the first one arrives after the prefill.
                val decodeMs = (total - first).coerceAtLeast(1)
                val rate = if (chunks > 1 && first >= 0) (chunks - 1) * 1000.0 / decodeMs else null
                return LocalPolishReply(text.toString(), first.coerceAtLeast(0), total, chunks.takeIf { it > 0 }, rate, lease.reused, lease.prepareMs)
            } finally {
                // A cancel and the close of the same conversation never overlap: both take this lock (it is never held across anything else).
                if (!abandoned) synchronized(lifeLock) { live.set(null); runCatching { conversation.close() } } else live.set(null)
            }
        }

        override fun cancel() { cancelRequested = true; synchronized(lifeLock) { runCatching { live.get()?.cancelProcess() } } }
        override fun close() { cancel(); runCatching { templates.close() }; runCatching { engine.close() } }
    }
}
