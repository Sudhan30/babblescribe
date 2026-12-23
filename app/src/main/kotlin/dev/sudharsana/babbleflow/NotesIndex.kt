package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Why the Notes list could not be rebuilt. One value on purpose: the screen shows a fixed sentence, never an exception message. */
enum class NotesIndexError { UNREADABLE }

/** What a row without words says. Derived from the recording's status only; nothing is stored (notes-list.md, Part 1). */
enum class RowState { NOT_TRANSCRIBED, WORKING, INTERRUPTED }

/**
 * One entry in the Notes list: one take.
 *
 * [recordingId] names the audio when it exists on disk. [recording] is filled only for a row without a note, because the join
 * decrypts only the manifests no note names (notes-list.md, Part 2); a row with a note gets its duration later, when it is drawn.
 */
data class NoteRow(
    val key: String,
    val note: TranscriptEntry?,
    val recording: VoiceRecording?,
    val meeting: MeetingRecord?,
    val state: RowState?,
    val sortTime: Long,
    val pinned: Boolean,
    val recordingId: String? = recording?.id,
) {
    val hasAudio: Boolean get() = recordingId != null
}

/** The join of the three stores. Pure: no I/O, no clock, no Android. */
object NotesIndex {
    internal const val TAKE = "take:"
    internal const val NOTE = "note:"

    /** The row state of a recording that no note names, or null for a status that is never listed. */
    internal fun stateOf(status: String): RowState? = when (status) {
        "synthetic", VoiceRecording.DISCARDED -> null
        "recording", "transcribing", "restoring" -> RowState.WORKING
        "interrupted" -> RowState.INTERRUPTED
        // saved, complete, and any status a newer version writes: the audio is safe and has no words, so Try again is the honest action.
        else -> RowState.NOT_TRANSCRIBED
    }

    /**
     * Builds every row, newest first (ties by key).
     *
     * @param recordingIds every recording folder on disk, by name; nothing decrypted.
     * @param unlinked reads one recording no note names (null when its manifest will not open: such a recording is not listed).
     *   Called only for ids no note names, so a take with a note never costs a decrypt.
     * @param meetings meeting records by note id (equal to the recording id for a take).
     * @param live whether a job (a take, a pass, a share import) is using this recording now; such a recording stays out until the job ends.
     */
    fun build(
        notes: List<TranscriptEntry>,
        recordingIds: Collection<String>,
        unlinked: (String) -> VoiceRecording?,
        meetings: Map<String, MeetingRecord> = emptyMap(),
        live: (String) -> Boolean = { false },
    ): List<NoteRow> {
        val onDisk = recordingIds.toSet()
        val references = notes.mapNotNull { it.recordingId }.groupingBy { it }.eachCount()
        val rows = ArrayList<NoteRow>(notes.size)
        for (note in notes) {
            val recordingId = note.recordingId?.takeIf { it in onDisk }
            // One note per recording keeps the take key; a shared recording gives each note its own key so keys stay unique.
            val key = if (recordingId != null && references[recordingId] == 1) TAKE + recordingId else NOTE + note.id
            rows += NoteRow(key, note, null, meetings[note.id], null, note.createdAt, note.pinned, recordingId)
        }
        for (id in onDisk) {
            if (id in references || live(id)) continue
            val recording = unlinked(id) ?: continue
            val state = stateOf(recording.status) ?: continue
            rows += NoteRow(TAKE + id, null, recording, meetings[id], state, recording.createdAt, false)
        }
        return rows.sortedWith(compareByDescending<NoteRow> { it.sortTime }.thenBy { it.key })
    }
}

/**
 * What [NotesIndexHolder] reads. The production wiring is [NotesIndexSources.of]; tests pass a fake.
 * Every call must be safe off the main thread.
 */
interface NotesIndexSource {
    suspend fun notes(): List<TranscriptEntry>
    /**
     * The ids of notes the last [notes] call could not open. Their recordings are not listed as audio only rows: transcribing one would write a new note
     * over the stored row.
     */
    fun unreadableNoteIds(): Set<String> = emptySet()
    /** Recording folder names, nothing decrypted. */
    fun recordingIds(): List<String>
    /** A cheap value that changes whenever the recording's manifest is rewritten. Reads and decrypts nothing and takes no store lock. */
    fun stamp(id: String): Long
    /** Decrypts one manifest, or null when it cannot be read. */
    fun read(id: String): VoiceRecording?
    /**
     * Marks a take cut short as `interrupted`, reading and writing under one hold of the store's lock, with the live session read at that moment.
     * Returns the saved recording, or null when the take is gone or cannot be repaired (nothing is written then).
     */
    fun repair(id: String): VoiceRecording?
    fun meetings(): Map<String, MeetingRecord>
    /** The ids of every live job (see [LiveWork]), as one snapshot. */
    fun liveIds(): Set<String>
    /** Whether a live job uses [id] at this moment. */
    fun isLive(id: String): Boolean = id in liveIds()
    /**
     * The recordings of shared files that are running, waiting, paused or failed. They have a row of their own (see [ShareJobsSection]) with the actions that fit;
     * as an ordinary "not transcribed" audio row, Try again would open them as the user's own voice.
     */
    fun shareJobIds(): Set<String> = emptySet()
    /** Fires after a change in any of the three stores. */
    val changes: Flow<Long>
    /** True while a take records: rebuilds wait, and one runs when it turns false. */
    val recording: StateFlow<Boolean>
}

/**
 * Keeps the built list, rebuilding it 500 ms after the last change from any store (notes-list.md, Part 2).
 *
 * Three rules keep it off the capture path:
 * 1. While [NotesIndexSource.recording] is true nothing is rebuilt, however often the recording store reports an audio write.
 *    One rebuild runs when it turns false.
 * 2. A manifest is decrypted only when its [NotesIndexSource.stamp] differs from the cached one, so a changed item costs one
 *    decrypt and an untouched item costs none. Each decrypt takes the recording store's lock for that one item, never for the list.
 * 3. A manifest is never decrypted for a take that has a note.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class NotesIndexHolder(
    private val scope: CoroutineScope,
    private val source: NotesIndexSource,
    private val debounceMs: Long = 500,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutable = MutableStateFlow<List<NoteRow>?>(null)
    /** Null until the first build finishes. */
    val rows: StateFlow<List<NoteRow>?> get() = mutable
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, VoiceRecording>>()
    private val gate = Mutex()
    @Volatile private var dirty = true
    private var jobs: List<Job> = emptyList()

    private val failure = MutableStateFlow<NotesIndexError?>(null)
    /**
     * Set when the last rebuild failed, or null when it worked. The list keeps its last rows while this is set. It carries no exception
     * and no message on purpose: a store error can name a file or hold text, so the screen shows one fixed sentence and nothing is logged.
     */
    val error: StateFlow<NotesIndexError?> get() = failure

    /** Number of rebuilds so far. Test only, and useful in diagnostics. */
    @Volatile var builds = 0
        private set

    fun start() {
        if (jobs.isNotEmpty()) return
        jobs = listOf(
            scope.launch {
                // debounce, not collectLatest: a rebuild in flight is never cancelled, so steady changes still publish.
                source.changes.onEach { dirty = true }.debounce(debounceMs).collect {
                    if (!source.recording.value) refresh()
                }
            },
            scope.launch {
                source.recording.collectLatest { if (!it && dirty) refresh() }
            },
        )
    }

    fun stop() { jobs.forEach { it.cancel() }; jobs = emptyList() }

    /**
     * Stops and lets go of every row. The built rows hold the full text of every note, so the Notes screen calls this when it leaves
     * the screen, and nothing keeps that text for the life of the app. A later [start] and [refresh] build the list again.
     */
    fun release() {
        stop()
        mutable.value = null
        failure.value = null
        cache.clear()
        dirty = true
    }

    /** Rebuilds now, unless a take is recording. A screen that opens calls this to be current. */
    suspend fun refresh() {
        if (source.recording.value) return
        gate.withLock {
            if (source.recording.value) return
            dirty = false
            try {
                val built = withContext(io) { rebuild() }
                builds++
                mutable.value = built
                failure.value = null
            } catch (e: CancellationException) {
                dirty = true
                throw e
            } catch (_: Exception) {
                // A store error must not kill the collector or the app: keep the last rows and try again on the next change or stop.
                // The exception is dropped, not kept or logged (see [error]).
                failure.value = NotesIndexError.UNREADABLE
                dirty = true
            }
        }
    }

    /**
     * Rows from a build that ran now, or null when none did. [refresh] returns early while any take records (the keyboard and the overlay
     * count too) and keeps the last rows when a build fails, so only a counted build with no error proves the rows are fresh.
     */
    suspend fun freshRows(): List<NoteRow>? {
        val before = builds
        refresh()
        return if (builds <= before || failure.value != null) null else mutable.value
    }

    private suspend fun rebuild(): List<NoteRow> {
        // Live jobs first: a take that finishes between the two reads is then still counted as live, never shown as not transcribed.
        val live = source.liveIds()
        val notes = source.notes()
        val named = notes.mapNotNull { it.recordingId }.toSet()
        val hidden = source.shareJobIds() + source.unreadableNoteIds()
        // A recording that a note names stays (the note is its row); one that only a shared file's job names has no audio row of its own.
        val ids = source.recordingIds().filter { it in named || it !in hidden }
        val present = ids.toSet()
        cache.keys.retainAll { it in present && it !in named }
        val meetings = source.meetings()
        return NotesIndex.build(notes, ids, { id -> unlinkedRecording(id, live) }, meetings, { it in live })
    }

    private fun unlinkedRecording(id: String, live: Set<String>): VoiceRecording? {
        if (id in live || source.isLive(id)) return null
        val stamp = source.stamp(id)
        cache[id]?.takeIf { it.first == stamp }?.let { return it.second }
        val fresh = source.read(id) ?: return null
        val reconciled = staleReconciled(fresh) { it in live || source.isLive(it) }
        if (reconciled == null) { cache[id] = stamp to fresh; return fresh }
        // The repair re-reads under the store's lock, so a delete or an append since our read is never undone. The rewrite moves the stamp.
        cache.remove(id)
        return source.repair(id)
    }
}

/** Production wiring of the three stores. */
object NotesIndexSources {
    /** The one repair path: read and write under one lock hold, so a delete or an append since the caller's read is never undone. Null when the take is gone or no longer needs the repair (nothing is written then). */
    internal fun repairThroughModify(recordings: VoiceRecordingStore, id: String, live: (String) -> Boolean): VoiceRecording? =
        runCatching { recordings.modifyIf(id) { staleReconciled(it, live) } }.getOrNull()

    /** The two stores' change counters as events: a StateFlow replays its current value on collect, which is not a change. */
    internal fun changesOnly(a: StateFlow<Long>, b: StateFlow<Long>): Flow<Long> = merge(a.drop(1), b.drop(1))

    fun of(
        history: TranscriptRepository,
        recordings: VoiceRecordingStore,
        meetings: MeetingStore,
        live: (String) -> Boolean,
        recording: StateFlow<Boolean>,
        shareJobs: () -> Set<String> = { emptySet() },
    ): NotesIndexSource = object : NotesIndexSource {
        private var unreadable = emptySet<String>()
        override suspend fun notes() = history.readable().also { unreadable = it.unreadableIds }.notes
        override fun unreadableNoteIds() = unreadable
        override fun recordingIds() = recordings.ids()
        override fun stamp(id: String) = recordings.manifestStamp(id)
        override fun read(id: String) = runCatching { recordings.get(id) }.getOrNull()
        override fun repair(id: String): VoiceRecording? = repairThroughModify(recordings, id, live)
        override fun meetings(): Map<String, MeetingRecord> {
            val epoch = history.policy().epoch
            return meetings.noteIds(epoch).mapNotNull { id -> meetings.getMeeting(id, epoch)?.let { id to it } }.toMap()
        }
        override fun liveIds() = LiveWork.busyIds()
        override fun shareJobIds() = shareJobs()
        override fun isLive(id: String) = live(id)
        // A job that lets go of a recording (a take that failed) changes the list although no store did.
        override val changes: Flow<Long> = merge(
            changesOnly(history.changes, recordings.changes),
            LiveWork.jobs.map { LiveWork.busyIds(it) }.distinctUntilChanged().drop(1).map { 0L },
        )
        override val recording = recording
    }
}
