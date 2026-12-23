package dev.sudharsana.babbleflow

import android.content.Context

/**
 * The words the user reads for the fixed English messages that tidy, rewrite, version keeping and the phone only switch produce. The
 * constants stay English because code compares them and stores them in results; the screens show them through [userText], which returns the
 * phone's language for every message it knows and the text itself for any other (a server's own words, a provider error).
 */
internal object UserText {
    private val exact: Map<String, Int> = mapOf(
        TidyRun.TOO_BIG to R.string.tdy_too_big,
        TidyRun.NOTHING_TO_TIDY to R.string.tdy_nothing_to_tidy,
        TidyRun.NOTHING_CHANGED to R.string.tdy_nothing_changed,
        TidyRun.UNCHANGED to R.string.tdy_already_tidy,
        TidyRun.TOO_SLOW to R.string.tdy_too_slow,
        TidyRun.PLAN_FAILED to R.string.tdy_plan_failed,
        RewriteRun.NEEDS_ROUTE to R.string.tdy_needs_route,
        RewriteRun.NEEDS_SERVER to R.string.tdy_needs_server,
        RewriteRun.SERVER_CANNOT_POLISH to R.string.tdy_server_cannot_polish,
        TranscriptRewrite.SERVER_CANNOT to R.string.tdy_server_cannot,
        PhoneOnly.REWRITE_PAUSED to R.string.tdy_rewrite_paused,
        PhoneOnly.TITLE_PAUSED to R.string.tdy_title_paused,
        PhoneOnly.NO_MODEL to R.string.phone_only_no_model,
        PhoneOnly.COMMAND_PAUSED to R.string.phone_only_commands_paused,
        PhoneOnly.SYNC_PAUSED to R.string.phone_only_sync_paused,
        PhoneOnly.REFUSED to R.string.phone_only_refused,
        PhoneOnly.ROUTE_PAUSED to R.string.lo_route_refused_phone_only,
        PhoneOnly.POLISH_PAUSED_NOTICE to R.string.tdy_polish_paused_notice,
        Distribution.HTTPS_ONLY to R.string.cm_https_only,
        TitleButtonRoute.NOTHING_CHOSEN to R.string.tdy_title_nothing_chosen,
        TitleButtonRoute.CLOUD_OFF to R.string.tdy_title_cloud_off,
        PolishSample.PHONE_ONLY_SAMPLE to R.string.tdy_phone_only_sample,
        PolishSample.ON_PHONE to R.string.tdy_on_phone,
        PolishSample.NOTHING_LEFT to R.string.tdy_nothing_left,
        PolishSample.CLOUD_OFF_GATE to R.string.lo_sample_cloud_off_gate,
        PolishSample.CLOUD_OFF_PRIVATE to R.string.lo_sample_cloud_off_private,
        PolishSample.EMPTY_SAMPLE to R.string.lo_sample_empty,
        PolishSample.TOO_BIG to R.string.lo_sample_too_big,
        PolishSample.TOO_SLOW to R.string.lo_sample_too_slow,
        PolishFlows.HELD to R.string.lo_polish_held,
        RouteRefused.CLOUD_OFF to R.string.lo_route_refused_cloud_off,
        RouteRefused.PHONE_ONLY to R.string.lo_route_refused_phone_only,
        RouteRefused.NEEDS_CONSENT to R.string.lo_route_refused_needs_consent,
        VoicePlayer.TOO_LONG to R.string.lo_play_too_long,
        VoicePlayer.PLAY_FAILED to R.string.lo_play_failed,
        VoicePlayer.PLAY_FAILED_GENERIC to R.string.lo_play_failed_generic,
        MEETING_WAIT_DICTATING to R.string.lo_meeting_wait_dictating,
        MEETING_WAIT_FINISHING to R.string.lo_meeting_wait_finishing,
        MeetingCapture.CANNOT_CONTINUE to R.string.lo_meeting_cannot_continue,
        MeetingGate.NOT_VISIBLE to R.string.lo_meeting_gate_not_visible,
        MeetingGate.NO_MICROPHONE to R.string.lo_meeting_gate_no_microphone,
        MeetingGate.PRIVATE_SESSION to R.string.lo_meeting_gate_private,
        MeetingGate.HISTORY_OFF to R.string.lo_meeting_gate_history_off,
        MeetingGate.BUSY to R.string.lo_meeting_gate_busy,
        MeetingGate.DICTATION to R.string.lo_meeting_gate_dictation,
        MeetingGate.NO_STORE to R.string.lo_meeting_gate_no_store,
        MeetingLimits.LIMIT_MESSAGE to R.string.lo_meeting_limit,
        MeetingLimits.PAUSE_LIMIT_MESSAGE to R.string.lo_meeting_pause_limit,
        VersionKeepException.MESSAGE to R.string.tdy_keep_failed,
        UNSAVED_DRAFT to R.string.tdy_unsaved_draft,
        PhoneOnly.RELATIONSHIP to R.string.tdy_relationship,
        "Accepted" to R.string.tdy_accepted,
        "Nothing to change" to R.string.tdy_nothing_to_change,
        "Nothing came back · your original is kept" to R.string.tdy_nothing_came_back,
        "Could not finish · your original is kept" to R.string.tdy_could_not_finish,
        CLOUD_OFF_PRIVATE to R.string.tdy_cloud_off_private,
        CLOUD_OFF_PHONE_ONLY to R.string.tdy_cloud_off_phone_only,
        TextMeaning.MESSAGE to R.string.rewrite_negation_changed,
        POLISH_CHOICE_NEEDED to R.string.tdy_choose_polish_model,
        MODEL_LIST_HINT to R.string.step_no_model_list,
        "Could not load models" to R.string.step_err_load_models,
        "Choose a model" to R.string.step_err_choose_model,
        "Enter a language code" to R.string.step_err_language_code,
        StudioController.PRIVATE_RECOVER_MESSAGE to R.string.studio_private_recover,
        StudioController.RECOVER_WAIT_MESSAGE to R.string.studio_private_wait,
        StudioController.RERUN_KEEP_MESSAGE to R.string.studio_rerun_keep_failed,
        StudioController.RERUN_SAVED_MESSAGE to R.string.studio_rerun_saved,
        StudioController.RERUN_SAME_MESSAGE to R.string.studio_rerun_same,
        StudioController.RERUN_SWITCHED_MESSAGE to R.string.studio_rerun_switched,
        PolishNotices.CHOOSE_MODEL to R.string.tdy_choose_polish_model,
        PolishNotices.SAMPLE_FAILED to R.string.tdy_sample_polish_failed,
        AndroidDictationCleaner.LONG_CUSTOM_NOTICE to R.string.tdy_long_custom,
        CleanupRouting.CLOUD_OFF_NOTICE to R.string.tdy_cloud_off_notice,
        CleanupRouting.PHONE_ONLY_NOTICE to R.string.tdy_polish_paused_notice,
        PhoneEngine.NOT_ENOUGH_MEMORY to R.string.speech_model_out_of_memory,
        PhoneEngine.COULD_NOT_LOAD to R.string.speech_model_files_unusable,
        MeetingPassRunner.ALREADY_FINDING to R.string.meeting_pass_already_finding,
        MeetingPassRunner.GONE to R.string.meeting_pass_gone,
        MeetingPassRunner.NOT_CLOSED to R.string.meeting_pass_not_closed,
        MeetingPassRunner.STOPPED to R.string.meeting_pass_stopped,
        MeetingPassRunner.UNEXPECTED to R.string.meeting_pass_unexpected,
        MeetingPassRunner.NO_SPEECH to R.string.meeting_pass_no_speech,
        MeetingPassRunner.NO_SPEAKERS to R.string.meeting_pass_no_speakers,
        MeetingPassRunner.NO_TIMES_BILLED to R.string.meeting_pass_no_times_billed,
        MeetingPassRunner.TOO_MANY_TURNS to R.string.meeting_pass_too_many_turns,
        MeetingPassRunner.NOT_SAVED to R.string.meeting_pass_not_saved,
        MeetingPassRuntime.FLOW_CHANGED to R.string.meeting_pass_flow_changed,
        MeetingPassRuntime.NEEDS_CONFIRM to R.string.meeting_pass_needs_confirm,
        Problems.SERVER_FORGOTTEN to R.string.server_forgotten_stopped,
        Problems.MODEL_MISSING to R.string.problem_model_missing,
        Problems.MODEL_NOT_CHOSEN to R.string.problem_model_not_chosen,
        Problems.LOW_STORAGE_START to R.string.problem_low_storage_start,
        Problems.LOW_STORAGE_DURING to R.string.problem_low_storage_during,
        Problems.LOW_STORAGE_EMPTY to R.string.problem_low_storage_empty,
        Problems.LOW_STORAGE_DURING_PRIVATE to R.string.problem_low_storage_during_private,
        Problems.LOW_STORAGE_SAVE to R.string.problem_low_storage_save,
        Problems.LOW_STORAGE_SAVE_PRIVATE to R.string.problem_low_storage_save_private,
        Problems.speech(FailureKind.OFFLINE) to R.string.problem_speech_offline,
        Problems.speech(FailureKind.KEY_REJECTED) to R.string.problem_speech_key_rejected,
        Problems.speech(FailureKind.QUOTA_EXHAUSTED) to R.string.problem_speech_quota_exhausted,
        Problems.speech(FailureKind.RATE_LIMITED) to R.string.problem_speech_rate_limited,
        Problems.speech(FailureKind.TOO_LONG) to R.string.problem_speech_too_long,
        Problems.speech(FailureKind.BAD_REQUEST) to R.string.problem_speech_bad_request,
        Problems.speech(FailureKind.SERVER_ERROR) to R.string.problem_speech_server_error,
        Problems.speech(FailureKind.DEADLINE_OR_BAD_RESPONSE) to R.string.problem_speech_deadline_or_bad_response,
        Problems.speech(FailureKind.EMPTY) to R.string.problem_speech_empty,
        Problems.speech(FailureKind.CANCELLED) to R.string.problem_speech_cancelled,
        Problems.speech(FailureKind.REJECTED) to R.string.problem_speech_rejected,
        Problems.speech(FailureKind.NO_LANGUAGE_MODEL) to R.string.problem_speech_no_language_model,
        Problems.speech(null) to R.string.problem_speech_generic,
        "Microphone unavailable" to R.string.problem_microphone_unavailable,
    ) + polishNotices()

    /**
     * The polishing failure keys (see [PolishNotices]) and the message each one reads as. Several keys share one message: the key says what the
     * code found, the message says what to do. Every message ends "Your words are kept as they were."
     */
    private fun polishNotices(): Map<String, Int> {
        val setup = R.string.tdy_polish_setup_needed
        val server = R.string.tdy_polish_server_trouble
        val noAnswer = R.string.tdy_polish_no_answer
        val phone = R.string.tdy_polish_phone_trouble
        val custom = R.string.tdy_polish_custom_trouble
        val tooMuch = R.string.tdy_polish_changed_too_much
        return mapOf(
            PolishNotices.SETUP_NEEDED to setup, PolishNotices.SETTINGS_CHANGED to R.string.tdy_polish_settings_changed, PolishNotices.UNCONFIGURED to R.string.tdy_polish_unconfigured,
            PolishNotices.TIMEOUT to noAnswer, PolishNotices.BUSY to noAnswer, PolishNotices.UNAVAILABLE to server,
            PolishNotices.PHONE_NEEDS_MODEL to R.string.tdy_polish_phone_needs_model,
            PolishNotices.PHONE_TIMEOUT to phone, PolishNotices.PHONE_BUSY to phone, PolishNotices.PHONE_UNAVAILABLE to phone,
            PolishNotices.PHONE_CUSTOM_UNSUPPORTED to custom, PolishNotices.CUSTOM_UNSUPPORTED to custom,
            PolishNotices.CUSTOM_EMPTY to custom, PolishNotices.CUSTOM_TOO_LONG to custom, PolishNotices.CUSTOM_ASSISTANT to custom,
            PolishNotices.CUSTOM_SCRIPT to custom, PolishNotices.CUSTOM_OVERFLOW to custom, PolishNotices.CUSTOM_PROMPT to custom,
            PolishNotices.CUSTOM_OTHER to custom,
            PolishNotices.CHANGED_TOO_MUCH to tooMuch, PolishNotices.FILLERS_FAILED to tooMuch,
            PolishNotices.MODEL_REFUSED to R.string.tdy_polish_model_refused, PolishNotices.SERVICE_SETUP to R.string.tdy_polish_service_setup,
            PolishNotices.SERVICE_UNAVAILABLE to R.string.tdy_polish_service_trouble,
        ) + LocalPolishPlan.Skip.values().associate { PolishNotices.skipped(it) to phone }
    }
    internal const val POLISH_CHOICE_NEEDED = "Choose a polishing model or turn polishing off"
    internal const val UNSAVED_DRAFT = "Save your changes first, then create the draft again."
    internal const val CLOUD_OFF_PRIVATE = "Cloud writing is off while a Private session is on. Finish or discard the private take or turn the switch off on the Recorder, or choose a writing connection on your own network."
    internal const val CLOUD_OFF_PHONE_ONLY = "Cloud writing is off while Phone and my server only is on. Choose a writing connection on your own network."

    private class Shape(val regex: Regex, val build: (Context, MatchResult) -> String)
    private val shapes = listOf(
        Shape(Regex("""^Goes to your server \((.*)\)\.$""")) { c, m -> c.getString(R.string.tdy_goes_to_server, m.groupValues[1]) },
        Shape(Regex("""^Sends this note to (.*)\. It stays on your own network\.$""")) { c, m -> c.getString(R.string.tdy_sends_own_network, m.groupValues[1]) },
        Shape(Regex("""^Sends this note to (.*)\. Their terms apply\. May be charged\.$""")) { c, m -> c.getString(R.string.tdy_sends_terms, m.groupValues[1]) },
        Shape(Regex("""^Sends this sample to (.*)\. It stays on your own network\.$""")) { c, m -> c.getString(R.string.lo_sample_sends_own_network, m.groupValues[1]) },
        Shape(Regex("""^Sends this sample to (.*)\. Their terms apply\. May be charged\.$""")) { c, m -> c.getString(R.string.lo_sample_sends_terms, m.groupValues[1]) },
        Shape(Regex("""^Where this goes changed\. (.*) Tap again to continue\.$""")) { c, m -> c.getString(R.string.tdy_destination_changed, show(c, m.groupValues[1])) },
        Shape(Regex("""^Accepted · this phone ran (.*) instead$""")) { c, m -> c.getString(R.string.tdy_accepted_phone, m.groupValues[1]) },
        Shape(Regex("""^Accepted · your paired server ran (.*) instead$""")) { c, m -> c.getString(R.string.tdy_accepted_server, m.groupValues[1]) },
        Shape(Regex("""^Nothing changed · (.*)$""")) { c, m -> c.getString(R.string.tdy_nothing_changed_because, c.getString(R.string.tdy_nothing_changed), show(c, m.groupValues[1])) },
        // A custom style failure adds the stored hint to the key (StudioText.noticeLine). The notice reads in the phone's language and the
        // "Edit your polishing style" row beside it already points to that place, so the English hint is not shown.
        Shape(Regex("""^(.*) · """ + Regex.escape(StudioText.EDIT_STYLE_HINT) + "$")) { c, m -> show(c, m.groupValues[1]) },
        Shape(Regex("""^Stopped early · (.*)$""")) { c, m -> c.getString(R.string.tdy_stopped_early, show(c, m.groupValues[1])) },
        Shape(Regex("""^(\d+) of (\d+) polished · (\d+) kept as spoken$""")) { c, m -> c.getString(R.string.tdy_partial_polished, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) },
        Shape(Regex("""^(\d+) of (\d+) polished · (\d+) kept as spoken · your style ran on each part separately$""")) { c, m -> c.getString(R.string.tdy_partial_polished_split, m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) },
        Shape(Regex("""^(\d+) of (\d+) parts tidied · the rest kept as it was$""")) { c, m -> c.getString(R.string.tdy_parts_tidied, m.groupValues[1].toInt(), m.groupValues[2].toInt()) },
    )

    /**
     * "Name: notice", which a run writes when several steps failed and the notice is about the first. The name is a connection's own name, or the
     * stored trace name of the phone or the paired server. Those two are left out, because each message already names its subject. Null when the
     * text is not that shape.
     */
    private fun named(c: Context, text: String): String? {
        var at = text.indexOf(": ")
        while (at > 0) {
            val notice = text.substring(at + 2)
            if (notice in polishKeys) {
                val name = text.substring(0, at)
                val message = c.getString(exact.getValue(notice))
                return if (name == "This phone" || name == "GPU server") message else c.getString(R.string.tdy_step_notice, name, message)
            }
            at = text.indexOf(": ", at + 1)
        }
        return null
    }
    private val polishKeys: Set<String> by lazy { polishNotices().keys }

    internal val known: Set<String> get() = exact.keys

    fun show(c: Context, text: String): String {
        exact[text]?.let { return c.getString(it) }
        // The same sentence, followed by the localised note that the audio was kept.
        if (text.startsWith(StudioController.NOTHING_TO_TRANSCRIBE)) return c.getString(R.string.studio_nothing_to_transcribe) + text.removePrefix(StudioController.NOTHING_TO_TRANSCRIBE)
        named(c, text)?.let { return it }
        for (shape in shapes) shape.regex.matchEntire(text)?.let { return shape.build(c, it) }
        return RecordingMessages.show(c, text)
    }
}

/** See [UserText]. */
internal fun userText(c: Context, text: String): String = UserText.show(c, text)
