package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/**
 * The OpenAI style multipart transcription protocol with Bearer auth: the paired GPU server,
 * Groq, OpenRouter and OpenAI. Request building stays in [TranscriberClient].
 */
class OpenAiTranscriptionEngine(
    private val server: ServerConfig?,
    private val apiKey: String,
    private val client: OkHttpClient = SpeechHttp.SHARED_CLIENT,
    network: EngineNetwork = EngineNetwork.CLOUD,
    /** True for a step classed private by its name alone (not the paired server): its address is verified when [SpeechRequest.privateOnly]. */
    internal val verifyPrivate: Boolean = false,
    private val dns: Dns = Dns.SYSTEM,
    /** The provider bills at least this much audio per request (Groq: 10 s). */
    minBilledSeconds: Int = 0,
    /** What a 401 or 403 says. Only the paired server speaks of a pairing token; every other connection names itself. */
    private val keyRejectedNote: String = PAIRED_REJECTED,
) : SpeechEngine {
    private val model = server?.model ?: TranscriberClient.TRANSCRIPTION_MODEL
    private val learned = WordTimeFlags()

    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = true, forcedLanguage = true,
        languages = null, network = network, minBilledSeconds = minBilledSeconds, wordTimes = WordTimeAllowlist.allows(model),
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome {
        val times = req.wantTimes && caps.wordTimes && !learned.isOff(model)
        val first = send(req, deadline, times)
        // A 400 that names the format: remember it for this model in this pass and repeat the part once as plain JSON. The refused call sent
        // nothing to be billed, and it is one call to the flow (one usage row for this step and chunk).
        if (times && first is Failed && first.formatRefused) {
            learned.turnOff(model)
            return send(req, deadline, false)
        }
        return first
    }

    private suspend fun send(req: SpeechRequest, deadline: StepDeadline, times: Boolean): SpeechOutcome {
        val http = TranscriberClient.transcriptionRequest(WavWriter.encode(req.pcm), apiKey, req.vocabulary, req.languages, server, wantTimes = times)
        val strict = verifyPrivate && req.privateOnly
        val literal = if (strict) PrivateNetwork.literalAddress(http.url.host) else null
        // Anything that looks like an IP never reaches Dns, so it must parse as a private literal or be refused.
        val numeric = strict && PrivateNetwork.looksNumeric(http.url.host)
        // A trailing dot on a numeric host is refused outright, so this never leans on isPrivateHost alone.
        if (numeric && (http.url.host.endsWith(".") || literal == null || !PrivateNetwork.isOwnNetworkAddress(literal, http.url.host))) {
            return addressRefused(http.url.host)
        }
        return SpeechHttp.execute(client, http, deadline, tweak = { if (strict) { proxy(java.net.Proxy.NO_PROXY); dns(PrivateOnlyDns(dns)) } }, read = { read(it, times, req.pcm.size / 32L) })
    }

    private fun read(response: Response, times: Boolean = false, chunkMs: Long = 0): SpeechOutcome {
        if (!response.isSuccessful) {
            val snippet = SpeechHttp.errorSnippet(response)
            val failed = classify(response.code, response.headers, snippet, keyRejectedNote = keyRejectedNote)
            return if (times && response.code == 400 && namesFormat(snippet)) failed.copy(formatRefused = true) else failed
        }
        val body = SpeechHttp.cappedBody(response)
            ?: return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = SpeechHttp.TOO_LARGE)
        if (times) return readTimed(body, response.code, chunkMs)
        val result = TranscriberClient.parseResponse(body)
        return when {
            result.error != null -> Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = result.error)
            result.text.orEmpty().isBlank() -> Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = response.code, note = "")
            else -> SpeechOutcome.Text(result.text.orEmpty(), result.language, result.usage)
        }
    }

    /** The answer to a request that asked for times. Failures read as they do without times; only success carries words and segments. */
    private fun readTimed(body: String, status: Int, chunkMs: Long): SpeechOutcome {
        val parsed = TimedSpeechParser.parse(body, chunkMs)
        return when {
            parsed.invalid -> Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = status, note = "Unknown response")
            parsed.error != null -> Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = status, note = parsed.error)
            parsed.text == null -> Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = status, note = "Unknown response")
            parsed.text.isBlank() -> Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = status, note = "")
            else -> SpeechOutcome.Text(parsed.text, parsed.language, parsed.usage, parsed.words, parsed.segments)
        }
    }

    companion object {
        private val FORMAT_WORDS = listOf("response_format", "timestamp_granularities", "verbose_json", "timestamp_granularity")
        /** Whether the start of a 400 body names one of the fields word times need, which is what turns word times off for the model. */
        internal fun namesFormat(bodySnippet: String): Boolean = FORMAT_WORDS.any { bodySnippet.contains(it, ignoreCase = true) }

        /**
         * Maps an HTTP error to a failure. The notes keep the wording users already see.
         *
         * A body counts as a quota code when JSON `error.code`, `error.type` or `detail.status`
         * contains (case-insensitive) `quota`, `insufficient`, `credits` or `limit_exceeded`.
         * Codes containing `rate_limit` never count, since `rate_limit_exceeded` is a plain
         * rate limit that ends in seconds. 401 and 429 need that code to become
         * QUOTA_EXHAUSTED; 402 is always QUOTA_EXHAUSTED.
         */
        const val PAIRED_REJECTED = "Server rejected the pairing token"

        /** The 401 and 403 wording for a connection that is not the paired server. */
        fun keyRejectedBy(name: String) = "Key rejected by ${name.trim().take(40)}"

        /** True when a JSON error body talks about the model. Plain text and HTML never count, so a 404 page is a wrong address. */
        internal fun mentionsModel(body: String): Boolean {
            val json = try { JsonGuard.objectValue(body) } catch (_: Exception) { return false }
            val error = json.optJSONObject("error")
            val texts = listOf(error?.opt("message"), error?.opt("code"), error?.opt("param"), json.opt("detail"), json.opt("message"))
            return texts.any { it != null && it != org.json.JSONObject.NULL && it.toString().contains("model", ignoreCase = true) }
        }

        fun classify(
            status: Int, headers: Headers, bodySnippet: String, nowMs: Long = System.currentTimeMillis(), keyRejectedNote: String = PAIRED_REJECTED,
        ): SpeechOutcome.Failed {
            val (kind, retryAfter) = ProviderFailures.kind(status, headers, bodySnippet, nowMs)
            val note = when (status) {
                401, 403 -> keyRejectedNote
                429 -> "GPU busy. Try again in a moment"
                413 -> "Recording is too long"
                422 -> "Check the selected model, language and WAV format"
                else -> "Transcription server returned HTTP $status"
            }
            val delivery = if (kind == FailureKind.SERVER_ERROR) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT
            val hint = status in setOf(400, 404, 422) && mentionsModel(bodySnippet)
            return Failed(kind, delivery, retryAfter, status, note, modelHint = hint)
        }

        /** Nothing was sent: the address is not on the user's own network, which is a setup problem, not an outage. */
        internal fun addressRefused(host: String?) = SpeechOutcome.Failed(
            FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = "${host ?: "This connection"} is not on your own network, and Phone and my server only is on. Nothing was sent.",
            addressRefused = true,
        )

        /** Before the whole body left the phone nothing can have been billed; after it, the chunk may have been. */
        /**
         * [cancelled] is true only when the caller gave up. [phoneOnlyCancel] is "the call was cancelled by anyone", which includes OkHttp's own
         * timeout, and only the On this phone only switch (which cancels every call) may read it.
         */
        internal fun classifyFailure(e: IOException, bodySent: Boolean, cancelled: Boolean, phoneOnlyCancel: Boolean = cancelled): SpeechOutcome.Failed {
            val note = e.message ?: "Connection failed"
            if (e.isPhoneOnlyRefusal() || (phoneOnlyCancel && PhoneOnly.isOn())) return SpeechOutcome.Failed(FailureKind.OFFLINE, Delivery.NOT_SENT, note = PhoneOnly.REFUSED, addressRefused = true)
            if (generateSequence<Throwable>(e) { it.cause }.any { it is PrivateAddressRefused }) return addressRefused(null)
            return when {
                cancelled -> SpeechOutcome.Failed(FailureKind.CANCELLED, if (bodySent) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT, note = note)
                bodySent -> SpeechOutcome.Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = note)
                else -> SpeechOutcome.Failed(FailureKind.OFFLINE, Delivery.NOT_SENT, note = note)
            }
        }
    }
}
