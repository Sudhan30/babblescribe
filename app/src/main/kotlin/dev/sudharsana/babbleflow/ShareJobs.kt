package dev.sudharsana.babbleflow

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Where the audio of one shared file may go. One value per job, never one of the three privacy terms, and it can only get stricter. */
enum class ShareDestination(val wire: String) {
    /** The paired server if it answers, else this phone if it covers the language, else wait for the server. No cloud provider ever sees the audio. */
    NO_CLOUD("no_cloud"),
    /** The user's speech flow, with one provider kept for the whole file (Q6). */
    FLOW("flow");

    companion object { fun parse(wire: String?): ShareDestination? = entries.firstOrNull { it.wire == wire } }
}

/** Where a shared file stands. Every state is stored as its name. */
enum class ShareState {
    STAGED, DECODING, QUEUED, RUNNING, PAUSED_FOR_DICTATION, WAITING_FOR_SERVER, RETRYING, PAUSED_ASK, DONE, FAILED;

    /** Finished one way or the other: the job takes no slot of the queue and the runner never picks it. */
    val finished: Boolean get() = this == DONE || this == FAILED
    /** A running service holds this job in this state. After a kill nothing holds it, so it becomes [PAUSED_ASK]. */
    val heldByRunner: Boolean get() = this == DECODING || this == RUNNING || this == PAUSED_FOR_DICTATION || this == WAITING_FOR_SERVER || this == RETRYING
    /** The runner may pick this job up on its own. [PAUSED_ASK] waits for the user's tap. */
    val runnable: Boolean get() = this == STAGED || this == QUEUED || heldByRunner
}

/** The short failure codes of the design (section 8) that the runner writes. A code carries no file name and no text. */
object ShareFailure {
    const val DECODE_NO_AUDIO = "DECODE_NO_AUDIO"
    const val DECODE_HAS_VIDEO = "DECODE_HAS_VIDEO"
    const val DECODE_FAILED = "DECODE_FAILED"
    const val DECODE_STALLED = "DECODE_STALLED"
    const val ROUTE_NONE = "ROUTE_NONE"
    const val ROUTE_ALL_FAILED = "ROUTE_ALL_FAILED"
    const val SERVICE_TIMEOUT = "SERVICE_TIMEOUT"
    /** The way to words answered, and said why not (W-013). Each is a [ROUTE_ALL_FAILED] with its reason kept, so the notice can tell the user what to do. */
    const val ROUTE_KEY_REJECTED = "ROUTE_KEY_REJECTED"
    const val ROUTE_OFFLINE = "ROUTE_OFFLINE"
    const val ROUTE_QUOTA = "ROUTE_QUOTA"
    const val ROUTE_SERVER = "ROUTE_SERVER"
    /** The file held no speech at all (every piece came back empty). */
    const val NO_SPEECH = "NO_SPEECH"
    /** Save notes in history was turned off, or Clear history ran, while the job worked. */
    const val HISTORY_OFF = "SHARE_HISTORY_OFF"
    /**
     * The user cancelled. The job stays in [ShareState.FAILED] only until its audio is deleted (it must never run and its recording stays hidden), but it is
     * not a failure: no failure notice is posted and Diagnostics counts nothing for it.
     */
    const val CANCELLED = "CANCELLED"
    /** The server the job was using was forgotten while it worked. It waits for a tap. */
    const val ROUTE_FORGOTTEN = "ROUTE_FORGOTTEN"
    internal val ALL = setOf(ROUTE_FORGOTTEN, HISTORY_OFF, CANCELLED, NO_SPEECH, DECODE_NO_AUDIO, DECODE_HAS_VIDEO, DECODE_FAILED, DECODE_STALLED, ROUTE_NONE, ROUTE_ALL_FAILED, SERVICE_TIMEOUT,
        ROUTE_KEY_REJECTED, ROUTE_OFFLINE, ROUTE_QUOTA, ROUTE_SERVER)
}

/** Which [ShareFailure] code a speech failure becomes, so the user can tell a rejected key from a busy server. */
internal fun shareFailureFor(kind: FailureKind): String = when (kind) {
    FailureKind.KEY_REJECTED -> ShareFailure.ROUTE_KEY_REJECTED
    FailureKind.OFFLINE -> ShareFailure.ROUTE_OFFLINE
    FailureKind.QUOTA_EXHAUSTED, FailureKind.RATE_LIMITED -> ShareFailure.ROUTE_QUOTA
    FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE -> ShareFailure.ROUTE_SERVER
    else -> ShareFailure.ROUTE_ALL_FAILED
}

/**
 * One shared file. It holds no text, no file name and no sender: only ids, the choices made on the sheet, and how far the work has come.
 * [recordingId] and [noteId] are the id of the job itself, so the staged bytes, the recording and the note always find each other.
 */
data class ShareJob(
    val id: String,
    val destination: ShareDestination,
    val language: String,
    val createdAt: Long,
    val state: ShareState = ShareState.STAGED,
    /** Pieces whose text is saved and has reached the note. A run that stopped in between has one more cached on the recording than this. */
    val piecesDone: Int = 0,
    /** Pieces in all, known once the file is decoded. */
    val piecesTotal: Int = 0,
    /** The name of the step that produced the text so far, as the speech flow shows it ("This phone", a connection name). Empty before the first piece. */
    val provider: String = "",
    /** The audio was longer than 40 minutes and only the first 40 were kept. */
    val cutAt40: Boolean = false,
    /** A short code from [ShareFailure] while [state] is [ShareState.FAILED], else empty. */
    val failure: String = "",
    /** The phone (not the server) produced at least one piece, so the note can offer a better transcript from the server later. */
    val phoneProduced: Boolean = false,
    /** The length of the decoded audio, for the note title. 0 until decoded. */
    val durationMs: Long = 0,
    /** The speech flow step that stopped answering, when a later step took over (Q6). The step now working is [provider]. Empty when no switch happened. */
    val switchedFrom: String = "",
    /**
     * The history epoch the job was created in. Every note write checks it, so Clear history stops a job that was already running or paused. [NO_EPOCH] for
     * a job file written before this field existed: the runner stamps it with the epoch it first sees.
     */
    val historyEpoch: Long = NO_EPOCH,
) {
    val recordingId: String get() = id
    val noteId: String get() = id

    fun json(): JSONObject = JSONObject().put("id", id).put("destination", destination.wire).put("language", language).put("created_at", createdAt)
        .put("state", state.name).put("pieces_done", piecesDone).put("pieces_total", piecesTotal).put("provider", provider).put("cut_at_40", cutAt40)
        .put("failure", failure).put("phone_produced", phoneProduced).put("duration_ms", durationMs).put("switched_from", switchedFrom).put("history_epoch", historyEpoch)

    companion object {
        const val NO_EPOCH = -1L
        private val ID = Regex("[A-Za-z0-9_-]{1,128}")

        /** A job read back, or null when it is not one this build can run: a bad id, destination or state is dropped rather than guessed. */
        fun parse(j: JSONObject): ShareJob? = runCatching {
            val id = j.getString("id").takeIf { ID.matches(it) } ?: return null
            ShareJob(
                id, ShareDestination.parse(j.getString("destination")) ?: return null, j.optString("language").take(16), j.getLong("created_at"),
                runCatching { ShareState.valueOf(j.getString("state")) }.getOrNull() ?: return null,
                j.optInt("pieces_done").coerceAtLeast(0), j.optInt("pieces_total").coerceAtLeast(0), j.optString("provider").take(80),
                j.optBoolean("cut_at_40"), j.optString("failure").takeIf { it in ShareFailure.ALL }.orEmpty(), j.optBoolean("phone_produced"),
                j.optLong("duration_ms").coerceAtLeast(0), j.optString("switched_from").take(80),
                if (j.has("history_epoch")) j.optLong("history_epoch", NO_EPOCH) else NO_EPOCH,
            )
        }.getOrNull()
    }
}

/**
 * The job list, a small JSON file in app private storage (design share-audio-in, section 4). Up to [MAX_OPEN] jobs that are not finished.
 * Every change is written at once through a temporary file and a rename, so a kill never leaves half a list. All calls are synchronized:
 * the share screen adds, the service updates and the screens read.
 */
class ShareJobs(private val file: File, private val writeBytes: (File, ByteArray) -> Unit = ::atomicWrite) {
    private var cache: List<ShareJob>? = null
    private val revision = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Counts every change to the list, so a screen that shows the jobs reads them again when one moves. Holds no job data. */
    val changes: kotlinx.coroutines.flow.StateFlow<Int> get() = revision

    @Synchronized private fun load(): List<ShareJob> = cache ?: run {
        val read = runCatching {
            val array = JsonGuard.arrayValue(file.readText())
            (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let { ShareJob.parse(it) } }
        }.getOrDefault(emptyList())
        read.also { cache = it; backfillOrigins(it) }
    }

    @Synchronized private fun store(list: List<ShareJob>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(JSONArray().apply { list.forEach { put(it.json()) } }.toString())
        check(tmp.renameTo(file)) { "Could not save the share job list" }
        cache = list
        revision.value += 1
    }

    /** Every job, oldest first. */
    @Synchronized fun all(): List<ShareJob> = load().sortedBy { it.createdAt }

    @Synchronized fun get(id: String): ShareJob? = load().firstOrNull { it.id == id }

    /** Jobs that take a slot of the queue. */
    @Synchronized fun openCount(): Int = load().count { !it.state.finished }

    /**
     * Adds [job]. Returns false, and changes nothing, when the queue already holds [MAX_OPEN] open jobs, the id is taken, or the job's origin could not
     * be written: a recording without its origin would look like the user's own voice, so such a job is never saved.
     */
    @Synchronized fun add(job: ShareJob): Boolean {
        val now = load()
        if (now.count { !it.state.finished } >= MAX_OPEN || now.any { it.id == job.id }) return false
        // The origin is written first, so a recording is never without it from the moment its job exists. It outlives the job.
        if (!rememberOrigin(job.id, job.noteSource())) return false
        store(now + job)
        return true
    }

    private val originFile: File get() = File(file.parentFile, "share-origins.json")
    private val corruptFile: File get() = File(file.parentFile, "share-origins.corrupt")

    /**
     * True once the origin list was found unreadable. The bad file is kept as `share-origins.corrupt` and never overwritten, and from then on every
     * recording with no note is taken as shared and kept off the cloud, and nothing is offered as a voice sample. Failing open would call another person's voice the user's own.
     */
    @Synchronized fun originsUnreadable(): Boolean = corruptFile.exists()

    /** The list as stored: empty when there is none yet; an unreadable file is set aside (never overwritten) and then also reads as empty, with [originsUnreadable] true. */
    private fun origins(): org.json.JSONObject {
        if (!originFile.exists()) return org.json.JSONObject()
        // An IO error is not corruption: it throws to the caller (which fails closed) and leaves the file alone. Only text that is not valid JSON is set aside.
        val text = String(androidx.core.util.AtomicFile(originFile).readFully(), Charsets.UTF_8)
        return try {
            JsonGuard.objectValue(text)
        } catch (e: org.json.JSONException) {
            val keep = if (corruptFile.exists()) File(file.parentFile, "share-origins.corrupt." + System.currentTimeMillis()) else corruptFile
            runCatching { originFile.renameTo(keep) }
            if (originFile.exists()) runCatching { originFile.delete() }
            if (!corruptFile.exists()) runCatching { corruptFile.createNewFile() }
            org.json.JSONObject()
        }
    }

    /**
     * Where the recording [id] came from (`shared` or `shared_local`), kept next to the job list and not in the recording's own record, whose format
     * is frozen. It stays after the job is gone, so a recording whose job ended is still known as another person's voice. When the list is unreadable
     * every recording answers `shared_local` (the strictest), so none is taken as the user's own.
     */
    @Synchronized fun origin(id: String): String? {
        val all = origins()
        if (corruptFile.exists()) return TranscriptSource.SHARED_LOCAL
        return all.optString(id).takeIf { it == TranscriptSource.SHARED || it == TranscriptSource.SHARED_LOCAL }
    }

    /**
     * Writes the origin of [id]; false when it could not be saved. Nothing is dropped because a recording seems to be missing: it can come back from the
     * server library or from a restore. An entry goes only through [forgetOrigin] and [forgetOrigins], and only when no copy can come back.
     */
    @Synchronized private fun rememberOrigin(id: String, source: String): Boolean = runCatching {
        file.parentFile?.mkdirs()
        writeBytes(originFile, origins().also { it.put(id, source) }.toString().toByteArray(Charsets.UTF_8))
    }.isSuccess

    /** An older job list, or one written when the origin could not be, gets its origins now. */
    private fun backfillOrigins(jobs: List<ShareJob>) {
        runCatching {
            if (jobs.isEmpty()) return
            val all = origins()
            if (corruptFile.exists()) return
            val missing = jobs.filter { !all.has(it.id) }
            if (missing.isEmpty()) return
            missing.forEach { all.put(it.id, it.noteSource()) }
            writeBytes(originFile, all.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * The recording [id] was deleted for good and no copy of it can come back (it was never synced, or the user also deleted the server copy): its origin
     * is no longer needed. Never called for a delete that leaves a server copy, which a restore could bring back with no note.
     */
    @Synchronized fun forgetOrigin(id: String) = forgetOrigins(listOf(id))

    /** Forgets exactly [ids]. With [keepJobs] an id that still has a job stays. A write that fails keeps every entry. */
    @Synchronized fun forgetOrigins(ids: Collection<String>, keepJobs: Boolean = false) {
        runCatching {
            // The job list is read first: reading it fills in missing origins, and the list read next must include them or the write would drop them.
            val jobIds = if (keepJobs) load().map { it.id }.toSet() else emptySet()
            if (corruptFile.exists()) return
            val all = origins()
            if (corruptFile.exists()) return
            val gone = ids.filter { all.has(it) && it !in jobIds }
            if (gone.isEmpty()) return
            gone.forEach { all.remove(it) }
            writeBytes(originFile, all.toString().toByteArray(Charsets.UTF_8))
        }
    }

    /** Every recording id a shared file has or had: jobs and remembered origins. None of them is offered as the user's own voice. */
    @Synchronized fun knownIds(): Set<String> = load().map { it.id }.toSet() + origins().keys().asSequence().toSet()

    /** The note source a shared recording has: from its job, else from the remembered origin, else null. */
    @Synchronized fun sourceFor(id: String): String? = load().firstOrNull { it.id == id }?.noteSource() ?: origin(id)

    /** Changes one job. Returns the new job, or null when it is gone. */
    @Synchronized fun update(id: String, change: (ShareJob) -> ShareJob): ShareJob? {
        val now = load()
        val old = now.firstOrNull { it.id == id } ?: return null
        val next = change(old)
        if (next == old) return old
        store(now.map { if (it.id == id) next else it })
        return next
    }

    @Synchronized fun remove(id: String) {
        val now = load()
        if (now.any { it.id == id }) store(now.filterNot { it.id == id })
    }

    /** The oldest job the runner may pick up on its own, or null. */
    @Synchronized fun nextRunnable(): ShareJob? = all().firstOrNull { it.state.runnable }

    /**
     * Android ended the process while jobs were held by a runner: nothing holds them now, and nothing may start by itself (a foreground service cannot be
     * started from the background), so each becomes [ShareState.PAUSED_ASK] and waits for the user's tap. A job that was only queued is paused too.
     * Only jobs made before [before] (this process's start) count: a job the share screen added since is the new process's own and is left alone.
     * [keep] names a job to leave alone. Returns how many changed.
     */
    @Synchronized fun recoverAfterKill(before: Long = Long.MAX_VALUE, keep: String? = null): Int {
        val now = load()
        // [keep] is the job a runner of this process already holds: it is alive, not killed, even if the start of the app races the service.
        fun stale(job: ShareJob) = job.state.runnable && job.createdAt < before && job.id != keep
        val changed = now.count(::stale)
        if (changed > 0) store(now.map { if (stale(it)) it.copy(state = ShareState.PAUSED_ASK) else it })
        return changed
    }

    companion object {
        const val MAX_OPEN = 10
        private const val FILE = "share-jobs.json"
        @Volatile private var instance: ShareJobs? = null
        fun get(c: Context): ShareJobs = instance ?: synchronized(this) {
            instance ?: ShareJobs(File(c.applicationContext.noBackupFilesDir, FILE)).also { instance = it }
        }
        @androidx.annotation.VisibleForTesting internal fun resetForTest() { synchronized(this) { instance = null } }
    }
}

/** The note source a shared file's note has, or would have: `shared_local` for the no cloud destination, `shared` for the speech flow. */
internal fun ShareJob.noteSource(): String = if (destination == ShareDestination.NO_CLOUD) TranscriptSource.SHARED_LOCAL else TranscriptSource.SHARED

/** Where the source of a note or of a shared recording is read, so no screen has to guess it. */
internal object SharedSources {
    /**
     * The source of the note [noteId]; failing that, of the shared file whose recording is [recordingId] (a recording whose note was never written);
     * else the origin remembered when the file was shared; `studio` only when there is truly no note and no trace of a share. Reads the saved note on the caller's thread, which is short.
     */
    fun of(history: TranscriptRepository, c: Context, noteId: String, recordingId: String): String {
        // A note that exists but cannot be read must not become the user's own voice: the strictest source, kept off the cloud, is the safe guess.
        val note = try { history.sourceOf(noteId) } catch (e: Exception) { return TranscriptSource.SHARED_LOCAL }
        if (note != null) return note
        // A list that cannot be read (an IO error) is not "no trace": the strictest source, never the user's own voice.
        return try { ShareJobs.get(c).sourceFor(recordingId) ?: "studio" } catch (e: Exception) { TranscriptSource.SHARED_LOCAL }
    }
}

/** The ids of the shared files whose recordings are not an audio row of their own: every job that is not done. See [NotesIndexSource.shareJobIds]. */
internal fun ShareJobs.openIds(): Set<String> = all().filter { it.state != ShareState.DONE }.map { it.id }.toSet()

/** Writes [bytes] to [file] so a kill or a full disk never leaves half a file: the old file stays until the new one is complete. */
internal fun atomicWrite(file: File, bytes: ByteArray) {
    val atomic = androidx.core.util.AtomicFile(file)
    val out = atomic.startWrite()
    try { out.write(bytes); atomic.finishWrite(out) } catch (e: Exception) { atomic.failWrite(out); throw e }
}

/**
 * Recordings that may have a copy on a server although their own record may say nothing of it: an archive restore resets the uploaded count. A small id list
 * in app private storage beside the library, written with [androidx.core.util.AtomicFile]. A delete that leaves the server copy keeps the shared origin
 * of these. A list that cannot be read answers yes for every id (the origin stays).
 */
internal object ServerCopyMarks {
    private fun file(store: VoiceRecordingStore) = File(store.root.parentFile, "may-be-on-server.json")

    private fun read(store: VoiceRecordingStore): org.json.JSONArray? {
        val f = file(store)
        if (!f.exists()) return org.json.JSONArray()
        return runCatching { JsonGuard.arrayValue(String(androidx.core.util.AtomicFile(f).readFully(), Charsets.UTF_8)) }.getOrNull()
    }

    @Synchronized fun has(store: VoiceRecordingStore, id: String): Boolean {
        val all = read(store) ?: return true
        return (0 until all.length()).any { all.optString(it) == id }
    }

    /**
     * Remembers [id]. True when it is remembered (now, or already, or the list is unreadable and so answers yes for every id); false when the write failed,
     * in which case the caller must not go on to clear what the mark protects. [write] is a seam for tests.
     */
    @Synchronized fun mark(store: VoiceRecordingStore, id: String, write: (File, ByteArray) -> Unit = ::atomicWrite): Boolean = try {
        val all = read(store)
        if (all == null || (0 until all.length()).any { all.optString(it) == id }) true
        else {
            all.put(id)
            store.root.parentFile?.mkdirs()
            write(file(store), all.toString().toByteArray(Charsets.UTF_8)); true
        }
    } catch (e: Exception) { false }
}

/** Whether a shared file's transcription is still going or waiting for this note: its words are still arriving, so no second pass may start on its recording. */
internal object ShareWork {
    fun unfinished(ids: Collection<String>, jobs: ShareJobs, live: Set<LiveJob>): Boolean =
        ids.any { id -> id.isNotBlank() && (jobs.get(id)?.state?.finished == false || live.any { it.id == id && it.kind == LiveKind.SHARE_IMPORT }) }
}
