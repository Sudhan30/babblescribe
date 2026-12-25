package dev.sudharsana.babbleflow

import android.content.Context
import android.os.Build
import java.io.File
import androidx.work.WorkManager
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/** The snippets file read for a backup: the set to include (null for none), or [unreadable] when it cannot be read. */
internal class SnippetsRead(val set: SnippetSet?, val unreadable: Boolean, val unfit: Boolean = false)

/** Where the notes and settings of a backup come from: the app's own history and preferences. */
internal class RepositoryBackupSource(
    private val context: Context,
    private val recordingStore: () -> VoiceRecordingStore = { VoiceRecordingStore.get(context) },
    private val isMeeting: (String) -> Boolean = { MeetingRuntime.get(context).hasMeetingRow(it) },
    /** The snippets to back up with the settings. */
    private val snippets: () -> SnippetsRead = {
        runCatching { SnippetStore.get(context).load().let { if (it.unreadable) SnippetsRead(null, true) else SnippetsRead(BackupArchive.snippets(it.set), false) } }.getOrDefault(SnippetsRead(null, true))
    },
    private val repository: () -> TranscriptRepository,
) : BackupSource {
    /** Connections and flows without keys: an allowlist of fields built from the stored ones ([RoutingBackup]). */
    override suspend fun routing(): BackupPart {
        val connections = Connections.all(context)
        val document = RoutingBackup.encode(connections, SpeechFlows.load(context), PolishFlows.load(context))
        return BackupPart(GoogleBackupFormat.COMPONENT_ROUTING, GoogleBackup.KEY_ROUTING, document, connections.count { it.kind != ConnectionKind.PAIRED }, false)
    }

    /**
     * The saved recordings of the voice library. One that history holds back ([DiscardedTakes.held]) is listed as held. A take that is still being recorded or restored is skipped, and so is generated speech (not
     * the user's own recording). Private takes are never in the library: Studio keeps them in a throwaway store in the cache directory and
     * drops their audio, so there is nothing here to leave out by accident; this lists the library and nothing else.
     */
    override suspend fun recordings(): List<BackupRecording> {
        val store = recordingStore()
        val found = store.root.listFiles().orEmpty().filter { it.isDirectory && File(it, "manifest").exists() }
            .mapNotNull { dir -> runCatching { store.get(dir.name) }.getOrNull()?.takeIf { it.id == dir.name } }
        return found.filter { it.status !in NOT_BACKED_UP && it.chunks > 0 }.sortedByDescending { it.createdAt }.map { StoreRecording(store, it, DiscardedTakes.held(context, it, isMeeting)) }
    }


    override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart> {
        val prefs = context.appPrefs()
        val (notes, versions) = repository().backupData(includeVersions)
        val out = ArrayList<BackupPart>()
        // created_at is 0 on purpose: the document must be the same bytes when nothing changed, or every run would upload again.
        // The manifest carries the time of the backup.
        out += BackupPart(
            GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES,
            BackupArchive.encodeDocument(BackupSnapshot(0, notes, org.json.JSONObject(), versions, null)), notes.size, includeVersions,
        )
        if (includeSettings) {
            // Snippets that cannot be read, or that fail the export check, are left out like in a file backup: this run keeps the previous Settings.
            val read = snippets().let { r -> if (r.set != null && !BackupArchive.snippetsFit(r.set)) SnippetsRead(null, true, unfit = true) else r }
            out += BackupPart(
                GoogleBackupFormat.COMPONENT_SETTINGS, GoogleBackup.KEY_SETTINGS,
                BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), BackupArchive.settings(prefs), emptyMap(), BackupArchive.polishing(prefs), snippets = read.set, languagePair = BackupArchive.languagePair(prefs))), 1, false,
                // An unreadable snippets file must not make a settings document without snippets: the previous one is kept (or the run ends LOCAL).
                reuseLast = read.unreadable, reuseReason = if (read.unfit) BackupPart.REASON_UNFIT else BackupPart.REASON_UNREADABLE,
            )
        }
        return out
    }

    private companion object {
        val NOT_BACKED_UP = setOf("recording", "restoring", "synthetic", VoiceRecording.DISCARDED)
    }
}

/** How many recordings the library holds and how big they are on disk. Directory listings and file sizes only: nothing is decrypted. */
internal fun localRecordingSummary(root: File): Pair<Int, Long> {
    var count = 0
    var bytes = 0L
    for (dir in root.listFiles().orEmpty()) {
        if (!dir.isDirectory || !File(dir, "manifest").isFile) continue
        count++
        for (member in dir.listFiles().orEmpty()) bytes += member.length()
    }
    return count to bytes
}

/** One recording of the voice library as frames: the segments are read and decrypted one at a time as the stream is read. */
internal class StoreRecording(private val store: VoiceRecordingStore, private val record: VoiceRecording, override val held: Boolean = false) : BackupRecording {
    override val id get() = record.id
    override val createdAt get() = record.createdAt
    override val sampleRate get() = record.sampleRate
    override val chunks get() = record.chunks
    override val frames get() = record.frames

    override fun audio(): java.io.InputStream = RecordingFrames.encode(sequence { for (i in 0 until record.chunks) yield("audio-$i" to store.read(record.id, "audio-$i")) }.iterator())

    override fun details(): java.io.InputStream = RecordingFrames.encode(sequence {
        yield("manifest" to store.read(record.id, "manifest"))
        for (i in 0 until record.transcriptChunks) yield("text-$i" to store.read(record.id, "text-$i"))
        if (record.cleanupOutcome in setOf("cleaned", "empty")) for (i in 0 until record.cleanupParts) {
            val member = "clean-${record.cleanupRevision}-$i"
            yield(member to store.read(record.id, member))
        }
    }.iterator())
}

/**
 * The play build's one set of backup parts, shared by the screen and the worker: the sealed index, the account link and the backup.
 * Built once per process.
 */
internal class GoogleBackupRuntime private constructor(context: Context) {
    init {
        // A restore that was killed mid download leaves its (encrypted, possibly huge) scratch file in the cache; nothing is downloading yet.
        RepositoryRestoreTarget.deleteLeftoverScratch(context.cacheDir)
    }
    val index = BackupIndex(context)
    val link = GoogleAccountLink(
        authorizer = GmsAuthorizer(context),
        index = index,
        playServices = { GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS },
        cancelWork = { WorkManager.getInstance(context).apply { cancelUniqueWork(WORK_PERIODIC); cancelUniqueWork(WORK_RUN) } },
    )
    val backup = GoogleBackup(
        index = index, link = link,
        source = RepositoryBackupSource(context) { TranscriptRepository.get(context) },
        driveFor = { token -> DriveAppData(token) },
        deviceLabel = Build.MODEL.orEmpty().ifBlank { "Android" },
        appVersion = BuildConfig.VERSION_NAME,
    )

    val admin = GoogleBackupAdmin(
        index, link, { token -> DriveAppData(token) },
        cancelWork = { WorkManager.getInstance(context).apply { cancelUniqueWork(WORK_PERIODIC); cancelUniqueWork(WORK_RUN) } },
    )

    val restore = GoogleRestore(index, link, { token -> DriveAppData(token) }, RepositoryRestoreTarget(context) { TranscriptRepository.get(context) })

    companion object {
        /** Unique work names of ADR-008 section 7. */
        const val WORK_PERIODIC = "google-backup"
        const val WORK_RUN = "google-backup-run"

        @Volatile private var instance: GoogleBackupRuntime? = null
        fun get(context: Context): GoogleBackupRuntime = instance ?: synchronized(this) {
            instance ?: GoogleBackupRuntime(context.applicationContext).also { instance = it }
        }
    }
}
