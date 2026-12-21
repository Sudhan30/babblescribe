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

/**
 * What the error panel shows: one [sentence] for the problem, which is the same every time for the same problem, and at most one [kept] line that says
 * where the audio or the words are. [openScreen] and [settingsScreen] are [Routes] names; null means the action has no destination to open.
 */
data class OverlayError(
    val kind: ErrorClass,
    val sentence: String,
    val actions: List<ErrorAction>,
    /** Where the audio is kept, or that a Private session take lives only on this phone. Empty when there is nothing to say. */
    val kept: String = "",
    val openScreen: String? = null,
    val openLabel: String = "",
    /** With [openScreen] = history (Notes), the one take to open: a note id, or the recording id of a take without words. Null opens the list. */
    val openNoteId: String? = null,
    val settingsScreen: String? = null,
    val settingsLabel: String = "",
    /** When the failure was a refused model on a speech step, the step's id for the in-memory app handoff. */
    val refusedStepId: String? = null,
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

    /**
     * The one sentence for the problem, from string resources through [text]. It reads only the failure the take recorded, never the controller's own
     * message. Only the panel reads this sentence: the pill's error text still shows the controller's message, and moving it here waits for a later
     * slice of the redesign. Resource ids stay at this Android edge (ADR 0018).
     */
    fun sentence(s: StudioState, text: (Int) -> String): String = sentence(s, refusedService = null, text = text)

    fun sentence(s: StudioState, refusedService: String?, text: (Int) -> String): String {
        val f = s.failure
        if (f?.modelHint == true && !refusedService.isNullOrBlank()) {
            return String.format(text(R.string.model_refused_notice), refusedService)
        }
        val retry = s.retry && retrySafe(f)
        return text(
            when {
                f?.loadFailure == ModelLoadFailure.MEMORY -> R.string.speech_model_out_of_memory
                f?.loadFailure == ModelLoadFailure.FILES -> R.string.speech_model_files_unusable
                f?.fault == StudioFault.MIC_PERMISSION -> R.string.overlay_err_mic_permission
                f?.fault == StudioFault.NOT_CONFIGURED -> R.string.overlay_err_not_configured
                f?.fault == StudioFault.NO_SPEECH -> R.string.overlay_err_no_speech
                f?.fault == StudioFault.MIC_UNAVAILABLE -> R.string.overlay_err_mic_unavailable
                f?.fault == StudioFault.START_REFUSED -> R.string.overlay_err_start_refused
                f?.fault == StudioFault.DISCARDED -> R.string.overlay_err_discarded
                f?.fault == StudioFault.INTERRUPTED -> R.string.overlay_err_interrupted
                f?.downloading == true -> R.string.model_still_downloading
                f?.fault == StudioFault.MODEL_MISSING -> R.string.overlay_err_model_missing
                f?.fault == StudioFault.LOW_STORAGE -> R.string.overlay_err_low_storage
                else -> when (f?.kind) {
                    FailureKind.OFFLINE -> R.string.overlay_err_offline
                    FailureKind.RATE_LIMITED -> R.string.overlay_err_rate_limited
                    FailureKind.KEY_REJECTED -> R.string.overlay_err_key_rejected
                    FailureKind.QUOTA_EXHAUSTED -> R.string.overlay_err_quota
                    FailureKind.BAD_REQUEST -> R.string.overlay_err_bad_request
                    FailureKind.TOO_LONG -> R.string.overlay_err_too_long
                    FailureKind.NO_LANGUAGE_MODEL -> R.string.overlay_err_no_language_model
                    FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE ->
                        if (retry) R.string.overlay_err_server_retry else R.string.overlay_err_server_maybe
                    else -> R.string.overlay_err_generic
                }
            },
        )
    }

    /** [text] turns a string resource id into text in the user's language; it keeps this object free of an Android context. */
    fun classify(s: StudioState, facts: ErrorFacts, text: (Int) -> String): OverlayError = classify(s, facts, refusedService = null, text = text)

    fun classify(s: StudioState, facts: ErrorFacts, refusedService: String?, text: (Int) -> String): OverlayError {
        val f = s.failure
        val kept = when {
            facts.privateTake -> text(R.string.overlay_err_private_kept)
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
        val staleField = stale && kind == ErrorClass.TEMPORARY
        // One sentence. A passing failure in a field that changed says the field instead, because that is what decides what the person can do next.
        val sentence = if (staleField) text(R.string.overlay_err_stale_field) else sentence(s, refusedService, text)
        val open = when {
            facts.privateTake -> null
            facts.textSaved -> Routes.HISTORY to text(R.string.overlay_error_open_note)
            facts.audioKept -> Routes.HISTORY to text(R.string.notes_open_recording)
            else -> null
        }
        val refusedStepId = if (f?.modelHint == true && !refusedService.isNullOrBlank()) f.stepId else null
        val settings = when {
            f?.fault == StudioFault.MIC_PERMISSION -> null to text(R.string.vk_allow_mic)
            f?.fault == StudioFault.MODEL_MISSING -> Routes.MODELS to text(R.string.overlay_error_models)
            f?.kind == FailureKind.NO_LANGUAGE_MODEL -> Routes.MODELS to text(R.string.overlay_error_models)
            refusedStepId != null -> Routes.STUDIO to text(R.string.overlay_error_settings)
            kind == ErrorClass.CONFIGURATION -> Routes.SPEECH to text(R.string.overlay_error_settings)
            else -> null to text(R.string.overlay_error_settings)
        }
        val actions = buildList {
            if (canRetry) add(ErrorAction.RETRY)
            if (facts.hasText) add(ErrorAction.COPY)
            if (open != null) add(ErrorAction.OPEN)
            if (kind == ErrorClass.CONFIGURATION || kind == ErrorClass.PERMISSION) add(ErrorAction.SETTINGS)
            add(ErrorAction.DISMISS)
        }
        return OverlayError(
            if (staleField) ErrorClass.STALE_FIELD else kind,
            sentence, actions, kept, open?.first, open?.second.orEmpty(), if (open?.first == Routes.HISTORY) s.entryId ?: s.sessionId.takeIf { it.isNotBlank() } else null, settings.first, settings.second,
            refusedStepId = refusedStepId,
        )
    }

    private val CONFIGURATION_KINDS = setOf(FailureKind.KEY_REJECTED, FailureKind.QUOTA_EXHAUSTED, FailureKind.BAD_REQUEST, FailureKind.NO_LANGUAGE_MODEL)
    private val PERMANENT_KINDS = setOf(FailureKind.TOO_LONG, FailureKind.EMPTY, FailureKind.REJECTED)
}
