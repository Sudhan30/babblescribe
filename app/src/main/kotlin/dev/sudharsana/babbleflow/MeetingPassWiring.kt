package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences

/**
 * The speech flow as one meeting's pass uses it. It captures the route once ([StudioRoute.capture], so keys are read now and never stored in the
 * meeting record), and offers [FlowExecutor] only the steps a part is allowed to use: in words mode the steps that give word times, in turn mode the
 * steps that bill nothing per call. Every call still goes through the executor, so its filters ("On this phone only", "Phone and my server only",
 * language, step off or held) and the ADR-002 switching rules apply to every part as they do to dictation.
 */
internal class RoutedMeetingSpeech(
    private val route: StudioRoute, sink: UsageSink = UsageSink.NONE, prices: () -> PriceTable? = { null },
    /** Opens the loaded model of a This phone step for a model and a language; null loads nothing early (each part then loads its own, as before). A test passes a fake. */
    private val openPhone: (model: String, language: String) -> PhoneEngine.Session? = { _, _ -> null },
) : MeetingSpeech {
    override var onBilledSend: () -> Unit = {}
    /** "Phone and my server only", read when each part is sent (the route holds the value from when it was captured). */
    var cloudAllowed: () -> Boolean = { route.cloudAllowed }
    private val executor = FlowExecutor(sink, prices, onBilledSend = { onBilledSend() })
    private val run = route.run ?: FlowRun()
    private val all = route.steps
    private val infos = all.associateWith { SpeechStepInfo(it.name, it.model, it.engine.caps.network, it.engine.caps.wordTimes, it.server?.baseUrl?.let { u -> connectionHost(u) }.orEmpty()) }
    private val eligible = all.filter { step ->
        // A zero length probe: only the filters that need no audio decide here, and the executor decides again at every call.
        executor.skipReason(step, route, SpeechRequest(ByteArray(0), route.languages, emptyList()), 30) == null
    }
    private val dictionary by lazy { DictionaryCorrector(route.vocabulary) }
    override fun correct(text: String, checkpoint: () -> Unit): String = dictionary.correct(text, checkpoint)
    private var recordedSkips = false
    private var allowed: Set<String>? = null
    override fun restrictTo(names: Set<String>) { allowed = names }

    override val steps: List<SpeechStepInfo> = eligible.map { infos.getValue(it) }
    override val runId: String get() = run.id

    /** The one loaded phone model of this pass, with the model and language it was opened for. Read and written by the pass's own coroutine and by [close]. */
    private class Held(val model: String, val language: String, val session: PhoneEngine.Session)
    private val held = Any()
    private var phone: Held? = null

    override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
        val cloudOk = cloudAllowed()
        val list = eligible.filter { PassModeChoice.allows(subset, infos.getValue(it)) && (cloudOk || infos.getValue(it).network != EngineNetwork.CLOUD) && (allowed?.contains(PassModeChoice.keyName(infos.getValue(it))) ?: true) }
        if (list.isEmpty()) return PartResult.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, "No speech step can take this part.")
        if (!recordedSkips) {
            recordedSkips = true
            // Steps that sit out of this mode are named in the trace, once.
            eligible.filter { it !in list }.forEach { run.record(SpeechStepRow(1, 1, it.name, it.model, SpeechStepRow.SKIPPED, if (subset == Subset.TIMED) "no_times" else "billed_per_call", null, 0, 0, false)) }
        }
        val seconds = ((pcm.size + 31_999) / 32_000)
        val probe = SpeechRequest(pcm, route.languages, route.vocabulary, privateOnly = !cloudOk, wantTimes = wantTimes)
        // The step this part starts at, as the executor will pick it (it starts at the step that last worked, and skips what the filters refuse).
        val first = list.drop(run.sticky).firstOrNull { executor.skipReason(it, route, probe, seconds) == null }
        val session = phoneSessionFor((first?.engine as? PhoneEngine)?.model)
        val request = if (session == null) probe else SpeechRequest(pcm, route.languages, route.vocabulary, privateOnly = !cloudOk, wantTimes = wantTimes, recognizer = session.recognizer)
        return when (val outcome = executor.execute(route, list, run, request, chunk + 1)) {
            is SpeechOutcome.Text -> PartResult.Text(outcome.text, outcome.words, outcome.language, list.getOrNull(run.sticky)?.let { infos[it] })
            is SpeechOutcome.Failed -> PartResult.Failed(outcome.kind, outcome.delivery, outcome.note, outcome.serverForgotten)
        }
    }

    /**
     * The loaded model for the phone step a part starts at, opened the first time a part reaches one. The key is the one [PhoneEngine.transcribe] builds
     * for this request: the step's model and the pass's one language (a meeting's request is never flipped). A session is reused only for the same model
     * and language; any other key, or a part that starts at a step that is not This phone, lets the held model go first, so two models are never in
     * memory together. A held model that a mismatching request already closed (the personal dictionary changed) is opened again. Null when no model is held (no phone step, or the model could not be opened): the part then loads its own, as it always did.
     */
    private fun phoneSessionFor(model: String?): PhoneEngine.Session? = synchronized(held) {
        val language = route.languages.singleOrNull().orEmpty()
        val now = phone
        if (model == null) { closeHeld(); return null }
        if (now != null && now.model == model && now.language == language && now.session.recognizer.started) return now.session
        closeHeld()
        return openPhone(model, language)?.also { phone = Held(model, language, it) }
    }

    private fun closeHeld() { phone?.let { phone = null; it.session.close() } }

    /** Gives the phone model back. Safe to call any number of times and from any exit path; a later part opens it again. */
    override fun close() = synchronized(held) { closeHeld() }

    /** Waits for the model of any ended pass that was still loading when it was closed, so the speaker model never loads next to it. */
    override suspend fun awaitReleased() = PhoneEngine.Session.awaitClosedModels()

    /** The eligible steps a part of [subset] may use, in flow order, as the line under the chips names them. */
    fun eligibleFor(subset: Subset): List<First> = eligible.filter { PassModeChoice.allows(subset, infos.getValue(it)) }.map { First(it, it.engine.caps.network) }

    /** The first eligible step, which decides the mode and what the line under the chips says about the words. */
    class First(val step: RouteStep, val network: EngineNetwork)
    fun firstEligible(): First? = eligible.firstOrNull()?.let { First(it, it.engine.caps.network) }
    fun firstBilled(): First? = eligible.firstOrNull { it.engine.caps.network == EngineNetwork.CLOUD }?.let { First(it, EngineNetwork.CLOUD) }

    override fun restart() { run.sticky = 0; run.lastWorked = -1 }
    override fun trace(): List<SpeechStepRow> = run.trace()

    companion object {
        /** Captures today's saved speech flow for a meeting. Throws what [StudioRoute.capture] throws when no step can run. */
        fun capture(c: Context, language: String? = null): RoutedMeetingSpeech {
            val epoch = c.appPrefs().getLong("history_epoch", 0)
            val route = StudioRoute.capture(c, language, FlowRun(epoch))
            return RoutedMeetingSpeech(route, UsageSinks.sink(c), UsageSinks.prices(c)) { model, lang ->
                PhoneEngine.openSession(c.applicationContext, model, lang, PartialWakeLock(c.applicationContext, PartialWakeLock.MEETING_MODEL_TAG, PartialWakeLock.MEETING_TIMEOUT_MS))
            }.also { it.cloudAllowed = { SpeakerFlows.cloudAllowed(c) } }
        }
    }
}

/** The notes a pass writes to are the history repository's, with its rules for versions and for Clear history. */
internal class RepositoryNotes(private val repo: TranscriptRepository) : MeetingNotes {
    override suspend fun entry(id: String): TranscriptEntry? = repo.entry(id)
    override suspend fun save(entry: TranscriptEntry): Boolean =
        try { repo.save(entry, repo.policy(), VersionKind.TRANSCRIPTION) } catch (_: VersionKeepException) { false }
    override suspend fun versionIds(noteId: String): Set<String> = repo.versionsOf(noteId).map { it.id }.toSet()
}

/** Builds a runner on the real stores, flows and engines. */
internal object MeetingPassDeps {
    fun create(c: Context, prefs: SharedPreferences = c.appPrefs(), abandoned: () -> Boolean = { false }): PassDeps {
        val app = c.applicationContext
        val history = TranscriptRepository.get(app)
        return PassDeps(
            recordings = VoiceRecordingStore.get(app), meetings = MeetingRuntime.get(app), notes = RepositoryNotes(history),
            speakerSteps = { SpeakerFlows.resolve(app, SpeakerFlows.effective(app)) },
            speakerRoute = { SpeakerFlows.liveRoute(app) },
            speech = { language -> RoutedMeetingSpeech.capture(app, language) },
            epoch = { history.policy().epoch },
            usage = UsageSinks.sink(app),
            onPhoneSpeakerTime = { wall, audio -> MeetingEstimate.recordRtf(prefs, wall, audio) },
            abandoned = abandoned,
        )
    }

}

/** The measured speed of the phone speaker step, kept as `speaker_phone_rtf` (ADR-011 section 3, "Estimates and device gates"). */
internal object MeetingEstimate {
    const val PREF = "speaker_phone_rtf"
    /** Used until one pass has been measured on this phone (the desktop figure scaled for phone cores; unmeasured). */
    const val DEFAULT_RTF = 0.3f
    const val MIN_RTF = 0.02f
    const val MAX_RTF = 3.0f
    /** Passes under this much audio say too little about speed to be recorded. */
    const val MIN_AUDIO_MS = 5L * 60_000
    /** A phone pass expected to take longer than this offers "When charging". */
    const val CHARGING_OFFER_MS = 20L * 60_000

    fun rtf(prefs: SharedPreferences): Float = prefs.getFloat(PREF, DEFAULT_RTF).takeIf { it.isFinite() }?.coerceIn(MIN_RTF, MAX_RTF) ?: DEFAULT_RTF

    /** The wall time of the speaker step divided by the audio length, clamped, for a pass of at least [MIN_AUDIO_MS]. Anything else is ignored. */
    fun recordRtf(prefs: SharedPreferences, wallMs: Long, audioMs: Long) {
        if (audioMs < MIN_AUDIO_MS || wallMs <= 0) return
        prefs.edit().putFloat(PREF, (wallMs.toDouble() / audioMs).toFloat().coerceIn(MIN_RTF, MAX_RTF)).apply()
    }

    fun phoneMs(audioMs: Long, rtf: Float): Long = (audioMs * rtf).toLong().coerceAtLeast(0)
}
