package dev.sudharsana.babbleflow

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** How one 30 second piece of a shared file ended. No case carries audio. */
internal sealed interface PieceResult {
    /**
     * Words came back. [provider] is the step's display name and [model] its model. [onPhone] says the phone's own model produced them.
     * [switched] names the step that stopped answering and the step that took over, set on the piece where that happened.
     */
    class Text(
        val text: String, val language: String?, val provider: String, val model: String, val onPhone: Boolean,
        val switched: Pair<String, String>? = null,
    ) : PieceResult
    /** The piece holds no speech. */
    object Empty : PieceResult
    /** A dictation is live: nothing was sent and no model was loaded. The runner waits and asks again. */
    object Paused : PieceResult
    /** No route can take the piece right now, but one may later (the paired server is out of reach and the phone cannot do the language). */
    object Waiting : PieceResult
    /** The piece cannot be done. [code] is a [ShareFailure] code. */
    class Failed(val code: String) : PieceResult
}

/** What the runner and the routes ask of the outside world: whether a dictation is live, and the paired server's one job slot. */
internal interface ShareGate {
    /** A take is recording or processing now. This is the controller's phase, not [LiveWork.takeLive], which stays true for the whole studio session. */
    fun takeActive(): Boolean
    /** A call to the paired server is about to start: a dictation that starts meanwhile waits for the server instead of moving to the cloud ([LabelGate]). */
    fun holdServer(ms: Long)
    /** The call ended. [answered] says the server sent an answer, so it let go of its job slot. */
    fun releaseServer(answered: Boolean)
}

/** The real [ShareGate]: the dictation controller's phase and [LabelGate]. */
internal class RealShareGate(private val probe: (suspend () -> Boolean?)? = null) : ShareGate {
    override fun takeActive(): Boolean = RecordingRuntime.peek()?.state?.value?.phase?.let { it in ACTIVE_PHASES } == true
    override fun holdServer(ms: Long) = LabelGate.hold(ms, probe)
    override fun releaseServer(answered: Boolean) { if (answered) LabelGate.release() else LabelGate.shrink(LabelGate.GRACE_MS) }
}

/** One shared file's way to words. Built once per job, closed when the job ends. */
internal interface ShareRoute : AutoCloseable {
    /** Turns one piece into text. Never sends audio or loads a model while a dictation is live. */
    suspend fun piece(pcm: ByteArray, index: Int): PieceResult
    /** Gives the phone model back (the job paused for a dictation). The next piece loads it again if it needs it. */
    fun releasePhone()
    /** How the steps went, names and reasons only, for the note's "How this was transcribed". */
    fun trace(): List<SpeechStepRow>
    /** The random run id the usage rows carry. */
    val runId: String
    /** Where this route sends audio: the flow and every connection's profile and key hash it was built from, never a key. See [ShareImportRunner]. */
    val fingerprint: String get() = ""
    /** The step doing this route's work was the paired server, forgotten since. Such a route is not rebuilt: it stops, and Continue builds the next. */
    val lostServer: Boolean get() = false
    /** Recognised words with the dictionary's sounds-like spellings replaced. */
    fun correct(text: String, checkpoint: () -> Unit = {}): String = text
}

/** The phone as a step of a route: the step itself, and how to open a loaded-once model for it. */
internal class PhoneSide(val step: RouteStep, val open: () -> PhoneEngine.Session?)

/**
 * The no cloud route (Q9): the paired server if it answers, else this phone if its model covers the language, else wait for the server. It is built on
 * purpose from exactly those two steps and does not use the speech flow, so the flow's rules (its steps, its phone last resort) can never put a cloud
 * provider on this path. The paired server is reached through Cloudflare, so its address is not checked against the user's own network: the guarantee
 * is that only the user's paired server and this phone ever get the audio, not that the audio stays on the local network. After a server step fails,
 * the server is not asked again for [serverBackoffMs], so a server that is down costs one call, not one per piece.
 */
internal class NoCloudRoute(
    private val server: RouteStep?,
    private val phone: PhoneSide?,
    private val languages: Set<String>,
    private val vocabulary: List<String>,
    private val gate: ShareGate,
    private val executor: FlowExecutor = FlowExecutor(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val serverBackoffMs: Long = SERVER_BACKOFF_MS,
    override val fingerprint: String = "",
) : ShareRoute {
    private val run = FlowRun()
    override val runId: String get() = run.id
    private val dictionary by lazy { DictionaryCorrector(vocabulary) }
    override fun correct(text: String, checkpoint: () -> Unit): String = dictionary.correct(text, checkpoint)
    private val route = StudioRoute(false, "", "", languages = languages, vocabulary = vocabulary, run = run, cloudAllowed = false, onEmpty = OnEmpty.STOP)
    private var session: PhoneEngine.Session? = null
    private var serverDownUntil = 0L
    /** The last piece that got words got them from this phone, so the job is not on the server. */
    private var onPhone = false
    override val lostServer get() = server?.forgotten == true && !onPhone

    override suspend fun piece(pcm: ByteArray, index: Int): PieceResult {
        // Before anything is sent or loaded: the dictation owns the server's one job slot and the phone's memory.
        if (gate.takeActive()) return PieceResult.Paused
        if (lostServer) return PieceResult.Failed(ShareFailure.ROUTE_FORGOTTEN)
        if (server != null && !server.forgotten && clock() >= serverDownUntil) {
            when (val result = callServer(server, pcm, index)) {
                // The only failure the call hands back is that the server was forgotten: the job stops and waits for a tap.
                is PieceResult.Text -> { onPhone = false; return result }
                PieceResult.Empty, is PieceResult.Failed -> return result
                else -> {}
            }
            // A dictation may have started while the server was being asked.
            if (gate.takeActive()) return PieceResult.Paused
        }
        val side = phone ?: return if (server != null) PieceResult.Waiting else PieceResult.Failed(ShareFailure.ROUTE_NONE)
        return callPhone(side, pcm, index)
    }

    private suspend fun callServer(step: RouteStep, pcm: ByteArray, index: Int): PieceResult {
        gate.holdServer(StepDeadline.SINGLE_STEP.callMs + StepDeadline.SINGLE_STEP.connectMs)
        var answered = false
        val outcome = try {
            executor.execute(route, listOf(step), run, SpeechRequest(pcm, languages, vocabulary, privateOnly = true), index + 1)
                .also { answered = it is SpeechOutcome.Text }
        } finally { gate.releaseServer(answered) }
        currentCoroutineContext().ensureActive()
        return when (outcome) {
            is SpeechOutcome.Text -> PieceResult.Text(outcome.text, outcome.language, step.name, step.model, onPhone = false)
            is SpeechOutcome.Failed -> if (outcome.serverForgotten) PieceResult.Failed(ShareFailure.ROUTE_FORGOTTEN) else if (outcome.kind == FailureKind.EMPTY) PieceResult.Empty else {
                // The server did not take this piece. The next try waits, so a dead server is asked once, not once per piece.
                serverDownUntil = clock() + serverBackoffMs
                PieceResult.Waiting
            }
        }
    }

    private suspend fun callPhone(side: PhoneSide, pcm: ByteArray, index: Int): PieceResult {
        val held = session ?: side.open()?.also { session = it }
        val outcome = executor.execute(route, listOf(side.step), run, SpeechRequest(pcm, languages, vocabulary, privateOnly = true, recognizer = held?.recognizer), index + 1)
        currentCoroutineContext().ensureActive()
        return when (outcome) {
            is SpeechOutcome.Text -> PieceResult.Text(outcome.text, outcome.language, side.step.name, side.step.model, onPhone = true).also { onPhone = true }
            is SpeechOutcome.Failed -> when (outcome.kind) {
                FailureKind.EMPTY -> PieceResult.Empty
                // The server was out of reach and the phone could not do it either: waiting for the server is the only way forward.
                else -> if (server != null) PieceResult.Waiting else PieceResult.Failed(ShareFailure.ROUTE_ALL_FAILED)
            }
        }
    }

    override fun releasePhone() { session?.let { session = null; it.close() } }
    override fun trace(): List<SpeechStepRow> = run.trace()
    override fun close() = releasePhone()

    companion object { const val SERVER_BACKOFF_MS = 60_000L }
}

/**
 * The speech flow route (Q6): the user's flow through [FlowExecutor] with a [StickyPolicy]. The first step that works on piece 1 keeps the whole file. When
 * it fails, the same step is asked again up to 3 times within about 2 minutes, and only then does the next step take over for the rest of the file;
 * [PieceResult.Text.switched] reports that once. The phone model, when the step that works is This phone, loads once and is released on a pause.
 * A dictation that starts during a retry wait ends the retries at once ([StickyPolicy.stop]), so the server is never asked while a take is live.
 */
internal class StickyFlowRoute(
    private val route: StudioRoute,
    private val gate: ShareGate,
    private val executor: FlowExecutor = FlowExecutor(),
    private val openPhone: (String, String) -> PhoneEngine.Session? = { _, _ -> null },
    private val phoneOnly: () -> Boolean = { PhoneOnly.isOn() },
    /** "Phone and my server only", read live before every piece: a switch turned on while the job runs holds from the next piece, never later. */
    private val cloudAllowedNow: () -> Boolean = { true },
    private val policy: (onSwitch: (String, String) -> Unit, stop: () -> Boolean) -> StickyPolicy = { onSwitch, stop -> StickyPolicy(onSwitch = onSwitch, stop = stop) },
    override val fingerprint: String = "",
) : ShareRoute {
    private val run = route.run ?: FlowRun()
    override val lostServer get() = route.steps.getOrNull(run.sticky)?.forgotten == true
    override val runId: String get() = run.id
    private val dictionary by lazy { DictionaryCorrector(route.vocabulary) }
    override fun correct(text: String, checkpoint: () -> Unit): String = dictionary.correct(text, checkpoint)
    private var session: PhoneEngine.Session? = null
    private var switched: Pair<String, String>? = null
    private val usesServer = route.steps.any { it.step.target == PAIRED_SERVER_ID }
    private val sticky = policy({ from, to -> switched = from to to }) { gate.takeActive().also { active -> if (active) stopFired = true } }.also {
        it.cloudAllowedNow = cloudAllowedNow
        // Every retry holds the server's one job slot again, so a dictation that starts during the wait still waits for the server.
        it.beforeAttempt = { if (usesServer) gate.holdServer(StepDeadline.SINGLE_STEP.callMs + StepDeadline.SINGLE_STEP.connectMs) }
    }

    override suspend fun piece(pcm: ByteArray, index: Int): PieceResult {
        if (gate.takeActive()) return PieceResult.Paused
        stopFired = false
        // The flow as it must run now: the privacy switches can only get stricter while a job waits.
        val live = sticky.live(route)
        val held = phoneSessionFor(SpeechPreload.phoneModel(live, phoneOnly()))
        switched = null
        var answered = false
        if (usesServer) gate.holdServer(StepDeadline.SINGLE_STEP.callMs + StepDeadline.SINGLE_STEP.connectMs)
        val outcome = try {
            executor.execute(live, live.steps, run, SpeechRequest(pcm, live.languages, live.vocabulary, privateOnly = !live.cloudAllowed, recognizer = held?.recognizer), index + 1, sticky)
                .also { answered = it is SpeechOutcome.Text }
        } finally { if (usesServer) gate.releaseServer(answered) }
        currentCoroutineContext().ensureActive()
        return when (outcome) {
            is SpeechOutcome.Text -> {
                val step = route.steps[run.sticky.coerceIn(0, route.steps.lastIndex)]
                PieceResult.Text(outcome.text, outcome.language, FlowNotice.nameOf(step), step.model, step.engine is PhoneEngine, switched)
            }
            is SpeechOutcome.Failed -> if (outcome.serverForgotten) PieceResult.Failed(ShareFailure.ROUTE_FORGOTTEN) else when (outcome.kind) {
                FailureKind.EMPTY -> PieceResult.Empty
                FailureKind.CANCELLED -> if (gate.takeActive() || stopRequested()) PieceResult.Paused else PieceResult.Failed(ShareFailure.ROUTE_ALL_FAILED)
                // No step may take the piece (a privacy switch was turned on, or no phone model covers the language): the job pauses with that reason.
                FailureKind.NO_LANGUAGE_MODEL -> PieceResult.Failed(ShareFailure.ROUTE_NONE)
                FailureKind.BAD_REQUEST -> if (outcome.delivery == Delivery.NOT_SENT && outcome.status == null) PieceResult.Failed(ShareFailure.ROUTE_NONE) else PieceResult.Failed(ShareFailure.ROUTE_ALL_FAILED)
                else -> PieceResult.Failed(shareFailureFor(outcome.kind))
            }
        }
    }

    /** Set when the policy's stop fired, so a cancelled outcome is a pause (L4) even when the dictation ended in the meantime. */
    @Volatile private var stopFired = false
    private fun stopRequested(): Boolean = stopFired.also { stopFired = false }

    /** The loaded model for [model], opened once; another model, or none, closes the one held first, so two models are never in memory together. */
    private fun phoneSessionFor(model: String?): PhoneEngine.Session? {
        val now = session
        if (model == null) { releasePhone(); return null }
        if (now != null && now.model == model) return now
        releasePhone()
        return openPhone(model, route.languages.singleOrNull().orEmpty())?.also { session = it }
    }

    override fun releasePhone() { session?.let { session = null; it.close() } }
    override fun trace(): List<SpeechStepRow> = run.trace()
    override fun close() = releasePhone()
}
