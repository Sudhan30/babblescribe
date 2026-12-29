package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** How a pass finds the words that go with the speakers (ADR-011 section 3, "Alignment v1", D1). */
internal enum class PassPlan { WORDS, TURNS, NONE }

/** One eligible speech step, as the mode choice sees it: what it is called, where it sends audio and whether it can give word times. */
internal class SpeechStepInfo(val name: String, val model: String, val network: EngineNetwork, val wordTimes: Boolean, val host: String = "") {
    /** A billed cloud step: the only kind that may charge for a call. This phone, the paired server and an address on the user's own network do not. */
    val billed get() = network == EngineNetwork.CLOUD
}

/** Which of the eligible speech steps a part may use. */
internal enum class Subset { TIMED, FREE, ALL }

internal object PassModeChoice {
    /**
     * D1, chosen once before any speech call from the first eligible speech step: it gives word times, words mode; it does not and it is not billed
     * (This phone, the paired server, an address on the user's own network), turn mode, because neither bills per call; it does not and it is a
     * billed cloud step, no speakers (turn mode would send up to 2,500 requests an hour to a billed provider).
     */
    fun choose(eligible: List<SpeechStepInfo>): PassPlan {
        val first = eligible.firstOrNull() ?: return PassPlan.NONE
        return when {
            first.wordTimes -> PassPlan.WORDS
            !first.billed -> PassPlan.TURNS
            else -> PassPlan.NONE
        }
    }

    /** A step name or model as the flow key spells it: short, and free of the separators the key uses. */
    private fun clean(s: String) = s.take(40).map { if (it == '|' || it == ',' || it == ':' || it.isISOControl()) '_' else it }.joinToString("")
    /** Name, model, where it sends (network class) and the host it is configured with: editing a step's address changes the key, so the user is asked again. */
    fun keyName(step: SpeechStepInfo) = clean(step.name) + "/" + clean(step.model) + "@" + step.network.name + "@" + clean(step.host)

    fun subset(plan: PassPlan): Subset = if (plan == PassPlan.WORDS) Subset.TIMED else Subset.FREE
    fun allows(subset: Subset, step: SpeechStepInfo) = when (subset) { Subset.TIMED -> step.wordTimes; Subset.FREE -> !step.billed; Subset.ALL -> true }
}

/**
 * The flow of one pass as one short text: the speaker steps that can run and the speech steps a part may use. The End sheet shows a line built from the
 * same steps, the record keeps the text in `pending.flow`, and a pass sends audio only to the speech steps named in it.
 */
internal object MeetingPassFlow {
    private const val MAX_STEPS = 12
    fun key(speakerStepIds: List<String>, speechNames: List<String>, kind: String): String =
        (kind + "|s:" + speakerStepIds.take(MAX_STEPS).joinToString(",") { it.take(40).replace(Regex("[|,:]"), "_") } +
            "|p:" + speechNames.take(MAX_STEPS).joinToString(",")).take(MeetingValidator.MAX_TEXT)
    /** The speech steps a key names. */
    fun speechNames(key: String): Set<String> = key.substringAfter("|p:", "").split(',').filter { it.isNotEmpty() }.toSet()
    /** A speaker step as the key spells it: its id and the host its connection points at (empty for This phone). */
    fun speakerKey(step: SpeakerRouteStep): String = step.step.id + "@" + (if (step.address.isBlank()) "" else connectionHost(step.address))
    fun forPlan(speakerStepIds: List<String>, steps: List<SpeechStepInfo>, plan: PassPlan): String {
        val subset = if (plan == PassPlan.NONE) emptyList() else steps.filter { PassModeChoice.allows(PassModeChoice.subset(plan), it) }
        return key(speakerStepIds, subset.map(PassModeChoice::keyName), plan.name)
    }
    fun forPlain(steps: List<SpeechStepInfo>): String = key(emptyList(), steps.map(PassModeChoice::keyName), "PLAIN")
}

/** What one speech part came to. A failure carries a fixed sentence the app or the engine wrote, never audio or a provider body. */
internal sealed interface PartResult {
    class Text(val text: String, val words: List<TimedWord>?, val language: String?, val producer: SpeechStepInfo?) : PartResult
    class Failed(val kind: FailureKind, val delivery: Delivery, val note: String, val serverForgotten: Boolean = false) : PartResult
}

/** The speech flow as a pass uses it: the eligible steps in order, one call per part, and the trace of how the parts went. */
internal interface MeetingSpeech {
    /** Eligible steps in flow order, after the filters (On this phone only, Phone and my server only, language, step off or held). */
    val steps: List<SpeechStepInfo>
    /** The random run id the speech rows carry; the speaker row of the same pass carries it too. */
    val runId: String
    /** Called, before the audio of a part is handed to a billed step, so the record can say "may have been charged" before a kill could hide it. */
    var onBilledSend: () -> Unit
    /** Recognised words with the dictionary's sounds-like spellings replaced. */
    fun correct(text: String, checkpoint: () -> Unit = {}): String = text
    suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult
    /** From now on a part may go only to the steps whose [PassModeChoice.keyName] is in [names] (the steps the user was shown). */
    fun restrictTo(names: Set<String>) {}
    /** A new subset starts at its first step again. */
    fun restart()
    fun trace(): List<SpeechStepRow>
    /**
     * Lets go of what this speech flow holds in memory, such as the loaded phone model. Called when the pass ends however it ends, and before the speaker
     * step starts, so the speaker model and the speech model are never loaded together. Safe to call any number of times; a later part loads again.
     */
    fun close() {}
    /**
     * Returns when no speech model of an ended pass is still loading or closing (a Cancel that landed during a model load leaves the load to finish on
     * its own). Called after [close] and before the speaker step, so the speaker model never loads next to a speech model. Bounded, and cancellable.
     */
    suspend fun awaitReleased() {}
}

/** The note side of a pass: reading and saving the note and listing its versions. The real one wraps [TranscriptRepository]. */
internal interface MeetingNotes {
    suspend fun entry(id: String): TranscriptEntry?
    /** Saves with the note's current history rules. False when history is off, was cleared meanwhile, or the note could not be written. */
    suspend fun save(entry: TranscriptEntry): Boolean
    suspend fun versionIds(noteId: String): Set<String>
}

internal class PassDeps(
    val recordings: VoiceRecordingStore,
    val meetings: MeetingStore,
    val notes: MeetingNotes,
    val speakerSteps: () -> List<SpeakerRouteStep>,
    val speakerRoute: () -> SpeakerRoute,
    /** The speech flow for this meeting; the argument is the language the recording was made in (the language pair), or null. */
    val speech: (String?) -> MeetingSpeech,
    val epoch: () -> Long,
    val usage: UsageSink = UsageSink.NONE,
    val speakerExecutor: SpeakerFlowExecutor = SpeakerFlowExecutor(),
    val now: () -> Long = System::currentTimeMillis,
    val newId: () -> String = ::newVersionId,
    val hasSpeech: (ByteArray) -> Boolean = SpeechPresence::hasSpeech,
    val peak: (ByteArray) -> Int = StudioPcm::peak,
    /** Wall clock milliseconds of the phone speaker step, for the measured time factor ([MeetingEstimate.recordRtf]). Called with the audio length too. */
    val onPhoneSpeakerTime: (wallMs: Long, audioMs: Long) -> Unit = { _, _ -> },
    /**
     * True when the service was ended by Android (its time limit, or it was destroyed) rather than by the user's Cancel: a pass that is cut short that
     * way writes nothing, exactly like a kill, so the meeting stays `finding` and offers "Finish finding speakers" (ADR-011 section 3, D2).
     */
    val abandoned: () -> Boolean = { false },
)

/** What the user asked for. [resume] is "Finish finding speakers"; [confirmed] is the tap that lets a step that may have been charged be asked again. */
internal class PassRequest(
    val noteId: String, val speakers: Int? = null, val resume: Boolean = false, val confirmed: Boolean = false,
    /** The flow key of the line the user was shown ([MeetingPassFlow]). A pass whose flow is not this one does not send; null skips the check. */
    val flow: String? = null,
)

internal enum class PassStage { STARTING, SPEAKERS, WORDS, TURNS, PLAIN, SAVING }

internal data class PassProgress(val stage: PassStage, val done: Int = 0, val total: Int = 0, val step: String = "")

internal sealed interface PassResult {
    /** The note is saved. [passId] is null for the plain transcript. */
    class Saved(val noteId: String, val passId: String?, val mode: String?) : PassResult
    /** Nothing ran: the speech or speaker flow is not the one the user was shown (it changed since). The screen shows the new line and asks again. */
    object FlowChanged : PassResult
    /** Nothing ran: the pass must not be resent without the user (a step may already have been charged). */
    object NeedsConfirm : PassResult
    /** Nothing ran and nothing changed: the meeting is not in a state a pass can start from. */
    class Refused(val message: String) : PassResult
    /** The pass ended without a transcript. [offerPlain] shows "Get the transcript without speakers"; [maybeCharged] adds the charge line. */
    class Failed(val message: String, val offerPlain: Boolean, val maybeCharged: Boolean = false) : PassResult
    object Cancelled : PassResult
}

/**
 * The note text of a pass: one paragraph a turn, "Speaker A · 00:12:31" then the words, cut at [MAX] characters at a paragraph (ADR-011 section 3,
 * "The note and its versions"). The pass keeps the whole meeting; letter labels only, because names are applied when a view renders. Pure.
 */
internal object MeetingNoteText {
    const val MAX = VersionValidator.MAX_TEXT

    fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    }

    /** [text] cut to [MAX] characters, never between the two halves of a surrogate pair. */
    fun cut(text: String): String = if (text.length <= MAX) text else text.take(if (text[MAX - 1].isHighSurrogate()) MAX - 1 else MAX)

    /** The default label, in English: the note text is stored once, so its labels do not follow the phone's language. */
    val DEFAULT_LABEL: (String) -> String = { if (it == SpeakerSegments.OTHERS) "Other speakers" else "Speaker $it" }

    fun build(segments: List<SpeakerSegment>, label: (String) -> String = DEFAULT_LABEL): String = built(segments, label).first

    /** How many leading segments [build] keeps with [label]: a longer name can push the last paragraphs over [MAX]. */
    fun kept(segments: List<SpeakerSegment>, label: (String) -> String = DEFAULT_LABEL): Int = built(segments, label).second

    private fun built(segments: List<SpeakerSegment>, label: (String) -> String): Pair<String, Int> {
        val out = StringBuilder()
        var kept = 0
        for (s in segments) {
            val paragraph = "${label(s.key)} · ${clock(s.startMs)}\n${s.text}"
            val extra = paragraph.length + (if (out.isEmpty()) 0 else 2)
            if (out.length + extra > MAX) break
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(paragraph)
            kept++
        }
        return out.toString() to kept
    }
}

/**
 * Runs one speaker pass over a meeting (ADR-011 section 3, "How the pass runs"). The phone finds who spoke when, the speech flow writes the words in
 * words mode (word times, aligned to the turns) or turn mode (one request a turn, no times), and the result is saved as the note, a version and a pass.
 * Every status move goes through [MeetingStatus.canMove]. A kill writes nothing: the status stays `finding` and the record says where it was, and
 * nothing here resumes by itself. A step that may have been charged sets `pending.maybe_billed`, which only the user's tap lets go.
 * An ElevenLabs speaker step answers with words and speakers in one call ([ScribeSpeakerEngine]); the phone step answers with turns.
 */
internal class MeetingPassRunner(private val d: PassDeps) {

    suspend fun run(req: PassRequest, progress: (PassProgress) -> Unit = {}): PassResult = guarded(req.noteId, plain = false) { epoch, record, meeting, hadPass ->
        // Decided from the STORED state, never from what the caller says: a meeting that is already `finding` is only ever resumed (resume = true),
        // and one whose record says a step may have been charged is never sent again without the user's confirmation.
        val resuming = meeting.status == MeetingStatus.FINDING
        if (resuming && !req.resume) return@guarded PassResult.Refused(ALREADY_FINDING)
        if (resuming && meeting.pending?.maybeBilled == true && !req.confirmed) return@guarded PassResult.NeedsConfirm
        val speech = d.speech(record.language.takeIf { it.isNotBlank() })
        try {
            val steps = d.speakerSteps()
            val runnable = d.speakerExecutor.runnable(steps, d.speakerRoute(), ((record.durationMs + 999) / 1000).toInt())
            val key = MeetingPassFlow.forPlan(runnable.map(MeetingPassFlow::speakerKey), speech.steps, PassModeChoice.choose(speech.steps))
            if (!flowOk(req.flow, meeting.pending?.flow, key, resuming)) return@guarded PassResult.FlowChanged
            speech.restrictTo(MeetingPassFlow.speechNames(key))
            // Parts an unfinished pass left are dropped before this one's `speakers` step, which reads as "the parts are untouched".
            if (!resuming && meeting.pending != null && meeting.pending.step != "speakers") cleanParts(record)
            val count = req.speakers?.takeIf { it in 1..SpeakerSegments.MAX_SPEAKERS } ?: if (resuming) meeting.speakerCount else null
            start(meeting, epoch, MeetingPending(if (resuming) meeting.pending?.step ?: "speakers" else "speakers", attempts = (meeting.pending?.attempts ?: -1).let { if (resuming) it + 1 else 0 }.coerceIn(0, MeetingValidator.MAX_ATTEMPTS),
                maybeBilled = meeting.pending?.maybeBilled == true, flow = key), count)
            val billed = { markBilled(req.noteId, epoch) }
            speech.onBilledSend = billed
            // Only the steps the line and the flow key named: a rule that changes while a step runs must not bring in a step the user was never shown.
            pipeline(req, epoch, record, count, speech, runnable, progress, hadPass)
        } finally { closeSpeech(speech) }
    }

    /** "Get the transcript without speakers": the same speech flow over the whole recording in 30 s parts, no times, saved as the note with no pass. */
    suspend fun runPlain(noteId: String, progress: (PassProgress) -> Unit = {}, confirmed: Boolean = false, flow: String? = null): PassResult = guarded(noteId, plain = true) { epoch, record, meeting, _ ->
        val charged = meeting.status == MeetingStatus.FINDING && meeting.pending?.maybeBilled == true
        if (charged && !confirmed) return@guarded PassResult.NeedsConfirm
        val speech = d.speech(record.language.takeIf { it.isNotBlank() })
        try {
            val key = MeetingPassFlow.forPlain(speech.steps)
            if (!flowOk(flow, meeting.pending?.flow, key, meeting.status == MeetingStatus.FINDING)) return@guarded PassResult.FlowChanged
            speech.restrictTo(MeetingPassFlow.speechNames(key))
            // A killed plain pass keeps the parts it wrote. Any other parts are dropped before the step says `plain`, so a kill in between
            // never leaves another mode's parts to be read back as plain ones.
            val keep = meeting.status == MeetingStatus.FINDING && meeting.pending?.step == "plain"
            if (!keep) cleanParts(record)
            val cached = if (keep) d.recordings.get(noteId).transcriptChunks else 0
            // Kept parts written under another flow stay marked in the record: this run stores its own flow, so a second kill would otherwise forget them.
            val otherWriter = if (cached == 0) null else meeting.pending?.otherWriter
                ?: meeting.pending?.flow.let { old -> if (old == key) null else old?.let { MeetingPassFlow.speechNames(it).firstOrNull() }.orEmpty() }
            start(meeting, epoch, MeetingPending("plain", maybeBilled = meeting.pending?.maybeBilled == true, flow = key, otherWriter = otherWriter), meeting.speakerCount)
            speech.onBilledSend = { markBilled(noteId, epoch) }
            speech.restart()
            // A plain pass has no speaker step, so this is the one place it waits for the model of a pass that was cancelled while it loaded: its first part
            // (or the fall back to This phone after a server fails) must not load a second model next to the late one. Bounded, and a Cancel ends it at once.
            speech.awaitReleased()
            val texts = ArrayList<String>(); var language: String? = null; var producer: SpeechStepInfo? = null
            val parts = d.recordings.speechChunks(record)
            val total = ((record.durationMs + 29_999) / 30_000).toInt().coerceAtLeast(1)
            for ((i, chunk) in parts.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(PassProgress(PassStage.PLAIN, i + 1, total))
                if (i < cached) {
                    chunk.fill(0)
                    val done = d.recordings.text(noteId, i)
                    if (done.original.isNotBlank()) texts += done.original.trim()
                    language = language ?: done.language
                    continue
                }
                val result = if (silent(chunk)) null else speech.part(chunk, i, false, Subset.ALL)
                chunk.fill(0)
                when (result) {
                    null -> d.recordings.text(noteId, i, StudioText(""))
                    is PartResult.Text -> {
                        d.recordings.text(noteId, i, heard(speech, StudioText(result.text, language = result.language)))
                        if (result.text.isNotBlank()) texts += result.text.trim()
                        language = language ?: result.language; producer = result.producer ?: producer
                    }
                    is PartResult.Failed -> when (result.kind) {
                        FailureKind.EMPTY -> d.recordings.text(noteId, i, StudioText(""))
                        FailureKind.CANCELLED -> throw CancellationException("cancelled")
                        else -> return@guarded PassResult.Failed(said(result), offerPlain = false, maybeCharged = result.delivery == Delivery.MAYBE_PROCESSED)
                    }
                }
            }
            if (texts.isEmpty()) return@guarded PassResult.Failed(NO_SPEECH, offerPlain = false)
            progress(PassProgress(PassStage.SAVING))
            val job = currentCoroutineContext()
            val text = texts.joinToString("\n") { speech.correct(it) { job.ensureActive() } }.let(MeetingNoteText::cut)
            // Parts kept from a killed pass may have another writer ([otherWriter]). That, or a step that may have been charged, means the words did not all
            // come from this phone. With nothing sent now, the earlier writer is named.
            val mixed = cached > 0 && (otherWriter != null || d.meetings.getMeeting(noteId, epoch)?.pending?.maybeBilled == true)
            val kept = (if (otherWriter != null) otherWriter.ifEmpty { null } else meeting.pending?.flow?.takeIf { cached > 0 }?.let { MeetingPassFlow.speechNames(it).firstOrNull() })?.substringBefore('@')
            val provider = producer?.name ?: kept?.substringBefore('/').orEmpty()
            val model = producer?.model ?: kept?.substringAfter('/', "").orEmpty()
            val writer = producer ?: speech.steps.firstOrNull()
            val entry = noteEntry(noteId, record, text, speech, provider, model, language, mode = if (!mixed && writer?.network == EngineNetwork.NONE) "phone" else "remote",
                original = texts.joinToString("\n").let(MeetingNoteText::cut))
            if (!d.notes.save(entry)) return@guarded PassResult.Failed(NOT_SAVED, offerPlain = false)
            finish(noteId, epoch, MeetingStatus.READY, null)
            PassResult.Saved(noteId, null, null)
        } finally { closeSpeech(speech) }
    }

    // ---- the pipeline ----------------------------------------------------------------------------------------------------------------

    private suspend fun pipeline(
        req: PassRequest, epoch: Long, record: VoiceRecording, count: Int?, speech: MeetingSpeech, steps: List<SpeakerRouteStep>, progress: (PassProgress) -> Unit, hadPass: Boolean,
    ): PassResult {
        val noteId = req.noteId
        val audio = MeetingPcm.audio(record) { d.recordings.pcm(record) }
        // No speakers at all (a billed first speech step without word times) is known before anything runs: diarization is not spent on it.
        var plan = PassModeChoice.choose(speech.steps)
        if (plan == PassPlan.NONE && steps.none { it.engine.caps.allInOne }) return PassResult.Failed(NO_SPEAKERS, offerPlain = true)
        progress(PassProgress(PassStage.SPEAKERS, step = steps.firstOrNull()?.name.orEmpty()))
        // The speech model is let go before the speaker model loads (6 GB phones): the two are never in memory together.
        closeSpeech(speech)
        // A speech model of a pass that was cancelled while it loaded may still be loading or closing: wait for it (a Cancel still ends this at once).
        speech.awaitReleased()
        val startedAt = d.now()
        val found = d.speakerExecutor.execute(d.speakerRoute(), steps, audio, count) { markBilled(noteId, epoch) }
        val tookMs = (d.now() - startedAt).coerceAtLeast(0)
        logSpeakerUsage(speech.runId, found, record.durationMs, epoch)
        val producer = found.producer
        when (val outcome = found.outcome) {
            is SpeakerOutcome.Failed -> {
                // Recorded before the cancel is thrown, so a stop after an upload still asks before the meeting is sent again.
                if (found.maybeCharged) markBilled(noteId, epoch)
                if (outcome.kind == FailureKind.CANCELLED) throw CancellationException("cancelled")
                return PassResult.Failed(Problems.speech(outcome.kind), offerPlain = true, maybeCharged = found.maybeCharged)
            }
            is SpeakerOutcome.Words -> {
                if (found.maybeCharged) markBilled(noteId, epoch)
                val source = source(record, PassMode.ALL_IN_ONE, producer, speech, outcome.language)
                return save(noteId, epoch, record, speech, source, SpeakerSegments.build(outcome.words), null, outcome.language, hadPass, progress)
            }
            is SpeakerOutcome.Turns -> {
                if (producer?.local == true) d.onPhoneSpeakerTime(tookMs, record.durationMs)
                if (plan == PassPlan.NONE) return PassResult.Failed(NO_SPEAKERS, offerPlain = true)
                val turns = outcome.turns
                var attempt = plan
                var reuse = req.resume
                while (true) {
                    val words = if (attempt == PassPlan.WORDS) wordsMode(req, reuse, epoch, record, speech, progress) else turnMode(req, reuse, epoch, record, turns, speech, progress)
                    when (words) {
                        is Stage.Failed -> return words.result
                        // A phone or paired step gave no word times: the pass restarts in turn mode, and no cached part is reused (they carry no turn labels).
                        is Stage.NoTimes -> { attempt = PassPlan.TURNS; plan = attempt; reuse = false; speech.restart(); updatePending(noteId, epoch) { it.copy(step = "turns") }; continue }
                        is Stage.Words -> {
                            val mode = if (attempt == PassPlan.WORDS) PassMode.PHONE_WORDS else PassMode.PHONE_TURNS
                            val aligned = if (attempt == PassPlan.WORDS) SpeakerAligner.align(words.list, turns) else words.list
                            val source = source(record, mode, producer, speech, words.language)
                            return save(noteId, epoch, record, speech, source, SpeakerSegments.build(aligned), turns, words.language, hadPass, progress)
                        }
                    }
                }
            }
        }
    }

    private sealed interface Stage {
        class Words(val list: List<TimedWord>, val language: String?) : Stage
        class Failed(val result: PassResult) : Stage
        object NoTimes : Stage
    }

    private suspend fun wordsMode(
        req: PassRequest, reuse: Boolean, epoch: Long, record: VoiceRecording, speech: MeetingSpeech, progress: (PassProgress) -> Unit,
    ): Stage {
        val noteId = req.noteId
        val keep = reuse && storedStep(noteId, epoch) == "words"
        if (!keep) cleanParts(record)
        updatePending(noteId, epoch) { it.copy(step = "words") }
        val cached = if (keep) d.recordings.get(noteId).transcriptChunks else 0
        val placed = ArrayList<TimedWord>(); var language: String? = null
        val total = ((record.durationMs + 29_999) / 30_000).toInt().coerceAtLeast(1)
        for ((i, chunk) in d.recordings.speechChunks(record).withIndex()) {
            currentCoroutineContext().ensureActive()
            progress(PassProgress(PassStage.WORDS, i + 1, total))
            val part: StudioText = if (i < cached) { chunk.fill(0); d.recordings.text(noteId, i) } else if (silent(chunk)) {
                chunk.fill(0); StudioText("").also { d.recordings.text(noteId, i, it) }
            } else {
                val result = try { speech.part(chunk, i, true, Subset.TIMED) } finally { chunk.fill(0) }
                when (result) {
                    is PartResult.Failed -> when (result.kind) {
                        FailureKind.EMPTY -> StudioText("").also { d.recordings.text(noteId, i, it) }
                        FailureKind.CANCELLED -> throw CancellationException("cancelled")
                        else -> return Stage.Failed(PassResult.Failed(said(result), offerPlain = true, maybeCharged = result.delivery == Delivery.MAYBE_PROCESSED))
                    }
                    is PartResult.Text -> {
                        val timed = result.words?.takeIf { it.isNotEmpty() }
                        if (timed == null && result.text.isNotBlank()) {
                            // Text without times. On a billed cloud step the pass stops; anywhere else it restarts in turn mode.
                            return if (result.producer?.billed == true) Stage.Failed(PassResult.Failed(NO_TIMES_BILLED, offerPlain = true)) else Stage.NoTimes
                        }
                        heard(speech, StudioText(result.text, language = result.language, words = timed)).also { d.recordings.text(noteId, i, it) }
                    }
                }
            }
            part.words?.let { placed += MeetingTimeline.words(i, it) }
            language = language ?: part.language
        }
        if (placed.isEmpty()) return Stage.Failed(PassResult.Failed(NO_SPEECH, offerPlain = false))
        return Stage.Words(placed, language)
    }

    private suspend fun turnMode(
        req: PassRequest, reuse: Boolean, epoch: Long, record: VoiceRecording, turns: List<SpeakerTurn>, speech: MeetingSpeech, progress: (PassProgress) -> Unit,
    ): Stage {
        val noteId = req.noteId
        val plan = SpeakerAligner.turnChunks(turns, record.durationMs)
        val chunks = when (plan) {
            is TurnChunking.Refused -> return Stage.Failed(PassResult.Failed(TOO_MANY_TURNS, offerPlain = true))
            is TurnChunking.Ready -> plan.chunks.sortedWith(compareBy({ it.startMs }, { it.endMs }))
        }
        // The cached parts belong to this exact chunk plan: a different plan (another count, another pass) must not read them back.
        val stepName = "turns:" + planHash(chunks)
        val keep = reuse && storedStep(noteId, epoch) == stepName
        if (!keep) cleanParts(record)
        updatePending(noteId, epoch) { it.copy(step = stepName) }
        val cached = if (keep) d.recordings.get(noteId).transcriptChunks else 0
        val cursor = MeetingPcm.Cursor(record.sampleRate) { d.recordings.pcm(record) }
        val texts = ArrayList<Pair<SpeakerTurn, String>>(); var language: String? = null
        try {
            for ((i, turn) in chunks.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(PassProgress(PassStage.TURNS, i + 1, chunks.size))
                val text: String = if (i < cached) d.recordings.text(noteId, i).original else {
                    val pcm = cursor.read(turn.startMs, turn.endMs)
                    try {
                        if (pcm.isEmpty() || silent(pcm)) "".also { d.recordings.text(noteId, i, StudioText("")) }
                        else when (val result = speech.part(pcm, i, false, Subset.FREE)) {
                            is PartResult.Failed -> when (result.kind) {
                                FailureKind.EMPTY -> "".also { d.recordings.text(noteId, i, StudioText("")) }
                                FailureKind.CANCELLED -> throw CancellationException("cancelled")
                                else -> return Stage.Failed(PassResult.Failed(said(result), offerPlain = true, maybeCharged = result.delivery == Delivery.MAYBE_PROCESSED))
                            }
                            is PartResult.Text -> {
                                language = language ?: result.language
                                result.text.trim().also { d.recordings.text(noteId, i, heard(speech, StudioText(it, language = result.language))) }
                            }
                        }
                    } finally { pcm.fill(0) }
                }
                if (text.isNotBlank()) texts += turn to text
            }
        } finally { cursor.close() }
        val words = SpeakerAligner.turnWords(texts)
        if (words.isEmpty()) return Stage.Failed(PassResult.Failed(NO_SPEECH, offerPlain = false))
        return Stage.Words(words, language)
    }

    // ---- saving ----------------------------------------------------------------------------------------------------------------------

    private fun source(record: VoiceRecording, mode: String, producer: SpeakerRouteStep?, speech: MeetingSpeech, language: String?): MeetingPassBuilder.Source {
        val speaker = SpeakerStepInfo(
            route = if (producer == null || producer.local) RouteType.ON_DEVICE.name else RouteType.CLOUD.name, connectionKind = if (producer?.local != false) "phone" else null,
            provider = producer?.name.orEmpty().take(MeetingValidator.MAX_TEXT), model = producer?.model.orEmpty().take(MeetingValidator.MAX_TEXT),
        )
        return MeetingPassBuilder.Source(d.newId(), d.now(), null, mode, speaker, speech.trace().take(SpeechStepRow.MAX_ROWS), language?.take(MeetingValidator.MAX_CODE),
            MeetingPcm.totalMs(record).coerceAtMost(MeetingValidator.MAX_MS))
    }

    private suspend fun save(
        noteId: String, epoch: Long, record: VoiceRecording, speech: MeetingSpeech, source: MeetingPassBuilder.Source, built: SpeakerSegments.Built,
        turns: List<SpeakerTurn>?, language: String?, hadPass: Boolean, progress: (PassProgress) -> Unit,
    ): PassResult {
        if (built.segments.isEmpty()) return PassResult.Failed(NO_SPEECH, offerPlain = false)
        progress(PassProgress(PassStage.SAVING))
        // The one place a speaker pass corrects words, whichever step wrote them. The note keeps the recognised words as its original.
        val job = currentCoroutineContext()
        val corrected = SpeakerSegments.Built(built.segments.map { s ->
            s.copy(text = speech.correct(s.text) { job.ensureActive() }.takeIf { it.length <= MeetingValidator.MAX_SEGMENT_TEXT } ?: s.text)
        }, built.speakers, built.truncated)
        val text = MeetingNoteText.build(corrected.segments)
        val producer = speech.trace().lastOrNull { it.outcome == SpeechStepRow.OK }
        val entry = noteEntry(noteId, record, text, speech, producer?.profile.orEmpty(), producer?.model.orEmpty(), language, mode = "meeting_speakers", steps = source.speechSteps, original = MeetingNoteText.build(built.segments))
        fun build(versionId: String?) = MeetingPassBuilder.build(MeetingPassBuilder.Source(source.id, source.createdAt, versionId, source.mode, source.speakerStep, source.speechSteps, source.language, source.audioMs), corrected)
        val live = d.meetings.getMeeting(noteId, epoch)
        fun protectedIds(versions: Set<String>) =
            d.meetings.listPasses(noteId, epoch).filter { it.versionId != null && it.versionId in versions }.map { it.id }.toSet() + setOfNotNull(live?.summary?.passId)
        // The pass is written first, without its version, so a pass that cannot be stored leaves the note as it was; a note that cannot be saved takes the pass back.
        // No eviction yet: taking this pass back must not leave an older pass lost.
        if (d.meetings.putPass(noteId, build(null), epoch, protectedIds(d.notes.versionIds(noteId)), evict = false) != MeetingWrite.Saved) return PassResult.Failed(NOT_SAVED, offerPlain = false)
        // A note deleted while this pass ran must stay deleted: with its meeting row gone, nothing more is written and the pass is taken back.
        if (d.meetings.getMeeting(noteId, epoch) == null) { d.meetings.deletePass(noteId, source.id); return PassResult.Failed(NOT_SAVED, offerPlain = false) }
        if (!d.notes.save(entry)) { d.meetings.deletePass(noteId, source.id); return PassResult.Failed(NOT_SAVED, offerPlain = false) }
        // The note exists now; the version it made (or the one it matches) is what the pass belongs to.
        val versionId = d.notes.entry(noteId)?.activeVersionId
        val pass = build(versionId)
        // The note is saved: now the pass is written again with its version, and the oldest passes make room.
        if (d.meetings.putPass(noteId, pass, epoch, protectedIds(d.notes.versionIds(noteId))) != MeetingWrite.Saved) return PassResult.Failed(NOT_SAVED, offerPlain = false)
        finish(noteId, epoch, MeetingStatus.READY, null)
        return PassResult.Saved(noteId, pass.id, pass.mode)
    }

    private fun noteEntry(
        noteId: String, record: VoiceRecording, text: String, speech: MeetingSpeech, provider: String, model: String, language: String?, mode: String,
        steps: List<SpeechStepRow> = speech.trace().take(SpeechStepRow.MAX_ROWS), original: String = text,
    ) = TranscriptEntry(
        id = noteId, createdAt = record.createdAt, text = text, original = original, source = "meeting", durationMs = record.durationMs,
        model = model, provider = provider, speechMode = mode, reportedLanguage = language,
        recordingId = noteId, speechSteps = steps, usageRunId = speech.runId.takeIf { UsageSets.ID.matches(it) },
    )

    // ---- state -----------------------------------------------------------------------------------------------------------------------

    private class Started(val epoch: Long, val record: VoiceRecording, val meeting: MeetingRecord, val hadPass: Boolean)

    /** Closes the speech flow's hold on memory. A close that throws must not hide the pass's own result or its cancellation. */
    private fun said(result: PartResult.Failed) = if (result.serverForgotten) Problems.SERVER_FORGOTTEN else Problems.speech(result.kind)

    private fun closeSpeech(speech: MeetingSpeech) { try { speech.close() } catch (_: Exception) {} }

    /** Checks the meeting can start a pass, runs [body], and turns every way out into the right status. A kill never reaches the code after [body]. */
    private suspend fun guarded(noteId: String, plain: Boolean, body: suspend (Long, VoiceRecording, MeetingRecord, Boolean) -> PassResult): PassResult {
        val epoch = d.epoch()
        val record = runCatching { d.recordings.get(noteId) }.getOrNull() ?: return PassResult.Refused(GONE)
        val meeting = d.meetings.getMeeting(noteId, epoch) ?: return PassResult.Refused(GONE)
        if (record.frames <= 0) return PassResult.Refused(GONE)
        // A pass starts from a closed meeting, or resumes one that is already `finding` (never both at once: the service runs one job).
        val resuming = meeting.status == MeetingStatus.FINDING
        if (!resuming && !MeetingStatus.canMove(meeting.status, MeetingStatus.FINDING)) return PassResult.Refused(NOT_CLOSED)
        val hadPass = d.meetings.listPasses(noteId, epoch).isNotEmpty()
        try {
            // A Cancel that landed before this pass began stops it here, before any engine is called, and settles the meeting like any other Cancel.
            currentCoroutineContext().ensureActive()
            val result = body(epoch, record, meeting, hadPass)
            if (result is PassResult.Failed || result === PassResult.NeedsConfirm) settle(noteId, epoch, hadPass, if (result is PassResult.Failed) result.message else null, keepFinding = result === PassResult.NeedsConfirm)
            return result
        } catch (e: CancellationException) {
            if (!d.abandoned()) withContext(NonCancellable) { settle(noteId, epoch, hadPass, STOPPED, keepFinding = false) }
            throw e
        } catch (e: Exception) {
            // Android ending the service can surface as another exception than a cancellation: that writes nothing either.
            if (!d.abandoned()) settle(noteId, epoch, hadPass, UNEXPECTED, keepFinding = false)
            return PassResult.Failed(UNEXPECTED, offerPlain = !plain)
        }
    }

    /**
     * Whether the flow now is one the user agreed to. When the caller says which line the user saw ([shown]), it must match, on a resume too: the stored flow
     * ([stored]) never stands in for a line that named something else. Only a caller with no line resumes on the stored flow.
     */
    private fun flowOk(shown: String?, stored: String?, now: String, resuming: Boolean): Boolean =
        if (shown != null) shown == now else !resuming || stored == null || stored == now

    private fun start(meeting: MeetingRecord, epoch: Long, pending: MeetingPending, count: Int?) {
        val next = meeting.copy(status = MeetingStatus.FINDING, updatedAt = d.now(), pending = pending, speakerCount = count)
        check(MeetingStatus.canMove(meeting.status, next.status)) { "A pass cannot start from ${meeting.status}" }
        check(d.meetings.putMeeting(next, epoch) == MeetingWrite.Saved) { "Could not save the meeting" }
    }

    /** `finding` to `finding` with new pending fields: the killed pass leaves exactly this behind. */
    private fun updatePending(noteId: String, epoch: Long, change: (MeetingPending) -> MeetingPending) {
        val meeting = d.meetings.getMeeting(noteId, epoch) ?: return
        if (meeting.status != MeetingStatus.FINDING || !MeetingStatus.canMove(meeting.status, MeetingStatus.FINDING)) return
        val pending = meeting.pending ?: MeetingPending("speakers")
        check(d.meetings.putMeeting(meeting.copy(pending = change(pending), updatedAt = d.now()), epoch) == MeetingWrite.Saved) { "Could not save the meeting" }
    }

    /** Throws when the record could not be written: a send that cannot be recorded as possibly charged must not happen. */
    private fun markBilled(noteId: String, epoch: Long) = updatePending(noteId, epoch) { if (it.maybeBilled) it else it.copy(maybeBilled = true) }

    private fun planHash(chunks: List<SpeakerTurn>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (t in chunks) digest.update("${t.speaker}|${t.startMs}|${t.endMs};".toByteArray())
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    private fun storedStep(noteId: String, epoch: Long) = d.meetings.getMeeting(noteId, epoch)?.pending?.step

    /** Success: ready, pending gone. */
    private fun finish(noteId: String, epoch: Long, status: String, failure: String?) {
        val meeting = d.meetings.getMeeting(noteId, epoch) ?: return
        if (!MeetingStatus.canMove(meeting.status, status)) return
        d.meetings.putMeeting(meeting.copy(status = status, updatedAt = d.now(), pending = failure?.let { f -> meeting.pending?.copy(failure = f.take(MeetingValidator.MAX_TEXT)) }), epoch)
    }

    /**
     * A pass that ended without a transcript. With an earlier pass or a note the meeting is `ready` again (that pass stays and the reason is shown); with none it is
     * `failed`. The reason lives in `pending.failure` and `pending` keeps its step so the view can say where it stopped. [keepFinding] leaves the status
     * alone (the user must confirm a resend first).
     */
    private suspend fun settle(noteId: String, epoch: Long, hadPass: Boolean, failure: String?, keepFinding: Boolean) {
        val meeting = d.meetings.getMeeting(noteId, epoch) ?: return
        if (keepFinding) return
        if (meeting.status != MeetingStatus.FINDING) return
        // A meeting that has a note (a plain transcript, say) stays `ready` too: the note is still there to read.
        val to = if (hadPass || runCatching { d.notes.entry(noteId) }.getOrNull() != null) MeetingStatus.READY else MeetingStatus.FAILED
        if (!MeetingStatus.canMove(meeting.status, to)) return
        val pending = (meeting.pending ?: MeetingPending("speakers")).copy(failure = failure?.take(MeetingValidator.MAX_TEXT))
        d.meetings.putMeeting(meeting.copy(status = to, updatedAt = d.now(), pending = pending), epoch)
    }

    private fun cleanParts(record: VoiceRecording) {
        d.recordings.modify(record.id) { it.copy(transcriptChunks = 0, originalWords = 0, cleanupOutcome = "none") }
    }

    private suspend fun heard(speech: MeetingSpeech, part: StudioText): StudioText {
        val job = currentCoroutineContext()
        return part.corrected(speech.correct(part.original) { job.ensureActive() })
    }

    private fun silent(pcm: ByteArray) = d.peak(pcm) < 64 || !d.hasSpeech(pcm)

    private fun logSpeakerUsage(runId: String, found: SpeakerFlowResult, audioMs: Long, epoch: Long) {
        if (!UsageSets.ID.matches(runId)) return
        for (row in found.trace) {
            if (row.outcome == SpeakerStepRow.SKIPPED) continue
            runCatching { d.usage.record(SpeakerUsageRows.build(runId, row, found.producer?.takeIf { row.step == it.name && row.model == it.model }, audioMs, epoch)) }
        }
    }

    companion object {
        const val ALREADY_FINDING = "Finding who spoke is already under way for this meeting. Use Finish finding speakers."
        const val GONE = "This meeting is no longer on this phone."
        const val NOT_CLOSED = "Finish the recording first, then find who spoke."
        const val STOPPED = "Stopped before it finished."
        const val UNEXPECTED = "Something went wrong. Nothing was lost: the audio is kept."
        const val NO_SPEECH = "No speech was recognized in this meeting."
        const val NO_SPEAKERS = "Speakers were not found. You can still get the transcript without speakers."
        const val NO_TIMES_BILLED = "The speech step did not return word times, so speakers cannot be matched to the words. You can still get the transcript without speakers."
        const val TOO_MANY_TURNS = "This meeting has too many speaker changes to write the words turn by turn. You can still get the transcript without speakers."
        const val NOT_SAVED = "The transcript is ready, but it could not be saved. Check that Save history is on."
    }
}

/** The usage row of a speaker step (feature `speakers`). A phone step logs time only: no audio, tokens or money. Pure. */
internal object SpeakerUsageRows {
    fun build(runId: String, row: SpeakerStepRow, step: SpeakerRouteStep?, audioMs: Long, epoch: Long): UsageCall {
        val phone = step == null || step.local
        val failed = row.outcome == SpeakerStepRow.FAILED
        return UsageCall(
            runId = runId, feature = "speakers",
            connectionId = if (phone) PHONE_TARGET else step!!.step.target.takeIf { UsageSets.ID.matches(it) } ?: "unknown",
            connectionKind = if (phone) "phone" else "unknown", route = if (phone) RouteType.ON_DEVICE.name else RouteType.CLOUD.name,
            model = UsageSets.model(row.model),
            status = when { !failed -> "ok"; row.failure == FailureKind.CANCELLED.name -> "cancelled"; else -> "failed" },
            latencyMs = row.ms.coerceAtLeast(0), failure = if (failed) row.failure else null,
            audioMs = if (phone) null else audioMs, maybePaid = row.maybePaid, epoch = epoch,
        )
    }
}
