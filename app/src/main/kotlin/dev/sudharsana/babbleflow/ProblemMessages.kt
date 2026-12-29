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
    is ConnectionProblem -> c.connectionNote(note, name)
    is VoiceServerError -> voiceErrorMessage(code, message)?.takeIf { it.isNotBlank() }?.take(MAX_PROBLEM_CHARS)?.let(c::localProblem) ?: c.getString(fallback)
    is NotPairedException, is BackupFailure -> message?.takeIf { it.isNotBlank() }?.take(MAX_PROBLEM_CHARS)?.let(c::localProblem) ?: c.getString(fallback)
    is RestoreIncompleteException -> c.resources.getQuantityString(R.plurals.restore_incomplete, failed, failed)
    is java.security.GeneralSecurityException -> c.getString(R.string.problem_unlock)
    is java.net.UnknownHostException, is java.net.SocketException, is java.net.SocketTimeoutException, is javax.net.ssl.SSLException -> c.getString(R.string.problem_network)
    else -> c.getString(fallback)
}
private const val MAX_PROBLEM_CHARS = 300

/** The message when the app itself wrote it for the reader ([UserFacing], a key [UserText] knows or a rewrite check), else null. */
internal fun Throwable.appSentence(): String? = message?.takeIf {
    this is UserFacing || it in UserText.known || it in TranscriptRewrite.SENTENCES || it in POLISHED_IN_SENTENCES
}

private val POLISHED_IN_SENTENCES = setOf(
    PolishedIn.NOT_IN_LANGUAGE, PolishedIn.CHANGED_NUMBER, PolishedIn.EMPTY_OR_LONG, PolishedIn.ECHOED,
    PolishedIn.DROPPED_NEGATION, PolishedIn.CHANGED_DAY, PolishedIn.LEFT_OUT,
)

/**
 * What a screen shows for any failure: the app's own sentence in the phone's language, else [userProblem]. Exception text from the network or a parser never
 * reaches the screen. The person's own paired server may add one short cleaned line, marked "Server says".
 */
internal fun Throwable.shownProblem(c: Context, @androidx.annotation.StringRes fallback: Int = R.string.recordings_action_failed): String =
    appSentence()?.let { userText(c, it) } ?: userProblem(c, fallback)

/**
 * The one renderer for [ConnectionNote]: the words the connection editor shows for a save, a key check, a connection test and a sample, in the phone's
 * language. [name] is the connection's own name, used only by the notes that name the service; blank says "this service". No `else`: a new note fails
 * to compile until it has words.
 */
internal fun Context.connectionNote(note: ConnectionNote, name: String = ""): String {
    val service = name.trim().take(40).ifBlank { getString(R.string.l10n_st_ss_this_service) }
    return when (note) {
        ConnectionNote.NAME_NEEDED -> getString(R.string.cm_name_needed)
        ConnectionNote.NAME_TAKEN -> getString(R.string.cm_name_taken, service)
        ConnectionNote.KEY_NEEDED -> getString(R.string.cm_key_needed)
        ConnectionNote.KEY_NEEDED_FOR -> getString(R.string.cm_key_needed_for, service)
        ConnectionNote.KEY_CHARACTERS -> getString(R.string.cm_key_characters)
        ConnectionNote.KEY_CLEARED -> getString(R.string.connection_key_cleared_note)
        ConnectionNote.ADDRESS_INVALID -> getString(R.string.cm_address_invalid)
        ConnectionNote.ADDRESS_EXTRAS -> getString(R.string.cm_address_extras)
        ConnectionNote.HTTPS_ONLY -> getString(R.string.cm_https_only)
        ConnectionNote.HTTP_OFF -> getString(R.string.cm_http_off)
        ConnectionNote.HTTP_NOT_PRIVATE -> getString(R.string.cm_http_not_private)
        ConnectionNote.NOT_SAVED -> getString(R.string.cm_not_saved)
        ConnectionNote.GONE -> getString(R.string.cm_gone)
        ConnectionNote.MODEL_NEEDED -> getString(R.string.cm_model_needed)
        ConnectionNote.NO_SPEECH -> getString(R.string.cm_no_speech)
        ConnectionNote.KEY_CHECK_INCONCLUSIVE -> getString(R.string.key_check_could_not)
        ConnectionNote.KEY_NOT_SENT_ADDRESS -> getString(R.string.cm_key_not_sent_address)
        ConnectionNote.WORKS -> getString(R.string.cm_works)
        ConnectionNote.WORKS_SILENT -> getString(R.string.cm_works_silent)
        ConnectionNote.KEY_NOT_ACCEPTED -> getString(R.string.cm_key_not_accepted, service)
        ConnectionNote.TOKEN_NOT_ACCEPTED -> getString(R.string.cm_token_not_accepted)
        ConnectionNote.OUT_OF_CREDIT -> getString(R.string.cm_out_of_credit, service)
        ConnectionNote.BUSY -> getString(R.string.cm_busy)
        ConnectionNote.WRONG_ADDRESS -> getString(R.string.cm_wrong_address)
        ConnectionNote.MODEL_NOT_ACCEPTED -> getString(R.string.cm_model_not_accepted)
        ConnectionNote.CANNOT_REACH -> getString(R.string.cm_cannot_reach)
        ConnectionNote.TOOK_TOO_LONG -> getString(R.string.cm_took_too_long)
        ConnectionNote.SERVICE_PROBLEM -> getString(R.string.cm_service_problem)
        ConnectionNote.NOT_ACCEPTED -> getString(R.string.cm_not_accepted)
        ConnectionNote.UNUSUAL_ANSWER -> getString(R.string.cm_unusual_answer)
        ConnectionNote.DID_NOT_GO_THROUGH -> getString(R.string.cm_did_not_go_through)
        ConnectionNote.NOT_SENT_ADDRESS -> getString(R.string.cm_not_sent_address)
        ConnectionNote.NOT_SENT_PHONE_ONLY -> getString(R.string.cm_not_sent_phone_only)
        ConnectionNote.NOT_SENT_THIS_PHONE_ONLY -> getString(R.string.cm_not_sent_this_phone_only)
        ConnectionNote.NETWORK_DENIED -> getString(R.string.l10n_fin_c_net_denied)
        ConnectionNote.NO_MODEL_LIST -> getString(R.string.step_no_model_list)
        ConnectionNote.MODEL_LIST_UNUSUAL -> getString(R.string.cm_model_list_unusual)
        ConnectionNote.MODEL_LIST_EMPTY -> getString(R.string.cm_model_list_empty)
        ConnectionNote.COULD_NOT_CONNECT -> getString(R.string.prv_could_not_connect)
        ConnectionNote.CHECK_CONNECTION -> getString(R.string.prv_check_connection)
    }
}

/**
 * What the connection editor says for a Test or Save that threw. Only the app's own typed problems and the three failure shapes of a model list
 * request have words; any other exception, whatever its message, gets [fallback]. A service's answer text, an HTTP code and an exception message never reach the screen.
 */
internal fun Throwable.connectionProblem(c: Context, name: String = "", @androidx.annotation.StringRes fallback: Int = R.string.prv_could_not_connect): String = when (this) {
    is ConnectionProblem -> c.connectionNote(note, this.name.ifBlank { name })
    is ModelListHttpException -> c.connectionNote(modelListNote(code), name)
    is java.io.IOException -> c.connectionNote(ConnectionNote.CANNOT_REACH, name)
    else -> c.getString(fallback)
}

/** The note for a model list request that got an HTTP answer that is not a success. Only the closed kind of the code decides it. */
internal fun modelListNote(code: Int): ConnectionNote = when {
    code in NO_LIST_CODES -> ConnectionNote.NO_MODEL_LIST
    else -> when (ProviderFailures.kindOf(code, false)) {
        FailureKind.KEY_REJECTED -> ConnectionNote.KEY_NOT_ACCEPTED
        FailureKind.QUOTA_EXHAUSTED -> ConnectionNote.OUT_OF_CREDIT
        FailureKind.RATE_LIMITED -> ConnectionNote.BUSY
        FailureKind.SERVER_ERROR -> ConnectionNote.SERVICE_PROBLEM
        else -> ConnectionNote.COULD_NOT_CONNECT
    }
}
