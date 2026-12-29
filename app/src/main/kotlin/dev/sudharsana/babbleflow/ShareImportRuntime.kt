package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Decodes the staged bytes of [ShareJob.id] and commits them as the recording of the same id. Blocking: call it off the main thread. */
internal interface ShareDecoder {
    /** [DecodeResult.Ok] only after the recording is committed into the library. Any other result leaves no recording behind. */
    fun decode(job: ShareJob, cancelled: () -> Boolean): DecodeResult
}

/** The note a job writes, through the history rules (Clear history, history off, edits the user made meanwhile). */
internal interface ShareNotes {
    /** The note as it is now, or null when there is no such note. */
    suspend fun entry(id: String): TranscriptEntry?
    /** [epoch] is the job's own history epoch, never a fresh one: a Clear history after the job began makes every save refuse. */
    suspend fun save(entry: TranscriptEntry, expectedText: String?, epoch: Long): TranscriptRepository.ProgressSave
    /** The history epoch now. */
    suspend fun epoch(): Long
    /** History is on and still in [epoch]: nothing was cleared since the job began. */
    suspend fun valid(epoch: Long): Boolean
}

/** The real [ShareNotes], on the history repository. */
internal class RepositoryShareNotes(private val repo: TranscriptRepository) : ShareNotes {
    override suspend fun entry(id: String): TranscriptEntry? = repo.entry(id)
    override suspend fun save(entry: TranscriptEntry, expectedText: String?, epoch: Long) = repo.saveProgress(entry, HistoryPolicy(true, epoch), expectedText)
    override suspend fun epoch(): Long = repo.policy().epoch
    override suspend fun valid(epoch: Long): Boolean = repo.policy().let { it.enabled && it.epoch == epoch }
}

/** What the runner needs from the world. Every one is a seam: the tests pass fakes, [ShareImportDeps.create] builds the real ones. */
internal class ShareDeps(
    val jobs: ShareJobs,
    val recordings: VoiceRecordingStore,
    val decoder: ShareDecoder,
    /** The route of one job, or null when none can be built (no flow step can run, no phone model, no server). */
    val route: (ShareJob) -> ShareRoute?,
    val notes: ShareNotes,
    val gate: ShareGate,
    /** The note title for a file of this many milliseconds, in the user's language. */
    val noteTitle: (durationMs: Long) -> String,
    /** Gives back the staged bytes of a job. */
    val dropStaged: (String) -> Unit,
    /** Returns when the network changed or after at most 15 minutes, whichever is first. */
    val waitForServer: suspend () -> Unit,
    val sleep: suspend (Long) -> Unit = { delay(it) },
    val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Called with every state change of a job, for the notification. */
    val onChange: (ShareJob) -> Unit = {},
    /** Android ended the service's time: the job stops after the current piece and waits for the user's tap. */
    val abandoned: () -> Boolean = { false },
    /** The user cancelled this job. */
    val cancelRequested: (String) -> Boolean = { false },
    /**
     * Where the job's route would go if it were built now ([ShareRoute.fingerprint] of that route), or null when none can be built. Asked before every
     * piece: a change means a connection or switch was edited, so the route is rebuilt from the settings as they are. Null for this seam: no check.
     */
    val currentFingerprint: ((ShareJob) -> String?)? = null,
    /** The steps of a route that failed, when the job ends on a failure: the Speech flow then says why that step did not work last time (W-013). */
    val stepsFailed: (List<SpeechStepRow>) -> Unit = {},
    /** A step of this name produced words: whatever was said about its last failure is out of date. */
    val stepWorked: (String) -> Unit = {},
)

/** How one run of a job ended. */
internal sealed interface ShareRunResult {
    object Done : ShareRunResult
    class Failed(val code: String) : ShareRunResult
    /** Stopped on purpose or by Android: the job waits for the user's tap. */
    object PausedAsk : ShareRunResult
    /** The job is gone (cancelled by the user or removed). */
    object Gone : ShareRunResult
}

/**
 * Runs one shared file from its staged bytes to a saved note, in the import lane that is outside the dictation controller (design share-audio-in,
 * section 5). Dictation comes first: before every piece it asks [ShareGate.takeActive] (a take that is recording or processing, not the whole studio
 * session), and while one is live it gives the phone model back, sends nothing and waits. The job is in [LiveWork] as [LiveKind.SHARE_IMPORT] for
 * exactly as long as this call runs, however it ends, so Library never calls its audio interrupted and Delete waits.
 *
 * A shared file is someone else's voice. The note this saves is written here, not through the dictation controller, so the "own voice" rules are applied
 * here: no snippet expansion, no voice command check, polishing off and no automatic title, a fixed localised title, and source `shared` or
 * `shared_local` by destination.
 */
internal class ShareImportRunner(private val d: ShareDeps) {

    suspend fun run(jobId: String): ShareRunResult {
        // Read before the job counts as live: from then on Forget leaves it to this run, which therefore has to see that Forget itself.
        val forgetMark = PairedForgets.mark()
        return LiveWork.run(jobId, LiveKind.SHARE_IMPORT) { withContext(Dispatchers.IO) { runLive(jobId, forgetMark) } }
    }

    private fun set(id: String, change: (ShareJob) -> ShareJob): ShareJob? = d.jobs.update(id, change)?.also { d.onChange(it) }

    private fun fail(id: String, code: String): ShareRunResult {
        set(id) { it.copy(state = ShareState.FAILED, failure = code) }
        d.dropStaged(id)
        return ShareRunResult.Failed(code)
    }

    private fun pauseAsk(id: String, code: String = ""): ShareRunResult {
        set(id) { it.copy(state = ShareState.PAUSED_ASK, failure = code) }
        return ShareRunResult.PausedAsk
    }

    private suspend fun runLive(id: String, forgetMark: Long): ShareRunResult {
        val box = RouteBox()
        try {
            // A job that is gone, or finished (done, or failed and so cancelled and waiting for its audio to be deleted), is never started or brought back.
            val waiting = d.jobs.get(id)?.takeIf { !it.state.finished } ?: return ShareRunResult.Gone
            // Cleared history since the file was shared ends it, and nothing of it is decoded onto the phone again. History that is only off
            // pauses it: the file waits with what it holds.
            val epochNow = d.notes.epoch()
            if (waiting.historyEpoch != ShareJob.NO_EPOCH && waiting.historyEpoch != epochNow) return fail(id, ShareFailure.HISTORY_OFF)
            if (!d.notes.valid(epochNow)) return pauseAsk(id, ShareFailure.HISTORY_OFF)
            // Forget may pause the job after it was picked to run: it waits for Continue like any other it paused.
            val taken = set(id) {
                if (it.state == ShareState.PAUSED_ASK && it.failure == ShareFailure.ROUTE_FORGOTTEN) it
                else it.copy(state = if (d.recordings.exists(id)) ShareState.RUNNING else ShareState.DECODING, failure = "")
            }
            if (taken?.state == ShareState.PAUSED_ASK) return ShareRunResult.PausedAsk
            // 1. Decode, unless an earlier run already committed the recording (a kill between the commit and the first piece).
            if (!d.recordings.exists(id)) {
                val job = d.jobs.get(id) ?: return ShareRunResult.Gone
                val decoded = d.decoder.decode(job) { d.abandoned() || d.cancelRequested(id) }
                // A cancel makes the decoder answer as if it failed. It is the user's own choice, so it ends quietly: no failure notice, nothing counted.
                if (d.cancelRequested(id)) { cancelledJob(id); return ShareRunResult.Gone }
                when (decoded) {
                    is DecodeResult.Ok -> set(id) { it.copy(cutAt40 = decoded.cutAt40, durationMs = decoded.durationMs) }
                    DecodeResult.NoAudio -> return fail(id, ShareFailure.DECODE_NO_AUDIO)
                    DecodeResult.HasVideo -> return fail(id, ShareFailure.DECODE_HAS_VIDEO)
                    DecodeResult.Stalled -> return fail(id, ShareFailure.DECODE_STALLED)
                    DecodeResult.Failed -> {
                        // A run that was cancelled may answer late, after the person has continued the job: it must not fail it.
                        currentCoroutineContext().ensureActive()
                        return if (d.abandoned()) pauseAsk(id, ShareFailure.SERVICE_TIMEOUT) else fail(id, ShareFailure.DECODE_FAILED)
                    }
                }
                d.dropStaged(id)
            }
            currentCoroutineContext().ensureActive()
            val record = d.recordings.get(id)
            val pieces = ((record.frames + PIECE_FRAMES - 1) / PIECE_FRAMES).toInt().coerceAtLeast(1)
            set(id) { it.copy(state = ShareState.RUNNING, piecesTotal = pieces, durationMs = record.durationMs) }
            val job = d.jobs.get(id) ?: return ShareRunResult.Gone
            box.route = d.route(job) ?: return pauseAsk(id, ShareFailure.ROUTE_NONE)
            // Asked after the route is built: a Forget since the run began may have left it on the step behind the server.
            if (job.piecesDone > 0 && PairedForgets.stale(forgetMark)) return pauseAsk(id, ShareFailure.ROUTE_FORGOTTEN)
            return transcribe(job, record, box)
        } catch (cancelled: CancellationException) {
            // Cancelled by the user: the job goes. Cancelled by the service ending: the job waits for the user's tap, and nothing else is written.
            withContext(NonCancellable) {
                if (d.cancelRequested(id)) { cancelledJob(id) } else if (d.jobs.get(id)?.state?.finished == false) pauseAsk(id, if (d.abandoned()) ShareFailure.SERVICE_TIMEOUT else "")
            }
            throw cancelled
        } catch (e: Exception) {
            // Never leave a job RUNNING with the service gone: it waits for the user's tap, and a repeat of the same fault is then the user's to see.
            // The same endings as a cancellation: a user Cancel removes the job, a time limit says so, anything else is a fault.
            return withContext(NonCancellable) {
                if (d.cancelRequested(id)) { cancelledJob(id); ShareRunResult.Gone }
                else if (d.jobs.get(id)?.state?.finished == false) pauseAsk(id, if (d.abandoned()) ShareFailure.SERVICE_TIMEOUT else ShareFailure.ROUTE_ALL_FAILED)
                else ShareRunResult.PausedAsk
            }
        } finally {
            withContext(NonCancellable) { box.route?.close() }
        }
    }

    /**
     * The user cancelled. The job stays, as failed (so it is never run and its recording stays hidden), until the caller has deleted the recording:
     * only then is the job removed. A delete that fails leaves the job for Dismiss to try again.
     */
    private fun cancelledJob(id: String) {
        set(id) { it.copy(state = ShareState.FAILED, failure = ShareFailure.CANCELLED) }
        d.dropStaged(id)
    }

    private class RouteBox { var route: ShareRoute? = null }

    /**
     * The route as the settings say now. A connection edited, deleted or turned off, or a switch changed, while the job ran must not keep receiving audio
     * through the route that was built before. A changed fingerprint rebuilds the route; none that can be built pauses the job with ROUTE_NONE.
     * Returns null when the job paused.
     */
    private fun freshRoute(job: ShareJob, box: RouteBox): ShareRoute? {
        val current = d.currentFingerprint ?: return box.route
        val old = box.route ?: return null
        // The next step is not taken in a forgotten server's place: the old route says so for this piece, and the job waits for a tap.
        if (old.lostServer) return old
        val now = current(job)
        if (now != null && now == old.fingerprint) return old
        val rebuilt = if (now == null) null else d.route(job)
        // Asked again after both reads: a Forget in between has already changed the flow they read.
        if (old.lostServer) { rebuilt?.close(); return old }
        old.close()
        box.route = rebuilt
        return rebuilt
    }

    private suspend fun transcribe(start: ShareJob, record: VoiceRecording, box: RouteBox): ShareRunResult {
        val id = start.id
        // The history this job belongs to. A file from before the field existed takes the epoch seen now.
        val epoch = start.historyEpoch.takeIf { it != ShareJob.NO_EPOCH } ?: d.notes.epoch().also { seen -> set(id) { it.copy(historyEpoch = seen) } }
        val parts = mutableListOf<String>()      // the original text of every piece, in order; "" for a piece without speech
        val shown = mutableListOf<String>()      // the same pieces as the note reads them: the dictionary's spellings replaced
        var previous = ""
        // The note an earlier run left, if any. What it knows about the pieces it holds is carried into the next save.
        val existing = d.notes.entry(id)
        var recognitionMs = existing?.recognitionMs ?: 0L
        var language: String? = null
        var provider = existing?.provider?.takeIf { it.isNotBlank() } ?: start.provider
        var model = existing?.model.orEmpty()
        var phoneProduced = start.phoneProduced
        // The text the note holds, as this job last wrote it. Null before the first write. A note the user edited meanwhile is never overwritten.
        var written: String? = existing?.text
        var noteLocked = false

        /** Writes the note with every piece in [shown]; [count] is how many that is. False when history no longer allows it. */
        suspend fun writeNote(route: ShareRoute, count: Int): Boolean {
            val text = joined(shown)
            // A save that sends no piece has no steps of its own to list: the note keeps the ones it had.
            val steps = route.trace().ifEmpty { existing?.speechSteps.orEmpty() }
            val entry = noteEntry(d.jobs.get(id) ?: start, record, text, joined(parts), steps, recognitionMs, language, provider, model, count)
            when (d.notes.save(entry, written, epoch)) {
                TranscriptRepository.ProgressSave.SAVED -> written = text
                TranscriptRepository.ProgressSave.REFUSED -> return false
                TranscriptRepository.ProgressSave.CHANGED -> noteLocked = true
            }
            return true
        }

        // Pieces an earlier run cached: their text is kept, and they are not sent again.
        val resumeFrom = record.transcriptChunks
        for (index in 0 until resumeFrom) {
            val cached = d.recordings.text(id, index)
            parts += cached.original; shown += cached.text; previous = cached.original; language = language ?: cached.language
        }
        if (resumeFrom > 0 || existing != null) {
            if (!d.notes.valid(epoch)) return fail(id, ShareFailure.HISTORY_OFF)
            // The note is this job's when it reads as the job wrote it: the first pieces, as many as the note itself says it was written with. Any other
            // text is the user's, also a text that equals fewer pieces. A note that is gone although the pieces counted in [ShareJob.piecesDone] had
            // words was deleted. Both are left alone.
            val ours = if (existing == null) joined(parts.take(start.piecesDone.coerceAtMost(resumeFrom))).isBlank()
                else existing.segmentCount in 0..resumeFrom && (existing.text == joined(shown.take(existing.segmentCount)) || existing.text == joinedLines(shown.take(existing.segmentCount)))
            if (!ours) noteLocked = true
            // The note is caught up here, before anything else: with every piece cached there is no later save.
            else if (joined(parts).isNotBlank() && written != joined(shown)) {
                val route = box.route ?: return pauseAsk(id, ShareFailure.ROUTE_NONE)
                if (!writeNote(route, resumeFrom)) return fail(id, ShareFailure.HISTORY_OFF)
            }
            set(id) { it.copy(piecesDone = resumeFrom) }
        }
        for ((index, pcm) in d.recordings.speechChunks(record).withIndex()) {
            currentCoroutineContext().ensureActive()
            if (index < resumeFrom) continue
            // Clear history or turning history off ends the job before any more audio is sent.
            if (!d.notes.valid(epoch)) return fail(id, ShareFailure.HISTORY_OFF)
            val route = freshRoute(d.jobs.get(id) ?: start, box) ?: return pauseAsk(id, ShareFailure.ROUTE_NONE)
            val startedAt = d.clock()
            val result = pieceFor(id, box, route, pcm, index) ?: return pauseAsk(id, ShareFailure.SERVICE_TIMEOUT)
            recognitionMs += (d.clock() - startedAt).coerceAtLeast(0)
            var spoken = ""
            when (result) {
                is PieceResult.Text -> {
                    // Engines invent tags like [Music] for pieces without speech: a tag only piece is empty.
                    spoken = if (NonSpeechTags.isOnlyTags(result.text)) "" else result.text
                    d.stepWorked(result.provider)
                    provider = result.provider; model = result.model; language = language ?: result.language; phoneProduced = phoneProduced || result.onPhone
                    // The switch is written into the job, so the notification can say who stopped answering and who took over.
                    result.switched?.let { (from, _) -> set(id) { it.copy(switchedFrom = from) } }
                }
                PieceResult.Empty -> {}
                is PieceResult.Failed -> {
                    // The server was forgotten, or no step may take the piece: the file waits with what it holds.
                    val waits = result.code == ShareFailure.ROUTE_NONE || result.code == ShareFailure.ROUTE_FORGOTTEN
                    if (!waits) runCatching { d.stepsFailed((box.route ?: route).trace().filter { it.outcome == SpeechStepRow.FAILED }) }
                    return if (waits) pauseAsk(id, result.code) else fail(id, result.code)
                }
                PieceResult.Paused, PieceResult.Waiting -> error("handled in pieceFor")
            }
            // The route that answered: a wait for the server may have replaced the one this piece began with.
            val used = box.route ?: return pauseAsk(id, ShareFailure.ROUTE_NONE)
            val deduplicated = if (spoken.isBlank()) "" else removeSpeechOverlap(previous, spoken)
            previous = spoken
            val job = currentCoroutineContext()
            val corrected = used.correct(deduplicated) { job.ensureActive() }
            // Kept before the piece is cached: a later run does not send the piece again, so it could not learn these again.
            set(id) { it.copy(provider = provider, phoneProduced = phoneProduced, state = ShareState.RUNNING) }
            d.recordings.text(id, index, StudioText(deduplicated, language = language).corrected(corrected))
            parts += deduplicated; shown += corrected
            if (!noteLocked && joined(parts).isNotBlank() && !writeNote(used, index + 1)) return fail(id, ShareFailure.HISTORY_OFF)
            // Counted only after the note has the piece, so a run that stops in between brings the note up to date next time.
            set(id) { it.copy(piecesDone = index + 1) }
        }
        box.route?.releasePhone()
        if (joined(parts).isBlank()) return fail(id, ShareFailure.NO_SPEECH)
        // A kill between the commit and the first piece can leave the staged bytes behind; every terminal state gives them back.
        d.dropStaged(id)
        d.recordings.modify(id) { it.copy(status = "complete") }
        // DONE is written last: a run that stops before it is picked up again.
        set(id) { it.copy(state = ShareState.DONE, failure = "", piecesDone = it.piecesTotal) }
        return ShareRunResult.Done
    }

    /**
     * One piece through the route: waits out a dictation first, waits for the server when no route can take the piece yet, and gives the piece's audio
     * back to zeros however it ends. Null means Android ended the service's time while waiting. A route that answers [PieceResult.Paused] is asked again
     * at the same piece once the take has ended. After a wait for the server the route is taken from the settings again: the server may have been
     * forgotten or changed meanwhile.
     */
    private suspend fun pieceFor(id: String, box: RouteBox, first: ShareRoute, pcm: ByteArray, index: Int): PieceResult? {
        var route = first
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                awaitTakeEnd(id, route)
                if (d.abandoned()) return null
                when (val result = route.piece(pcm, index)) {
                    PieceResult.Paused -> d.sleep(IDLE_POLL_MS)
                    PieceResult.Waiting -> {
                        route.releasePhone()
                        set(id) { it.copy(state = ShareState.WAITING_FOR_SERVER) }
                        d.waitForServer()
                        set(id) { it.copy(state = ShareState.RUNNING) }
                        route = freshRoute(d.jobs.get(id) ?: return null, box) ?: return PieceResult.Failed(ShareFailure.ROUTE_NONE)
                    }
                    else -> return result
                }
            }
        } finally { pcm.fill(0) }
    }

    private fun joined(parts: List<String>) = joinSpoken(parts, MAX_TEXT)

    /** How [joined] wrote a note before parts became one running text. A job paused across that change still knows its note. */
    private fun joinedLines(parts: List<String>) = parts.filter { it.isNotBlank() }.joinToString("\n").take(MAX_TEXT)

    /** While a take is recording or processing: the phone model goes back, nothing is sent, and the job waits. It resumes at this same piece. */
    private suspend fun awaitTakeEnd(id: String, route: ShareRoute) {
        if (!d.gate.takeActive()) return
        route.releasePhone()
        set(id) { it.copy(state = ShareState.PAUSED_FOR_DICTATION) }
        while (d.gate.takeActive()) {
            d.sleep(IDLE_POLL_MS)
            currentCoroutineContext().ensureActive()
        }
        set(id) { it.copy(state = ShareState.RUNNING) }
    }

    /** The note as it reads after piece N. The "own voice" rules are applied here: fixed title, polishing off, no snippets, no voice commands. */
    private fun noteEntry(
        job: ShareJob, record: VoiceRecording, text: String, original: String, steps: List<SpeechStepRow>, recognitionMs: Long, language: String?, provider: String, model: String, pieces: Int,
    ): TranscriptEntry = TranscriptEntry(
        id = job.noteId, createdAt = job.createdAt, text = text, original = original,
        title = d.noteTitle(record.durationMs),
        durationMs = record.durationMs, model = model, provider = provider,
        source = if (job.destination == ShareDestination.NO_CLOUD) TranscriptSource.SHARED_LOCAL else TranscriptSource.SHARED,
        // "phone" once this phone wrote at least one piece: the note then offers a better transcript from the paired server (Q9).
        speechMode = if (job.phoneProduced) "phone" else "remote",
        recognitionMs = recognitionMs.coerceIn(0, MAX_RECOGNITION_MS), requestedLanguage = job.language.takeIf { it.isNotBlank() }, reportedLanguage = language,
        recordingId = job.recordingId, segmentCount = pieces, cleanupOutcome = "none", snippetsUsed = 0,
        speechSteps = steps, usageRunId = null,
    )

    companion object {
        /** One piece is 30 seconds of 16 kHz audio. */
        const val PIECE_FRAMES = 16_000L * 30
        const val IDLE_POLL_MS = 500L
        private const val MAX_TEXT = 100_000
        /** What a backup accepts for a note's recognition time: one slow 40 minute run on the phone must not fail every later backup. */
        internal const val MAX_RECOGNITION_MS = 3_600_000L
    }
}

/** The real pieces: the Keystore backed stores, the real decoder in the `:import` process, and the real routes. */
internal object ShareImportDeps {
    fun create(c: Context, abandoned: () -> Boolean, cancelRequested: (String) -> Boolean): ShareDeps {
        val app = c.applicationContext
        // An http server is not asked for its health: "cannot tell", so a wait is a fixed one and the request itself finds out.
        val gate = RealShareGate(probe = { if (UnattendedSync.pairedNeedsTap(app)) null else LabelRoute.capture(app)?.let { LabelsClient(it).available() } })
        val recordings = VoiceRecordingStore.get(app)
        val staging = ImportStaging.android(app)
        val client = ImportDecodeClient(ServiceImportDecodeConnector(app))
        return ShareDeps(
            jobs = ShareJobs.get(app), recordings = recordings,
            decoder = RealShareDecoder(ShareJobs.get(app), recordings, staging, client),
            route = { job -> ShareRoutes.create(app, job, gate) }, currentFingerprint = { job -> ShareRoutes.fingerprint(app, job) },
            notes = RepositoryShareNotes(TranscriptRepository.get(app)), gate = gate,
            noteTitle = { ms -> ShareTitles.title(app, ms) },
            dropStaged = { id -> runCatching { staging.delete(id) } },
            waitForServer = { NetworkChange.awaitOrTimeout(app, WAIT_MS) },
            onChange = { ShareImportRuntime.changed(app, it) },
            stepsFailed = ShareStepFailures::record, stepWorked = ShareStepFailures::clear,
            abandoned = abandoned, cancelRequested = cancelRequested,
        )
    }

    /** The longest the job waits for the paired server before it asks again. */
    const val WAIT_MS = 15L * 60 * 1000
}

/** The real [ShareDecoder]: the staged file goes through [ImportDecodeClient] into [ImportRecordingStaging], which commits it in one move. */
internal class RealShareDecoder(
    private val jobs: ShareJobs, private val recordings: VoiceRecordingStore, private val staging: ImportStaging, private val client: ImportDecodeClient,
) : ShareDecoder {
    override fun decode(job: ShareJob, cancelled: () -> Boolean): DecodeResult {
        if (!staging.exists(job.id)) return DecodeResult.Failed
        val target = try { ImportRecordingStaging(recordings, job.id) } catch (_: Exception) { return DecodeResult.Failed }
        try {
            val result = client.decode(job.id, target, cancelled)
            if (result is DecodeResult.Ok) {
                // The commit moves the whole recording into the library in one rename; a failure here leaves nothing behind.
                try {
                    // Written before the commit: once the recording exists no run decodes again, so "only the first 40 minutes" would be lost.
                    jobs.update(job.id) { it.copy(cutAt40 = result.cutAt40, durationMs = result.durationMs) }
                    target.commit()
                } catch (_: Exception) { return DecodeResult.Failed }
            }
            return result
        } finally { target.close() }
    }
}

/** Builds the real route for a job from the settings as they are now. */
internal object ShareRoutes {
    private class NoCloudParts(val server: RouteStep?, val phone: PhoneSide?, val fingerprint: String)

    private fun noCloudParts(c: Context, language: String?): NoCloudParts {
        val since = PairedForgets.mark()
        val server = runCatching {
            val connection = Connections.get(c, PAIRED_SERVER_ID) ?: return@runCatching null
            SpeechFlows.routeStepWith(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "share-server"), connection, SecureKeyStorage.profileApiKey(c, connection.id)).also { it.since = since }
        }.getOrNull()
        val phone = runCatching {
            val step = SpeechFlows.routeStep(c, FlowStep(PHONE_TARGET, addedAt = 0, id = "share-phone", language = language ?: "auto"), emptyList(), language)
            if (step.engine is NoLanguageModelEngine) null else PhoneSide(step) { PhoneEngine.openSession(c, step.model, language.orEmpty()) }
        }.getOrNull()
        val fingerprint = FlowFingerprint.ofSteps(listOfNotNull(server, phone?.step), FlowFingerprint.salt(c.appPrefs()))
        return NoCloudParts(server, phone, fingerprint)
    }

    /** Where the audio of [job] would go if its route were built now, or null when no route can be built. Compared with [ShareRoute.fingerprint] before every piece. */
    fun fingerprint(c: Context, job: ShareJob): String? {
        val language = job.language.takeIf { it.isNotBlank() }
        return when (job.destination) {
            ShareDestination.FLOW -> runCatching { StudioRoute.capture(c, language).fingerprint }.getOrNull()
            ShareDestination.NO_CLOUD -> noCloudParts(c, language).let { if (it.server == null && it.phone == null) null else it.fingerprint }
        }
    }

    fun create(c: Context, job: ShareJob, gate: ShareGate): ShareRoute? {
        val language = job.language.takeIf { it.isNotBlank() }
        val executor = FlowExecutor(UsageSinks.sink(c), UsageSinks.prices(c))
        return when (job.destination) {
            ShareDestination.FLOW -> runCatching {
                val captured = StudioRoute.capture(c, language)
                StickyFlowRoute(
                    captured, gate, executor, fingerprint = captured.fingerprint, openPhone = { model, lang -> PhoneEngine.openSession(c, model, lang) },
                    cloudAllowedNow = { SpeakerFlows.cloudAllowed(c) },
                )
            }.getOrNull()
            ShareDestination.NO_CLOUD -> {
                val parts = noCloudParts(c, language)
                NoCloudRoute(parts.server, parts.phone, language?.let { setOf(it) } ?: emptySet(), Dictionary.load(c.appPrefs()), gate, executor, fingerprint = parts.fingerprint)
            }
        }
    }
}
