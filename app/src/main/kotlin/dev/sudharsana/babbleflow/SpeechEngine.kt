package dev.sudharsana.babbleflow

enum class EngineNetwork { NONE, PRIVATE, CLOUD }

/** What an engine can take, so a caller can skip a step without a request. */
data class EngineCaps(
    val maxSeconds: Int?,
    val maxBytes: Long?,
    val vocabulary: Boolean,
    val forcedLanguage: Boolean,
    val languages: Set<String>?,
    val network: EngineNetwork,
    val minBilledSeconds: Int = 0,
    /** Whether a step can return word times when [SpeechRequest.wantTimes] is set (ADR-011 M3). Dictation never asks. */
    val wordTimes: Boolean = false,
)

/** One chunk of 16 kHz mono 16-bit little-endian PCM plus the hints the take captured. */
class SpeechRequest(
    val pcm: ByteArray, val languages: Set<String>, val vocabulary: List<String>,
    /** Set by the executor while "Phone and my server only" is on: a network step must prove its address is on the user's own network. */
    val privateOnly: Boolean = false,
    /**
     * Ask for word and segment times where the step can give them. Only a meeting's transcription pass sets it; every other request leaves it
     * false, and a false value changes nothing in what is sent.
     */
    val wantTimes: Boolean = false,
    /** The take's preloaded recognizer, for This phone only (onphone-speed S2a). Other engines never read it. The take, not the step, closes it. */
    val recognizer: TakeRecognizer? = null,
    /** The recording's language was flipped: a phone step on multilingual Whisper detects the language instead of forcing [languages]. Other engines never read it. */
    val flipped: Boolean = false,
) {
    fun privateOnly() = if (privateOnly) this else SpeechRequest(pcm, languages, vocabulary, privateOnly = true, wantTimes = wantTimes, recognizer = recognizer, flipped = flipped)
}

/** Time limits for one step. A single step flow keeps the limits the app has always used. */
data class StepDeadline(val connectMs: Long, val callMs: Long) {
    companion object {
        val SINGLE_STEP = StepDeadline(connectMs = 10_000, callMs = 190_000)
    }
}

/** What a provider said about one call. Every field is optional: a missing or odd `usage` object leaves them null and never fails the call. */
data class ReportedUsage(
    val audioMs: Long? = null, val costMicros: Long? = null, val credits: Long? = null,
    val inputTokens: Long? = null, val outputTokens: Long? = null,
)

data class QuotaSnapshot(val remaining: Double, val limit: Double?, val unit: String, val resetsAtMs: Long?)

enum class FailureKind {
    OFFLINE, KEY_REJECTED, QUOTA_EXHAUSTED, RATE_LIMITED, TOO_LONG, BAD_REQUEST,
    SERVER_ERROR, DEADLINE_OR_BAD_RESPONSE, EMPTY, CANCELLED,
    /** Text only: the guard refused the polished words. Speech never produces it. */
    REJECTED,
    /** No on-phone model that is installed lists the language of the recording (language toggle). Nothing was sent and no usage row is written. */
    NO_LANGUAGE_MODEL,
}

/** Whether the provider may have received the whole chunk, and so may have billed it. */
enum class Delivery { NOT_SENT, MAYBE_PROCESSED }

/** How the on phone recognizer started for one piece: facts about the engine, never words or audio. Held in the session only (onphone-speed S1a). */
data class EngineFacts(val loadMs: Long, val warm: Boolean, val threads: Int)

sealed interface SpeechOutcome {
    data class Text(
        val text: String, val language: String?, val reported: ReportedUsage? = null,
        /** Present only when times were asked for and the step gave them. Times are milliseconds from the start of the chunk. */
        val words: List<TimedWord>? = null, val segments: List<TimedSegment>? = null,
        /** Set only by This phone: how its recognizer started for this piece. Null from every other engine. */
        val engine: EngineFacts? = null,
    ) : SpeechOutcome
    data class Failed(
        val kind: FailureKind,
        val delivery: Delivery,
        val retryAfterMs: Long? = null,
        val status: Int? = null,
        /** Safe to show: never holds a key, URL query or raw provider body. */
        val note: String,
        /** Refused before any audio left because the address is not on the user's own network. */
        val addressRefused: Boolean = false,
        /** The server this step used was forgotten while the work went on: nothing more is sent, to it or to the step after it. */
        val serverForgotten: Boolean = false,
        /** The provider refused the word time fields (a 400 that names the format). Seen only inside an engine, which repeats the part once as plain JSON. */
        val formatRefused: Boolean = false,
        /** The service refused the model the step asked for, by the strict rule of [ModelRefusal]. A flag only: the body itself is never kept. */
        val modelHint: Boolean = false,
        /**
         * The failed answer was a JSON error from the service itself ([ModelRefusal.jsonError]): the request reached the service's API. A yes or no
         * about the shape of the answer, never a part of it. The sample test reads a 404 or 405 as a wrong address only when this is false.
         */
        val jsonAnswer: Boolean = false,
        /** The id of the step that failed ([FlowStep.id]). Set by the flow executor, for the surface that shows the failure. Held in memory only. */
        val stepId: String? = null,
        /** Set only by This phone, when its model did not load: why. A reason value, never words; the screen turns it into text. */
        val loadFailure: ModelLoadFailure? = null,
    ) : SpeechOutcome
}

interface SpeechEngine {
    val caps: EngineCaps
    suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome

    /** Provider reported allowance. Never called from the dictation path. */
    suspend fun quota(): QuotaSnapshot? = null
}

/**
 * The step a phone step becomes when it has no model of its own and no installed model lists the recording's language. It does nothing and
 * answers [FailureKind.NO_LANGUAGE_MODEL], so the take ends with a clear message and its audio is kept, never with a wrong model's text.
 */
class NoLanguageModelEngine : SpeechEngine {
    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = false, forcedLanguage = false,
        languages = null, network = EngineNetwork.NONE,
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome =
        SpeechOutcome.Failed(FailureKind.NO_LANGUAGE_MODEL, Delivery.NOT_SENT, note = "")
}
