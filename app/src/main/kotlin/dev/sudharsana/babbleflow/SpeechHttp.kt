package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** The upload plumbing every remote speech engine shares: one client, the upload tracker, the response cap and cancellation. */
internal object SpeechHttp {
    private const val READ_TIMEOUT_MS = 180_000L
    const val RESPONSE_CAP = 2_000_000L
    private const val ERROR_SNIPPET_BYTES = 4096L
    private const val INTERRUPTED = "Connection interrupted. Retry transcription or record again."
    const val TOO_LARGE = "Transcription response is too large"

    /**
     * One client for every speech upload. A request whose body began to leave is never sent again: a second POST would bill the chunk twice.
     *
     * [OkHttpClient.Builder.retryOnConnectionFailure] stays on, because off also stops OkHttp from trying the other address of a name. After one
     * broken request it tries the other address first, so a name with one dead address stayed unreachable until the app restarted. The one shot
     * body is what stops a resend: OkHttp then only moves to another address or connection while nothing of the body has been written.
     */
    val SHARED_CLIENT: OkHttpClient = OkHttpClient.Builder().privateHttpOnly()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = request.body
            chain.proceed(if (body == null) request else request.newBuilder().method(request.method, OneShotBody(body)).build())
        })
        // OkHttp's follow-up logic resends a POST once after a 503 with Retry-After: 0, which would bill the chunk twice. Only 429 reads Retry-After.
        .addNetworkInterceptor(Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        })
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(190, TimeUnit.SECONDS).build()

    private class OneShotBody(private val body: RequestBody) : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
    }

    /** Marks the moment the whole request body left the phone. Failures after it may have been billed. */
    private class UploadTracker : EventListener() {
        @Volatile var bodySent = false
        override fun requestBodyEnd(call: Call, byteCount: Long) {
            bodySent = true
        }
    }

    /** Runs [http] under [deadline]; [read] sees each response, and a body that breaks mid read becomes a maybe processed failure. */
    suspend fun execute(
        client: OkHttpClient, http: Request, deadline: StepDeadline,
        tweak: OkHttpClient.Builder.() -> Unit = {}, readMs: Long = READ_TIMEOUT_MS, read: (Response) -> SpeechOutcome,
    ): SpeechOutcome = suspendCancellableCoroutine { continuation ->
        val tracker = UploadTracker()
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
                if (continuation.isActive) continuation.resume(OpenAiTranscriptionEngine.classifyFailure(e, tracker.bodySent, userCancelled.get(), phoneOnlyCancel = call.isCanceled()))
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = try {
                    response.use { read(it) }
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
