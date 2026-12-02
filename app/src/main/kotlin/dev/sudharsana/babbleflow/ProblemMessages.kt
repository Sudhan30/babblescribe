package dev.sudharsana.babbleflow

import android.content.Context

/** Keep context-free parser errors readable in the selected app locale when surfaced in the UI. */
internal fun Context.localProblem(message: String): String = when (message) {
    "JSON is malformed or too deeply nested" -> getString(R.string.json_parse_invalid)
    "JSON is too deeply nested" -> getString(R.string.json_parse_depth)
    TextMeaning.MESSAGE -> getString(R.string.rewrite_negation_changed)
    else -> message
}

/**
 * The words a screen may show for a failure. Raw exception text can carry a path, an address or a server's own body, so only the app's own typed
 * errors ([VoiceServerError], [NotPairedException], [BackupFailure]) keep their message (cut to one short paragraph, localised where a fixed form
 * exists). A security failure says it could not unlock; a network failure ([java.net] and TLS errors) says the server could not be reached; every
 * other failure, a file problem included, gets the fixed sentence [fallback] names.
 */
internal fun Throwable.userProblem(c: Context, @androidx.annotation.StringRes fallback: Int = R.string.recordings_action_failed): String = when (this) {
    is VoiceServerError -> voiceErrorMessage(code, message)?.takeIf { it.isNotBlank() }?.take(MAX_PROBLEM_CHARS)?.let(c::localProblem) ?: c.getString(fallback)
    is NotPairedException, is BackupFailure -> message?.takeIf { it.isNotBlank() }?.take(MAX_PROBLEM_CHARS)?.let(c::localProblem) ?: c.getString(fallback)
    is RestoreIncompleteException -> c.resources.getQuantityString(R.plurals.restore_incomplete, failed, failed)
    is java.security.GeneralSecurityException -> c.getString(R.string.problem_unlock)
    is java.net.UnknownHostException, is java.net.SocketException, is java.net.SocketTimeoutException, is javax.net.ssl.SSLException -> c.getString(R.string.problem_network)
    else -> c.getString(fallback)
}
private const val MAX_PROBLEM_CHARS = 300
