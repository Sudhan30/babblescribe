package dev.sudharsana.babbleflow

import kotlinx.coroutines.TimeoutCancellationException
import okhttp3.Headers
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException

/** What a failed text call looked like: the kind, how long the provider asked us to wait, the HTTP status and a short reason. */
data class TextFailure(val kind: FailureKind, val retryAfterMs: Long?, val status: Int?, val reason: String) {
    companion object {
        const val UNCONFIGURED = "unconfigured"

        /** Maps a failed text call to a [TextFailure]. Never reads a body: the exception already carries what was needed. */
        fun of(e: Throwable): TextFailure = when (e) {
            is CleanupHttpException -> when {
                e.code == 422 -> TextFailure(FailureKind.REJECTED, null, e.code, "rejected")
                e.code == 503 && e.outcome == UNCONFIGURED -> TextFailure(FailureKind.BAD_REQUEST, null, e.code, UNCONFIGURED)
                else -> TextFailure(
                    ProviderFailures.kindOf(e.code, e.quota), if (e.code == 429) e.retryAfterMs else null, e.code, e.reason.ifBlank { "HTTP ${e.code}" },
                )
            }
            is CleanupFailure -> when (e.kind) {
                UNCONFIGURED -> TextFailure(FailureKind.BAD_REQUEST, null, null, UNCONFIGURED)
                else -> TextFailure(FailureKind.DEADLINE_OR_BAD_RESPONSE, null, null, e.kind)
            }
            is IllegalArgumentException -> TextFailure(FailureKind.REJECTED, null, null, "rejected")
            is TimeoutCancellationException, is InterruptedIOException -> TextFailure(FailureKind.DEADLINE_OR_BAD_RESPONSE, null, null, "timeout")
            is IOException -> TextFailure(FailureKind.OFFLINE, null, null, "offline")
            else -> TextFailure(FailureKind.DEADLINE_OR_BAD_RESPONSE, null, null, "bad response")
        }
    }
}

/** The HTTP failure table speech and text share, so both read a status code the same way. */
internal object ProviderFailures {
    /** The kind and, for 429, the Retry-After wait. 413 is TOO_LONG, which text never produces. */
    fun kind(status: Int, headers: Headers, bodySnippet: String, nowMs: Long): Pair<FailureKind, Long?> =
        kindOf(status, hasQuotaCode(bodySnippet)) to if (status == 429) retryAfterMs(headers, nowMs) else null

    fun kindOf(status: Int, quota: Boolean): FailureKind = when {
        status == 402 -> FailureKind.QUOTA_EXHAUSTED
        (status == 401 || status == 429) && quota -> FailureKind.QUOTA_EXHAUSTED
        status == 401 || status == 403 -> FailureKind.KEY_REJECTED
        status == 429 -> FailureKind.RATE_LIMITED
        status == 413 -> FailureKind.TOO_LONG
        status == 400 || status == 422 -> FailureKind.BAD_REQUEST
        status == 408 || status in 500..599 -> FailureKind.SERVER_ERROR
        else -> FailureKind.BAD_REQUEST
    }

    fun hasQuotaCode(body: String): Boolean {
        val json = try {
            JsonGuard.objectValue(body)
        } catch (_: Exception) {
            return false
        }
        val codes = listOf(
            json.optJSONObject("error")?.opt("code"),
            json.optJSONObject("error")?.opt("type"),
            json.optJSONObject("detail")?.opt("status"),
        ).mapNotNull { it?.takeIf { value -> value != JSONObject.NULL }?.toString()?.lowercase() }
        return codes.any { code ->
            "rate_limit" !in code && listOf("quota", "insufficient", "credits", "limit_exceeded").any { it in code }
        }
    }

    /** Retry-After as delta seconds or an HTTP date, in milliseconds from [nowMs]. Null when absent or unreadable. */
    fun retryAfterMs(headers: Headers, nowMs: Long): Long? {
        val raw = headers["Retry-After"]?.trim() ?: return null
        raw.toDoubleOrNull()?.let { return if (it.isFinite()) (it * 1000).toLong().coerceAtLeast(0) else null }
        return headers.getDate("Retry-After")?.let { (it.time - nowMs).coerceAtLeast(0) }
    }
}
