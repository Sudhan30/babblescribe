package dev.sudharsana.babbleflow

/**
 * The stored keys of the notices a failed or skipped polishing run leaves in `cleanupWarning` (ADR 0018, rule 5).
 *
 * The English text of each constant is frozen: old rows, user exports and older app versions hold it, and code compares it. Change the words a
 * person reads only in the resource that [UserText] maps the key to. Never delete or reword a constant, and add a new one to [UserText] in the
 * same change. The resource text is plainer than the key and says the same thing for several keys.
 */
internal object PolishNotices {
    /** Every key ends the same way, so the suffix is one constant. [LocalPolishPlan.Skip] notes take it too. */
    const val KEPT = " · original words kept"

    const val SETUP_NEEDED = "Polishing setup needed$KEPT"
    const val SETTINGS_CHANGED = "Polishing settings changed or unavailable$KEPT"
    const val SAMPLE_FAILED = "Could not polish the sample$KEPT"
    /** Thrown when the flow has no usable step. It reaches the Studio message when a retry finds no step to ask, so it is a key too. */
    const val CHOOSE_MODEL = "Choose a polishing model in Connections"

    const val PHONE_NEEDS_MODEL = "Download the polishing model to polish on this phone$KEPT"
    const val PHONE_TIMEOUT = "Polishing on this phone took too long$KEPT"
    const val PHONE_BUSY = "The phone model is busy$KEPT"
    const val PHONE_UNAVAILABLE = "Polishing on this phone is unavailable right now$KEPT"
    const val PHONE_CUSTOM_UNSUPPORTED = "A custom style cannot run on this phone model$KEPT"

    const val CUSTOM_EMPTY = "Your custom style gave back nothing$KEPT"
    const val CUSTOM_TOO_LONG = "Your custom style made it much longer$KEPT"
    const val CUSTOM_ASSISTANT = "Your custom style answered like a chat reply$KEPT"
    const val CUSTOM_SCRIPT = "Your custom style changed the script of your words$KEPT"
    const val CUSTOM_OVERFLOW = "Your custom style and note were too long for one request$KEPT"
    const val CUSTOM_PROMPT = "Your server did not accept your custom style$KEPT"
    const val CUSTOM_OTHER = "Your custom style could not be applied$KEPT"

    const val UNCONFIGURED = "Polishing isn't set up on your BabbleScribe server$KEPT" // brand-legacy: the stored key keeps its old words
    const val CUSTOM_UNSUPPORTED = "Your server cannot follow a custom style yet$KEPT"
    const val TIMEOUT = "Polishing timed out$KEPT"
    const val BUSY = "Server busy$KEPT"
    const val FILLERS_FAILED = "Remove fillers only could not run$KEPT"
    const val CHANGED_TOO_MUCH = "Polishing changed too much, so your original words were kept"
    const val UNAVAILABLE = "BabbleScribe server unavailable$KEPT" // brand-legacy: the stored key keeps its old words

    /** A connection step whose service refused the model it was asked for (the strict rule of [ModelRefusal]). Names no model. */
    const val MODEL_REFUSED = "Polishing model not accepted$KEPT"
    /** A connection step whose service did not accept the request for another reason (a 4xx other than 429 that is not a refusal). Never said of the paired server. */
    const val SERVICE_SETUP = "Polishing service needs setup$KEPT"
    /** A connection step that could not be reached or answered with a server error. Never said of the paired server, which keeps [UNAVAILABLE]. */
    const val SERVICE_UNAVAILABLE = "Polishing service unavailable$KEPT"

    /** The stored key for a phone skip: the plan's own note, then the shared ending. */
    fun skipped(skip: LocalPolishPlan.Skip) = skip.note + KEPT

    /** Joins a step's name to the notice when several steps failed: "Name: notice". [UserText] takes it apart again. */
    fun named(name: String, notice: String) = "$name: $notice"
}
