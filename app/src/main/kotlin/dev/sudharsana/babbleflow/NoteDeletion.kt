package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import androidx.work.WorkManager

/** Why a delete did not run. Nothing was deleted when one of these comes back. */
enum class DeleteRefusal {
    /** The take is recording or transcribing, or its audio is still being saved. */
    Busy,
    /** The user asked to delete the server copy, but the paired server is missing or is a different one. */
    ServerNotPaired,
    /** Delete all only: a shared file is being worked on. */
    SharedFile,
    /** A take without words was about to be deleted, but a note now names its audio (or a note that cannot be read might). Nothing was deleted. */
    InUse,
}

/** The shared file jobs a delete takes with it: their list and the way to delete their staged bytes. */
internal class ShareCleanup(val jobs: ShareJobs, val dropStaged: (String) -> Unit) {
    companion object {
        fun get(c: Context) = ShareCleanup(ShareJobs.get(c)) { runCatching { ImportStaging.android(c).delete(it) } }
    }
}

/**
 * The one delete path for notes, meetings and audio. Screens call it and no store calls it, so every store is reached directly and
 * a process that never opened the meeting store cannot skip a step.
 *
 * Every function returns null when it deleted, or the [DeleteRefusal] that stopped it. A failure inside a store throws.
 */
object NoteDeletion {
    /** What the delete dialog needs to know about a note's audio: its manifest (null when none) and whether another note names the same audio. */
    class Facts(val record: VoiceRecording?, val shared: Boolean, val offerServer: Boolean = false, val unchecked: Boolean = false)

    /**
     * Whether the dialog offers "Also delete from my server". A manifest that names a server is offered unless a different server is paired
     * (with none paired it is still offered, so the pair first message can show). A manifest with no server yet is offered when a server is
     * paired and sync is on: a first upload may be under way. A copy that is not there is harmless: the queue counts that as done when the server answers 410, or 404 and says it has the recording library.
     */
    internal fun offerServer(record: VoiceRecording?, pairedEndpoint: String?, syncOn: Boolean): Boolean = when {
        record == null -> false
        record.serverUrl.isNotBlank() -> pairedEndpoint == null || record.serverUrl == pairedEndpoint
        else -> pairedEndpoint != null && syncOn
    }

    /** Whether a take with this recording id is running now, judged from the studio state. */
    private fun studioBusyFor(studio: StudioState?, ids: Set<String>): Boolean =
        studio != null && studio.phase in ACTIVE_PHASES && (studio.sessionId in ids || studio.entryId in ids)

    /**
     * Whether a recording is being written now. A manifest left `recording` by a killed app counts only while the studio is active or
     * names this recording as its live session, the same rule as `staleReconciled` in the Library.
     */
    internal fun recordingBusy(record: VoiceRecording, studio: StudioState?): Boolean =
        record.status in BUSY_STATES && studio != null && (studio.phase in ACTIVE_PHASES || studio.sessionId == record.id)

    /** Reads, off the main thread, what the delete dialog shows for [noteId]. */
    suspend fun facts(c: Context, noteId: String, repo: TranscriptRepository = TranscriptRepository.get(c)): Facts = withContext(Dispatchers.IO) {
        val paired = runCatching { PairedServer.capture(c).first.endpoint().removeSuffix("/audio/transcriptions") }.getOrNull()
        facts(repo, VoiceRecordingStore.get(c), noteId, paired, c.appPrefs().getBoolean("voice_server_sync", true))
    }

    internal suspend fun facts(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, noteId: String, pairedEndpoint: String? = null, syncOn: Boolean = true,
    ): Facts = withContext(Dispatchers.IO) {
        val recordingId = repo.entry(noteId)?.recordingId?.takeIf { it.isNotBlank() && ID.matches(it) }
            ?: return@withContext Facts(null, false)
        val record = recordingId.takeIf { recordings.exists(it) }?.let { runCatching { recordings.get(it) }.getOrNull() }
        val sharing = sharing(repo, recordingId, noteId)
        Facts(record, sharing.known, offerServer(record, pairedEndpoint, syncOn), sharing.unchecked)
    }

    /**
     * Why audio may be shared. [known]: a readable note names it. [unchecked]: no readable note does, but a note that could not be read might
     * (see [TranscriptStore.usersIn]), so the audio is kept, because deleting audio that another note plays cannot be undone and keeping it can.
     */
    private class Sharing(val known: Boolean, val unchecked: Boolean) { val keep get() = known || unchecked }

    private suspend fun sharing(repo: TranscriptRepository, recordingId: String, noteId: String): Sharing {
        val users = repo.audioUsers(recordingId)
        val known = users.ids.any { it != noteId }
        return Sharing(known, !known && users.unreadable > 0)
    }

    /** A running "Find who spoke" pass for this note (or any note when [noteId] is null) would save it again after a delete. */
    private fun passBusy(pass: PassUi, noteId: String?): Boolean = pass.running && (noteId == null || pass.noteId == noteId)

    /** Cancels the charging reminder queued for [noteId] and clears the pending open when it names this note. Reads no meeting data. */
    internal fun forgetPassReminder(c: Context, noteId: String) {
        runCatching { WorkManager.getInstance(c.applicationContext).cancelUniqueWork(MeetingPassWorker.uniqueName(noteId)) }
        val charging = runCatching { c.appPrefs().getString(MeetingPassWorker.PENDING_PREF, null) }.getOrNull()
        runCatching { c.appPrefs().let { p -> if (p.getString(MeetingPassWorker.PENDING_PREF, null) == noteId) p.edit().remove(MeetingPassWorker.PENDING_PREF).commit() } }
        StaleNotices.forget(c, noteId, charging)
    }


    /**
     * Deletes one note: its words, versions, labels, meeting record, audio and unfinished shared file. The server copy goes only when [alsoServer] is true, the
     * recording names a server and no other note uses the audio. Runs on the IO dispatcher.
     *
     * Order: refuse when busy, queue the server delete, which also schedules the sync worker (nothing is deleted if that throws), delete the audio, then the meeting record, then
     * the note last. If the app dies part way the note is still on screen, so the user can delete it again.
     */
    suspend fun delete(
        c: Context, noteId: String, alsoServer: Boolean, studio: StudioState? = RecordingRuntime.peek()?.state?.value,
        repo: TranscriptRepository = TranscriptRepository.get(c),
    ): DeleteRefusal? =
        // As Delete all: a screen that is recreated does not stop it half way.
        withContext(NonCancellable) {
            delete(
                repo, VoiceRecordingStore.get(c), MeetingRuntime.get(c), noteId, alsoServer, studio,
                enqueue = { VoiceDeletionQueue.enqueue(c, it) },
                pass = MeetingPassRuntime.state.value, forgetReminder = { forgetPassReminder(c, it) }, forgetOrigin = { ShareJobs.get(c).forgetOrigin(it) },
                shares = ShareCleanup.get(c),
            ).also { if (it == null) forgetContinueNotice(c) }
        }

    /** The "Tap to continue" notice goes once every shared file is finished: one that is queued with no service still needs that tap. */
    private fun forgetContinueNotice(c: Context) {
        runCatching { if (ShareJobs.get(c).all().all { it.state.finished }) ShareImportService.cancelContinueNotice(c) }
    }

    /**
     * Whether the origin of a shared recording may go with its delete. Only when no copy can come back: the recording was never synced to a server, or the
     * user also deleted the server copy. A copy that stays on the server can be restored with no note, and its origin is what keeps it someone else's voice.
     * A recording that cannot be read is not known to be unsynced, so its origin stays.
     */
    internal fun canForgetOrigin(record: VoiceRecording?, alsoServer: Boolean, mayBeOnServer: Boolean = false): Boolean =
        record != null && (alsoServer || (record.serverUrl.isBlank() && record.syncedChunks == 0 && !mayBeOnServer))

    internal suspend fun delete(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, meetings: MeetingStore, noteId: String, alsoServer: Boolean, studio: StudioState?,
        enqueue: (VoiceRecording) -> Unit, afterAudio: () -> Unit = {}, pass: PassUi = PassUi(), forgetReminder: (String) -> Unit = {},
        live: (String) -> Boolean = LiveWork::isLiveOutsideTake, forgetOrigin: (String) -> Unit = {}, shares: ShareCleanup? = null,
    ): DeleteRefusal? = withContext(Dispatchers.IO) {
        if (passBusy(pass, noteId)) return@withContext DeleteRefusal.Busy
        val recordingId = repo.entry(noteId)?.recordingId?.takeIf { it.isNotBlank() && ID.matches(it) }
        // A job other than a take (a speaker pass, a share import) is using this note or its audio: deleting under it would be saved again or lose its input.
        if (live(noteId) || (recordingId != null && live(recordingId))) return@withContext DeleteRefusal.Busy
        // Read fresh now, not at the time the dialog opened: a first upload may have started since.
        val record = recordingId?.takeIf { recordings.exists(it) }?.let { runCatching { recordings.get(it) }.getOrNull() }
        if (studioBusyFor(studio, setOfNotNull(noteId, recordingId)) || (record != null && recordingBusy(record, studio))) return@withContext DeleteRefusal.Busy
        // An unfinished shared file of this note would write the note and its audio again on Continue. It is held back first, as a cancelled job no
        // runner takes, under the job list's lock: a runner registers as live before it reads its job, so it is either seen here or finds it held.
        var held: ShareJob? = null
        if (shares != null) synchronized(shares.jobs) {
            val job = shares.jobs.get(noteId)?.takeIf { it.state != ShareState.DONE } ?: return@synchronized
            if (live(noteId)) return@withContext DeleteRefusal.Busy
            held = job
            shares.jobs.update(noteId) { it.copy(state = ShareState.FAILED, failure = ShareFailure.CANCELLED) }
        }
        var deleted = false
        try {
            // Audio that another note still names stays, and so does its server copy: the other note still plays it.
            val shared = recordingId != null && sharing(repo, recordingId, noteId).keep
            // The server delete and the audio delete run together, under the recheck, so the server copy goes only when the phone copy really goes.
            // A refusal here happens before the note, its meeting record or its reminder is touched, so the note stays and can be deleted again.
            // If the recheck keeps the audio (a note named it in the meantime) the note is still deleted and the audio stays as a take row without words, as it does for shared audio.
            if (recordingId != null && !shared) {
                try {
                    repo.deleteAudioIfUnshared(recordingId, noteId) {
                        // Read again here: an upload that began after the first read has marked the record as the server's by now.
                        val current = runCatching { recordings.get(recordingId) }.getOrNull()
                        val mayBeOnServer = ServerCopyMarks.has(recordings, recordingId)
                        if ((current ?: record) != null && alsoServer) enqueue((current ?: record)!!)
                        if (recordings.exists(recordingId)) recordings.delete(recordingId)
                        // Also with no audio here: a restore under way must not bring it in.
                        recordings.noteDeleted(recordingId)
                        // The audio is deleted for good (and its server copy queued): only now does its shared origin go. A record that cannot be read again keeps it.
                        if (canForgetOrigin(current, alsoServer, mayBeOnServer)) forgetOrigin(recordingId)
                    }
                } catch (e: NotPairedException) { return@withContext DeleteRefusal.ServerNotPaired }
            }
            // After the server step: a refusal there deletes nothing, so the reminder must stay.
            forgetReminder(noteId)
            afterAudio()
            meetings.delete(noteId)
            held?.let { job -> shares?.let { it.jobs.remove(job.id); it.dropStaged(job.id) } }
            repo.delete(noteId)
            deleted = true
            null
        } finally {
            // A delete that was refused or failed leaves the file as it was. One that could run by itself waits for the person's tap instead.
            val job = held
            if (!deleted && job != null) runCatching {
                shares?.jobs?.update(job.id) { if (job.state.runnable) job.copy(state = ShareState.PAUSED_ASK) else job }
            }
        }
    }

    /** What the delete dialog needs for a take that has audio and no note: its manifest, never shared, and whether to offer the server copy. */
    suspend fun takeFacts(c: Context, recordingId: String): Facts = withContext(Dispatchers.IO) {
        val paired = runCatching { PairedServer.capture(c).first.endpoint().removeSuffix("/audio/transcriptions") }.getOrNull()
        val record = recordingId.takeIf { ID.matches(it) && VoiceRecordingStore.get(c).exists(it) }?.let { runCatching { VoiceRecordingStore.get(c).get(it) }.getOrNull() }
        Facts(record, false, offerServer(record, paired, c.appPrefs().getBoolean("voice_server_sync", true)))
    }

    /**
     * Deletes a take that has audio and no note (a row of the Notes list without words): its audio and its meeting record. The server copy
     * goes only when [alsoServer] is true. Refuses while the take is recording or transcribing. Runs on the IO dispatcher.
     */
    suspend fun deleteTake(
        c: Context, recordingId: String, alsoServer: Boolean, studio: StudioState? = RecordingRuntime.peek()?.state?.value,
        repo: TranscriptRepository = TranscriptRepository.get(c),
    ): DeleteRefusal? =
        deleteTake(
            repo, VoiceRecordingStore.get(c), MeetingRuntime.get(c), recordingId, alsoServer, studio,
            enqueue = { VoiceDeletionQueue.enqueue(c, it) }, pass = MeetingPassRuntime.state.value, forgetReminder = { forgetPassReminder(c, it) },
            forgetOrigin = { ShareJobs.get(c).forgetOrigin(it) },
        )

    internal suspend fun deleteTake(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, meetings: MeetingStore, recordingId: String, alsoServer: Boolean, studio: StudioState?,
        enqueue: (VoiceRecording) -> Unit, pass: PassUi = PassUi(), forgetReminder: (String) -> Unit = {},
        live: (String) -> Boolean = LiveWork::isLiveOutsideTake, forgetOrigin: (String) -> Unit = {},
    ): DeleteRefusal? = withContext(Dispatchers.IO) {
        if (!ID.matches(recordingId)) return@withContext null
        if (passBusy(pass, recordingId) || live(recordingId)) return@withContext DeleteRefusal.Busy
        val record = recordingId.takeIf { recordings.exists(it) }?.let { runCatching { recordings.get(it) }.getOrNull() }
        if (studioBusyFor(studio, setOf(recordingId)) || (record != null && recordingBusy(record, studio))) return@withContext DeleteRefusal.Busy
        // A note may have been saved for this audio since the row was drawn. Deleting the audio under it cannot be undone, so it stays.
        val users = repo.audioUsers(recordingId)
        if (users.ids.isNotEmpty() || users.unreadable > 0) return@withContext DeleteRefusal.InUse
        // Repeated under the repository lock right before the delete. No note owns this audio, so the note id is one that matches nothing and any note naming it keeps it.
        val deleted = try {
            repo.deleteAudioIfUnshared(recordingId, "") {
                val current = runCatching { recordings.get(recordingId) }.getOrNull()
                val mayBeOnServer = ServerCopyMarks.has(recordings, recordingId)
                if ((current ?: record) != null && alsoServer) enqueue((current ?: record)!!)
                if (recordings.exists(recordingId)) recordings.delete(recordingId)
                if (canForgetOrigin(current, alsoServer, mayBeOnServer)) forgetOrigin(recordingId)
            }
        } catch (e: NotPairedException) { return@withContext DeleteRefusal.ServerNotPaired }
        // Kept by a note that appeared since the check: the take stays in the list and the user is told it is in use.
        if (!deleted) return@withContext DeleteRefusal.InUse
        forgetReminder(recordingId)
        meetings.delete(recordingId)
        null
    }

    /**
     * Deletes every note, every meeting record, every recording in `voice-library`, the speech made with a personal voice with its text, and every
     * shared file that is not done. Refuses while any take
     * is recording or transcribing, or a shared file is being worked on. A caller that is cancelled does not stop it.
     * Copies on the user's server are not touched. The caller asks about Google backups afterwards. Runs on the IO dispatcher.
     */
    suspend fun deleteAll(
        c: Context, studio: () -> StudioState? = { RecordingRuntime.peek()?.state?.value }, repo: TranscriptRepository = TranscriptRepository.get(c),
    ): DeleteRefusal? =
        // A screen that is recreated (rotation, dark mode) does not stop it, so the notes are not left behind with their audio gone. A process that
        // Android ends still stops it part way: the unfinished shared files go first, so Continue can not bring anything back after that.
        withContext(NonCancellable) {
            deleteAll(
                repo, VoiceRecordingStore.get(c), MeetingRuntime.get(c), { MeetingPassRuntime.state.value }, { forgetPassReminder(c, it) }, studio = studio,
                forgetOrigins = { ShareJobs.get(c).forgetOrigins(it, keepJobs = true) }, shares = ShareCleanup.get(c), speech = { clearMadeSpeech(c) },
            ).also { if (it == null) { StaleNotices.forgetAll(c); forgetContinueNotice(c) } }
        }

    internal suspend fun deleteAll(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, meetings: MeetingStore,
        pass: () -> PassUi = { PassUi() }, forgetReminder: (String) -> Unit = {}, live: (String) -> Boolean = LiveWork::isLiveOutsideTake,
        forgetOrigins: (Collection<String>) -> Unit = {}, shares: ShareCleanup? = null,
        sharing: () -> Boolean = { LiveWork.jobs.value.any { it.kind == LiveKind.SHARE_IMPORT } }, speech: () -> Unit = {}, studio: () -> StudioState?,
    ): DeleteRefusal? =
        withContext(Dispatchers.IO) {
            if (passBusy(pass(), null)) return@withContext DeleteRefusal.Busy
            // The studio check, the status scan and the wipe share the lock create() takes, so a take cannot start in between.
            // A folder whose manifest cannot be read is not busy, and clearAll needs no decryption.
            // Ids come from the plain column: reading the notes would decrypt them, and one unreadable note must not block Delete all.
            val ids = repo.ids() + recordings.readableEntries().map { it.id }
            // Read before the wipe: only a recording that was never synced loses its origin. A synced one can come back from the server with no note.
            var forgettable: Set<String> = emptySet()
            // The job list's lock too: a shared file that starts now is either seen as live here or finds its job gone.
            val refusal = synchronized(recordings) {
                // The job list is locked only until the unfinished files are gone, not during the audio wipe: the screen thread reads that list.
                // A runner registers as live before it reads its job, so it is either seen here or finds its job gone, and Continue finds none.
                val refused = synchronized(shares?.jobs ?: recordings) {
                    val state = studio()
                    if ((state != null && state.phase in ACTIVE_PHASES) || recordings.readableEntries().any { recordingBusy(it, state) }) DeleteRefusal.Busy
                    else if (shares != null && sharing()) DeleteRefusal.SharedFile
                    else if (ids.any(live)) DeleteRefusal.Busy
                    else {
                        val unfinished = shares?.jobs?.all().orEmpty().filter { it.state != ShareState.DONE }
                        // A file that never reached decoding never had a recording, so no copy of it can come back.
                        val neverDecoded = unfinished.filter { it.piecesTotal == 0 && it.durationMs == 0L && !recordings.exists(it.id) }.map { it.id }
                        forgettable = recordings.readableEntries().filter { canForgetOrigin(it, false, ServerCopyMarks.has(recordings, it.id)) }.map { it.id }.toSet() + neverDecoded
                        // Speech goes before anything else: if a file of it stays, everything else is still there and "could not clear" is true.
                        speech()
                        unfinished.forEach { shares?.jobs?.remove(it.id); shares?.dropStaged(it.id) }
                        null
                    }
                }
                if (refused == null) recordings.clearAll()
                refused
            }
            // Nothing refuses from here on: audio and jobs are gone, so the rest goes too.
            if (refusal != null) return@withContext refusal
            ids.forEach(forgetReminder)
            forgetOrigins(forgettable)
            meetings.wipe()
            repo.clear()
            null
        }

    /**
     * Speech made with a personal voice, the text sent to be spoken, and the copies made to share it. Throws when a file of the first two stays.
     * A shared copy that will not go is left for the start sweep of the cache. Jobs on the user's server are not touched.
     */
    internal fun clearMadeSpeech(c: Context) {
        listOf("voice-jobs", "generated-speech").flatMap { File(c.noBackupFilesDir, it).listFiles().orEmpty().asList() }
            .forEach { check(it.deleteRecursively()) }
        File(c.cacheDir, "voice-exports").listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    /** Device only preference: the leftover recording ids the user chose to keep. Never part of a backup (see BackupArchive.settings, which names its keys). */
    internal const val KEPT_PREF = "leftover_audio_kept"

    /**
     * Recordings with no note, made before this version first started: finished (`complete`, so a note once existed) and named by no note.
     * Never listed: a recording that is `saved` or still being written (a take the user wants), one a readable note names, anything while any
     * note cannot be read (it might name any recording), one that has a meeting row, newer ones (see [eligibleBefore]), and anything at all
     * while a take runs or while Save notes in history is off (then a finished take has no note by design).
     * Decrypts, so it runs on the IO dispatcher.
     */
    suspend fun leftovers(c: Context, studio: StudioState? = RecordingRuntime.peek()?.state?.value, repo: TranscriptRepository = TranscriptRepository.get(c)): List<String> =
        if (studio != null && studio.phase in ACTIVE_PHASES) emptyList()
        else withContext(Dispatchers.IO) {
            // Takes history no longer allows that could not be deleted yet ([DiscardedTakes]) are listed whatever the setting says.
            val recordings = VoiceRecordingStore.get(c)
            val discarded = DiscardedTakes.pending(recordings)
            if (!c.appPrefs().getBoolean("save_history", true)) discarded
            else discarded + leftovers(repo, recordings, studio, eligibleBefore(c)) { MeetingRuntime.get(c).hasMeetingRow(it) }
        }

    /** Device only preference: when this version first started, in epoch milliseconds. Set once, never moved, never backed up. */
    internal const val CUTOFF_PREF = "leftovers_cutoff"
    /** Device only preference: the newest recording time seen at that first start. Set once, never backed up. Guards against a clock set forward. */
    internal const val NEWEST_PREF = "leftovers_newest"

    /** Records the first start of this version. Does nothing when already set, so the cutoff never moves. Call at app start. */
    fun stampCutoff(c: Context, now: Long = System.currentTimeMillis()) {
        val prefs = c.appPrefs()
        if (!prefs.contains(CUTOFF_PREF)) prefs.edit().putLong(CUTOFF_PREF, now).commit()
    }

    /**
     * Stores the newest recording time that exists now, once (0 when there is none, so nothing can ever be eligible). Counts only a finished
     * recording made before the cutoff: a take that is recording or transcribing, or started after the cutoff, must not weaken the guard.
     * Lists the folders without the store lock, then reads one manifest at a time, so a take started during the first seconds of the first launch
     * is never held up behind decrypting every manifest. An unreadable manifest is skipped. Call it off the main thread.
     * [afterEach] is a test seam, called after each manifest is read, outside the lock.
     */
    fun stampNewest(c: Context, recordings: VoiceRecordingStore = VoiceRecordingStore.get(c), afterEach: (String) -> Unit = {}) {
        val prefs = c.appPrefs()
        if (prefs.contains(NEWEST_PREF)) return
        val before = cutoff(c)
        var newest = 0L
        for (id in recordings.ids()) {
            val record = runCatching { recordings.get(id) }.getOrNull()
            afterEach(id)
            if (record == null || record.status in setOf("recording", "transcribing") || record.createdAt >= before) continue
            if (record.createdAt > newest) newest = record.createdAt
        }
        prefs.edit().putLong(NEWEST_PREF, newest).commit()
    }

    /** The cutoff, or [Long.MIN_VALUE] when it was never stamped, which makes no recording eligible. */
    internal fun cutoff(c: Context): Long = c.appPrefs().getLong(CUTOFF_PREF, Long.MIN_VALUE)

    /**
     * Only a recording with `createdAt` below this can be offered: the smaller of the first start time and one past the newest recording that
     * existed then. Missing either stamp, or no recording at stamp time, makes nothing eligible. Since the delete cascade, a newer recording
     * without a note is a take the user kept (for example with history off).
     */
    internal fun eligibleBefore(c: Context): Long {
        val prefs = c.appPrefs()
        if (!prefs.contains(CUTOFF_PREF) || !prefs.contains(NEWEST_PREF)) return Long.MIN_VALUE
        return minOf(prefs.getLong(CUTOFF_PREF, Long.MIN_VALUE), prefs.getLong(NEWEST_PREF, 0L) + 1)
    }

    internal suspend fun leftovers(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, studio: StudioState?, cutoff: Long = Long.MAX_VALUE, hasMeeting: (String) -> Boolean = { false },
    ): List<String> = withContext(Dispatchers.IO) {
        if (studio != null && studio.phase in ACTIVE_PHASES) return@withContext emptyList()
        val index = repo.audioIndex()
        // A note that cannot be read may name any recording (a restore copy keeps another note's recording id), so none can be called a leftover.
        if (index.unreadableIds.isNotEmpty()) return@withContext emptyList()
        recordings.readableEntries()
            .filter { it.id != studio?.sessionId && noteless(it, index.named, cutoff, hasMeeting) }
            .map { it.id }
    }

    /** The rule of a leftover, for one recording: finished, made before [cutoff], named by no note in [named], and with no meeting row. */
    private fun noteless(record: VoiceRecording, named: Set<String>, cutoff: Long, hasMeeting: (String) -> Boolean): Boolean =
        record.status == "complete" && record.createdAt < cutoff && ID.matches(record.id) && record.id !in named && !hasMeeting(record.id)

    /**
     * Which recordings the sync leaves on the phone: leftovers the person has not chosen to Keep. Unlike [leftovers] it answers for each recording
     * whatever else is going on: during a take, with Save notes in history off and beside a note that cannot be read, a recording that no readable
     * note names still stays, and every other one still syncs. Null while the cutoff is not stamped, when nothing can be told apart yet.
     * Decrypts, so it runs on the IO dispatcher.
     */
    internal suspend fun stayingFromSync(c: Context, repo: TranscriptRepository = TranscriptRepository.get(c)): ((VoiceRecording) -> Boolean)? =
        withContext(Dispatchers.IO) {
            val cutoff = eligibleBefore(c)
            if (cutoff == Long.MIN_VALUE) return@withContext null
            val named = repo.audioIndex().named
            val kept = kept(c)
            val meetings = MeetingRuntime.get(c)
            val stays: (VoiceRecording) -> Boolean = { it.id !in kept && noteless(it, named, cutoff, meetings::hasMeetingRow) }
            stays
        }

    /** What a leftover delete did: how many folders it removed, or why it did nothing. */
    class LeftoverDelete(val deleted: Int, val refusal: DeleteRefusal? = null, val copyMayRemain: Boolean = false, val failed: Boolean = false)

    /**
     * Deletes the recording folders in [ids] that are still leftovers now, and nothing else: notes, meeting records and server copies stay.
     * An id that a note names by now, or that is not a recording, is skipped. Refuses with [DeleteRefusal.Busy] while a take or a speaker pass
     * runs. While Save notes in history is off, only takes that history no longer allows ([DiscardedTakes]) are deleted. Reports the number it actually removed.
     */
    suspend fun deleteLeftovers(
        c: Context, ids: Collection<String>, studio: StudioState? = RecordingRuntime.peek()?.state?.value, repo: TranscriptRepository = TranscriptRepository.get(c),
    ): LeftoverDelete {
        val pass = MeetingPassRuntime.state.value
        if ((studio != null && studio.phase in ACTIVE_PHASES) || passBusy(pass, null)) return LeftoverDelete(0, DeleteRefusal.Busy)
        val removed = withContext(Dispatchers.IO) {
            val recordings = VoiceRecordingStore.get(c)
            DiscardedTakes.pending(recordings).filter { it in ids }.map { id -> DiscardedTakes.remove(recordings, id) { VoiceDeletionQueue.enqueue(c, it) } }
        }
        val gone = removed.count { it != DiscardedTakes.Removal.NOT_DELETED }
        val copyMayRemain = DiscardedTakes.Removal.COPY_MAY_REMAIN in removed
        val failed = DiscardedTakes.Removal.NOT_DELETED in removed
        if (!c.appPrefs().getBoolean("save_history", true)) return LeftoverDelete(gone, copyMayRemain = copyMayRemain, failed = failed)
        val result = deleteLeftovers(
            repo, VoiceRecordingStore.get(c), ids, studio, eligibleBefore(c), pass = pass,
            hasMeeting = { MeetingRuntime.get(c).hasMeetingRow(it) }, forgetOrigin = { ShareJobs.get(c).forgetOrigin(it) },
        )
        forgetKept(c)
        return LeftoverDelete(gone + result.deleted, result.refusal, copyMayRemain, failed)
    }

    internal suspend fun deleteLeftovers(
        repo: TranscriptRepository, recordings: VoiceRecordingStore, ids: Collection<String>, studio: StudioState?, cutoff: Long = Long.MAX_VALUE,
        pass: PassUi = PassUi(), hasMeeting: (String) -> Boolean = { false }, live: (String) -> Boolean = LiveWork::isLiveOutsideTake,
        forgetOrigin: (String) -> Unit = {},
    ): LeftoverDelete =
        withContext(Dispatchers.IO) {
            if ((studio != null && studio.phase in ACTIVE_PHASES) || passBusy(pass, null)) return@withContext LeftoverDelete(0, DeleteRefusal.Busy)
            val doomed = leftovers(repo, recordings, studio, cutoff, hasMeeting).filter { it in ids && !live(it) }
            var deleted = 0
            // One read and one decrypt for the whole batch. A recording a note names by now is skipped and stays visible as a take row; it is not counted as deleted.
            repo.deleteAudioIfUnshared(doomed, "") { id -> synchronized(recordings) { if (recordings.exists(id)) { val record = runCatching { recordings.get(id) }.getOrNull(); recordings.delete(id); if (canForgetOrigin(record, false, ServerCopyMarks.has(recordings, id))) forgetOrigin(id); deleted++ } } }
            LeftoverDelete(deleted)
        }

    /** The ids the user chose to keep. */
    internal fun kept(c: Context): Set<String> = c.appPrefs().getStringSet(KEPT_PREF, emptySet()).orEmpty().toSet()

    /** Keep: remembers exactly these ids, so the row stays hidden until a leftover appears that is not among them. A take that was to be deleted is never remembered. Reads manifests, so not on the main thread. */
    internal fun keep(c: Context, ids: Collection<String>) {
        val recordings = VoiceRecordingStore.get(c)
        val kept = ids.filterNot { runCatching { recordings.get(it).status == VoiceRecording.DISCARDED }.getOrDefault(false) }
        c.appPrefs().edit().putStringSet(KEPT_PREF, kept.toSet()).commit()
    }

    /** Whether the row shows: some leftover is not one the user kept. */
    internal fun showLeftovers(leftovers: List<String>, kept: Set<String>): Boolean = leftovers.any { it !in kept }

    /** Drops kept ids whose recording is gone, so the preference never grows. */
    private fun forgetKept(c: Context) {
        val kept = kept(c)
        if (kept.isEmpty()) return
        val here = VoiceRecordingStore.get(c).ids().toSet()
        if (!here.containsAll(kept)) keep(c, kept.filter { it in here })
    }

    private val ID = Regex("[A-Za-z0-9_-]{1,128}")
}

/**
 * Notifications that were already posted about a note, taken down when the note goes. The WorkManager reminder is cancelled elsewhere; these are the
 * ones in the shade. The "Charging" notice (52) has one slot and names its meeting only through [MeetingPassWorker.PENDING_PREF]; the results (48 and 43)
 * are tagged with the note id they are about.
 */
internal object StaleNotices {
    const val RECORDING_RESULT = 43
    private val ids = setOf(MeetingPassWorker.NOTIFICATION_ID, MeetingPassService.RESULT_ID, RECORDING_RESULT)

    /** Cancels what names [noteId]. Call before the pending setting is cleared when the charging notice must be matched. */
    fun forget(c: Context, noteId: String, chargingFor: String? = null) = runCatching {
        val manager = c.getSystemService(android.app.NotificationManager::class.java)
        manager.cancel(noteId, MeetingPassService.RESULT_ID)
        manager.cancel(noteId, RECORDING_RESULT)
        if (chargingFor == noteId) manager.cancel(MeetingPassWorker.NOTIFICATION_ID)
    }

    /** Delete all: every notice of these three kinds, whatever its tag. */
    fun forgetAll(c: Context) = runCatching {
        val manager = c.getSystemService(android.app.NotificationManager::class.java)
        manager.activeNotifications.filter { it.id in ids }.forEach { manager.cancel(it.tag, it.id) }
    }
}
