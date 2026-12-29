package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okio.AsyncTimeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** The upload plumbing every remote speech engine shares: one client, the upload tracker, the response cap and cancellation. */
internal object SpeechHttp {
    private const val READ_TIMEOUT_MS = 180_000L
    const val RESPONSE_CAP = 2_000_000L
    private const val ERROR_SNIPPET_BYTES = 4096L
    /**
     * The most characters one answer may hold. One request carries at most about a minute of audio (30 seconds, up to one stored piece more, and a
     * second of overlap), and very fast speech is about 50 characters a second in any script, so a real answer stays far below this.
     */
    const val MAX_PART_CHARS = 20_000
    /** Word and segment times spell the same words again. Twice the text's bound, so a dense real answer keeps its times. */
    private const val MAX_TIMED_CHARS = 2 * MAX_PART_CHARS
    private const val INTERRUPTED = "Connection interrupted. Retry transcription or record again."
    const val TOO_LARGE = "Transcription response is too large"

    /**
     * One client for every speech upload. A request whose body began to leave is never sent again: a second POST would bill the chunk twice.
     *
     * [OkHttpClient.Builder.retryOnConnectionFailure] stays on, because off also stops OkHttp from trying the other address of a name. After one
     * broken request it tries the other address first, so a name with one dead address stayed unreachable until the app restarted. The one shot
     * body of [sendBodyOnce] is what stops a resend: OkHttp then only moves to another address or connection while nothing of the body has been written.
     */
    val SHARED_CLIENT: OkHttpClient = OkHttpClient.Builder().privateHttpOnly()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .sendBodyOnce()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(190, TimeUnit.SECONDS).build()

    /**
     * Follows one call. [bodySent] marks the moment the whole request body left the phone: failures after it may have been billed.
     *
     * It also bounds the time spent getting a connection. OkHttp's connect timeout counts per address, so a name with many addresses that never
     * answer would use up the whole step. From the first connect attempt (the name lookup is not counted) until an address answers, at most
     * [connectLimitMs] passes, then the call is cancelled and [gaveUp] is set. The limit ends when TLS starts, or without TLS when the connection
     * is ready, so it never cuts a slow handshake, an upload or a slow answer: the call deadline bounds those. If that handshake fails and OkHttp
     * tries another address, the limit starts afresh. A pooled connection never starts it. The timer is okio's, on the same thread as OkHttp's
     * call timeout.
     */
    private class UploadTracker(private val connectLimitMs: Long) : EventListener() {
        @Volatile var bodySent = false

        /** Set when the limit, and nobody else, cancelled the call. Nothing was sent then. */
        @Volatile var gaveUp = false
            private set

        /** What the first address that failed said, which is what OkHttp reports when every address fails. */
        @Volatile var connectFailure: String? = null
            private set

        private val lock = Any()
        private var connecting: AsyncTimeout? = null

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            bodySent = true
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = synchronized(lock) {
            if (connecting != null) return
            connecting = object : AsyncTimeout() {
                override fun timedOut() = synchronized(lock) {
                    // Not ours any more once the address has answered, even if the timer had already fired.
                    // A call someone else cancelled keeps their reason, such as Phone only.
                    if (connecting !== this || call.isCanceled()) return
                    gaveUp = true
                    call.cancel()
                }
            }.also { it.timeout(connectLimitMs, TimeUnit.MILLISECONDS); it.enter() }
        }

        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
            if (!gaveUp && connectFailure == null) connectFailure = ioe.message
        }

        override fun secureConnectStart(call: Call) = stopTimer()

        override fun connectionAcquired(call: Call, connection: Connection) = stopTimer()

        fun stopTimer() = synchronized(lock) {
            connecting?.exit()
            connecting = null
        }
    }

    /** Runs [http] under [deadline]; [read] sees each response, and a body that breaks mid read becomes a maybe processed failure. */
    suspend fun execute(
        client: OkHttpClient, http: Request, deadline: StepDeadline,
        tweak: OkHttpClient.Builder.() -> Unit = {}, readMs: Long = READ_TIMEOUT_MS, read: (Response) -> SpeechOutcome,
    ): SpeechOutcome = suspendCancellableCoroutine { continuation ->
        val tracker = UploadTracker(connectLimitMs = 2 * deadline.connectMs)
        // OkHttp's call timeout calls cancel() too, so Call.isCanceled() is true after a timeout. Only this flag says the caller gave up.
        val userCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val call = client.newBuilder()
            .apply(tweak)
            .eventListener(tracker)
            .connectTimeout(deadline.connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(minOf(deadline.callMs, readMs), TimeUnit.MILLISECONDS)
            .callTimeout(deadline.callMs, TimeUnit.MILLISECONDS)
            .build()
            .newCall(http)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                tracker.stopTimer()
                // Giving up on the connection cancels the call too. That is not the person's Cancel or a Phone only one: it is an unreachable server.
                val gaveUp = tracker.gaveUp
                val cause = if (gaveUp) IOException(tracker.connectFailure) else e
                if (continuation.isActive) continuation.resume(OpenAiTranscriptionEngine.classifyFailure(cause, tracker.bodySent, userCancelled.get(), phoneOnlyCancel = !gaveUp && call.isCanceled()))
            }

            override fun onResponse(call: Call, response: Response) {
                tracker.stopTimer()
                val outcome = try {
                    bounded(response.use { read(it) })
                } catch (_: IOException) {
                    Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = INTERRUPTED)
                } catch (_: RuntimeException) {
                    // An uncaught throw on OkHttp's thread would crash the app and lose the record that the meeting was sent.
                    Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = INTERRUPTED)
                } catch (_: OutOfMemoryError) {
                    Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = INTERRUPTED)
                }
                if (continuation.isActive) continuation.resume(outcome)
            }
        })
        continuation.invokeOnCancellation { userCancelled.set(true); call.cancel() }
    }

    /**
     * An answer with more words than [MAX_PART_CHARS] is refused whole, never cut: the audio stays for a retry. Word and segment times that carry more
     * than [MAX_TIMED_CHARS] are dropped and the text is kept.
     */
    private fun bounded(outcome: SpeechOutcome): SpeechOutcome {
        if (outcome !is SpeechOutcome.Text) return outcome
        if (outcome.text.length > MAX_PART_CHARS) return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = TOO_LARGE)
        return outcome.copy(
            words = outcome.words?.takeIf { list -> list.sumOf { it.text.length } <= MAX_TIMED_CHARS },
            segments = outcome.segments?.takeIf { list -> list.sumOf { it.text.length } <= MAX_TIMED_CHARS },
        )
    }

    /** The start of an error body, for classification only. */
    fun errorSnippet(response: Response): String = try {
        response.peekBody(ERROR_SNIPPET_BYTES).string()
    } catch (_: IOException) {
        ""
    }

    /** The success body, or null when it passes [RESPONSE_CAP]. */
    fun cappedBody(response: Response): String? {
        val source = response.body?.source() ?: throw IOException("Empty response")
        source.request(RESPONSE_CAP + 1)
        if (source.buffer.size > RESPONSE_CAP) return null
        return source.buffer.readUtf8()
    }
}
