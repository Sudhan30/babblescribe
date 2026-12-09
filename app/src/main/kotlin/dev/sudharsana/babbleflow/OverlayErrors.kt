package dev.sudharsana.babbleflow

enum class ErrorAction { RETRY, COPY, OPEN, SETTINGS, DISMISS }

/** What kind of trouble an overlay error is, which decides how the panel talks about it. */
enum class ErrorClass { TEMPORARY, STALE_FIELD, PERMISSION, CONFIGURATION, PERMANENT }

/**
 * What the overlay knows about the world at the moment it classifies. All of it is read from the session or the screen
 * when the panel opens, never cached, so a field that changed after the error still counts as changed.
 */
data class ErrorFacts(
    /** The text field the take began in is still focused and is not a password field. */
    val targetValid: Boolean = true,
    val hasText: Boolean = false,
    /** The words are in Notes. */
    val textSaved: Boolean = false,
    /** The audio is kept and listed in Notes. Never true for a private take. */
    val audioKept: Boolean = false,
    val privateTake: Boolean = false,
)

/** [openScreen] and [settingsScreen] are [Routes] names; null means the action has no destination to open. */
data class OverlayError(
    val kind: ErrorClass,
    val detail: String,
    val actions: List<ErrorAction>,
    val openScreen: String? = null,
    val openLabel: String = "",
    /** With [openScreen] = history (Notes), the one take to open: a note id, or the recording id of a take without words. Null opens the list. */
    val openNoteId: String? = null,
    val settingsScreen: String? = null,
    val settingsLabel: String = "Settings",
)

/**
 * Pure rules for the floating mic's error panel. They reuse the failure the speech engines already report ([FailureKind],
 * [Delivery]) and add only the setup and capture faults that are not a provider answer ([StudioFault]).
 */
object OverlayErrors {
    /**
     * The `screen` name the overlay sends for [screen]. The Models button asks for Models filtered to [language] (a known
     * code). Without a known language it falls back to the plain name, which opens Models unfiltered.
     */
    fun appTarget(screen: String, language: String?): String = if (screen == Routes.MODELS) Routes.models(language) else screen

    /**
     * Whether repeating the take cannot spend money twice. True only when the engine says nothing was sent
     * ([Delivery.NOT_SENT], which the executor widens to [Delivery.MAYBE_PROCESSED] if any step may have been billed) and the
     * failure is the passing kind. Unknown failures, setup problems and anything that may have been processed stay false.
     */
    fun retrySafe(f: StudioFailure?): Boolean {
        if (f == null || f.fault != null) return false
        if (f.delivery != Delivery.NOT_SENT) return false
        return when (f.kind) {
            FailureKind.OFFLINE, FailureKind.RATE_LIMITED, FailureKind.SERVER_ERROR,
            FailureKind.DEADLINE_OR_BAD_RESPONSE, FailureKind.CANCELLED -> true
            else -> false
        }
    }

    /** [text] turns a string resource id into text in the user's language; it keeps this object free of an Android context. */
    fun classify(s: StudioState, facts: ErrorFacts, text: (Int) -> String): OverlayError {
        val f = s.failure
        val kept = when {
            facts.privateTake -> "Private take: kept encrypted on this phone only until you dismiss this."
            facts.audioKept -> text(R.string.notes_audio_kept)
            else -> ""
        }
        val kind = when {
            f?.fault == StudioFault.MIC_PERMISSION -> ErrorClass.PERMISSION
            f?.fault == StudioFault.NOT_CONFIGURED || f?.fault == StudioFault.MODEL_MISSING -> ErrorClass.CONFIGURATION
            f?.fault != null -> ErrorClass.PERMANENT
            f?.kind?.let { it in CONFIGURATION_KINDS } == true -> ErrorClass.CONFIGURATION
            f?.kind == null || f.kind in PERMANENT_KINDS -> ErrorClass.PERMANENT
            else -> ErrorClass.TEMPORARY
        }
        val retry = s.retry && retrySafe(f)
        val stale = !facts.targetValid
        // A changed field never gets text put back into it: no Retry, because the result could only land somewhere else.
        val canRetry = retry && !stale
        // A phone model that did not load already has its own sentence as the panel's title (memory or files); the speech service one would contradict it.
        val phoneLoadSaid = f?.loadFailure == ModelLoadFailure.MEMORY || f?.loadFailure == ModelLoadFailure.FILES
        val sentence = when {
            phoneLoadSaid -> ""
            f?.fault == StudioFault.MIC_PERMISSION -> "BabbleScribe needs the microphone to record."
            f?.fault == StudioFault.NOT_CONFIGURED -> "Choose a speech connection to dictate."
            f?.fault == StudioFault.NO_SPEECH -> "Nothing was heard. Try again closer to the mic."
            f?.fault == StudioFault.MIC_UNAVAILABLE -> "The microphone is busy or unavailable."
            f?.fault == StudioFault.START_REFUSED -> ForegroundStartRefused.MESSAGE
            f?.fault == StudioFault.DISCARDED -> "This take was dropped because saving is off."
            f?.fault == StudioFault.INTERRUPTED -> "Processing stopped unexpectedly."
            f?.fault == StudioFault.MODEL_MISSING -> "The speech model on this phone is missing. Download it again in Models."
            f?.fault == StudioFault.LOW_STORAGE -> "Your phone is almost out of storage. Free up some space, then try again."
            else -> when (f?.kind) {
                FailureKind.OFFLINE -> "No connection to the speech service."
                FailureKind.RATE_LIMITED -> "The speech service is busy right now."
                FailureKind.KEY_REJECTED -> "The speech service rejected your key."
                FailureKind.QUOTA_EXHAUSTED -> "Your speech allowance is used up."
                FailureKind.BAD_REQUEST -> "Your speech settings need attention."
                FailureKind.TOO_LONG -> "This recording is too long for the chosen service."
                FailureKind.NO_LANGUAGE_MODEL -> "No speech model for this language. Download one in Models."
                FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE ->
                    if (retry) "The speech service had a problem." else "The speech service had a problem and may already have processed this audio."
                else -> "Something went wrong."
            }
        }
        val open = when {
            facts.privateTake -> null
            facts.textSaved -> Routes.HISTORY to "Open note"
            facts.audioKept -> Routes.HISTORY to text(R.string.notes_open_recording)
            else -> null
        }
        val why = when {
            stale && f?.fault == null && f?.kind != null && kind == ErrorClass.TEMPORARY -> "The text field changed, so nothing will be typed into it."
            !retry && kind == ErrorClass.TEMPORARY -> "Retry is off so you are not charged twice." + if (open != null) " Open it to try again yourself." else ""
            else -> ""
        }
        val detail = listOf(sentence, why, kept).filter { it.isNotBlank() }.joinToString(" ")
        val settings = when {
            f?.fault == StudioFault.MIC_PERMISSION -> null to "Allow microphone"
            f?.fault == StudioFault.MODEL_MISSING -> Routes.MODELS to "Models"
            f?.kind == FailureKind.NO_LANGUAGE_MODEL -> Routes.MODELS to "Models"
            kind == ErrorClass.CONFIGURATION -> Routes.PROVIDERS to "Settings"
            else -> null to "Settings"
        }
        val actions = buildList {
            if (canRetry) add(ErrorAction.RETRY)
            if (facts.hasText) add(ErrorAction.COPY)
            if (open != null) add(ErrorAction.OPEN)
            if (kind == ErrorClass.CONFIGURATION || kind == ErrorClass.PERMISSION) add(ErrorAction.SETTINGS)
            add(ErrorAction.DISMISS)
        }
        return OverlayError(
            if (stale && kind == ErrorClass.TEMPORARY) ErrorClass.STALE_FIELD else kind,
            detail, actions, open?.first, open?.second.orEmpty(), if (open?.first == Routes.HISTORY) s.entryId ?: s.sessionId.takeIf { it.isNotBlank() } else null, settings.first, settings.second,
        )
    }

    private val CONFIGURATION_KINDS = setOf(FailureKind.KEY_REJECTED, FailureKind.QUOTA_EXHAUSTED, FailureKind.BAD_REQUEST, FailureKind.NO_LANGUAGE_MODEL)
    private val PERMANENT_KINDS = setOf(FailureKind.TOO_LONG, FailureKind.EMPTY, FailureKind.REJECTED)
}
