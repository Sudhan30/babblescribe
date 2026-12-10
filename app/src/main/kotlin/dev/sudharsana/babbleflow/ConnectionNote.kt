package dev.sudharsana.babbleflow

/**
 * What happened when a connection was saved, tested or checked, as a value. Code decides WHICH note applies; one renderer in
 * `ProblemMessages.kt` ([connectionNote]) turns it into words in the phone's language (ADR 0018, rules 1 and 2). A note holds no
 * resource id and no text from a service: an HTTP code, a response body and an exception message never reach the screen.
 */
enum class ConnectionNote {
    // Saving and checking what the user typed.
    NAME_NEEDED, NAME_TAKEN, KEY_NEEDED, KEY_NEEDED_FOR, KEY_CHARACTERS, KEY_CLEARED,
    ADDRESS_INVALID, ADDRESS_EXTRAS, HTTPS_ONLY, HTTP_OFF, HTTP_NOT_PRIVATE,
    NOT_SAVED, GONE, MODEL_NEEDED, NO_SPEECH,

    // The key check.
    KEY_CHECK_INCONCLUSIVE, KEY_NOT_SENT_ADDRESS,

    // The connection test and the sample test.
    WORKS, WORKS_SILENT, KEY_NOT_ACCEPTED, TOKEN_NOT_ACCEPTED, OUT_OF_CREDIT, BUSY, WRONG_ADDRESS, MODEL_NOT_ACCEPTED,
    CANNOT_REACH, TOOK_TOO_LONG, SERVICE_PROBLEM, NOT_ACCEPTED, UNUSUAL_ANSWER, DID_NOT_GO_THROUGH,
    NOT_SENT_ADDRESS, NOT_SENT_PHONE_ONLY, NOT_SENT_THIS_PHONE_ONLY, NETWORK_DENIED, NO_MODEL_LIST, MODEL_LIST_UNUSUAL, MODEL_LIST_EMPTY,
    COULD_NOT_CONNECT, CHECK_CONNECTION,
}

/**
 * A connection that cannot be saved or used as typed. It is still an [IllegalArgumentException] so every older catch site keeps working. [message] is
 * English for tests and debugging only: a screen renders [note] (with [name], the connection's own name where one belongs in the sentence), never the message.
 */
class ConnectionProblem(val note: ConnectionNote, message: String, val name: String = "", cause: Throwable? = null) : IllegalArgumentException(message, cause)
