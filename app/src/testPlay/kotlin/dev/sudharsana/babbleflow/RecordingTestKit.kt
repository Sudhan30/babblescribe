package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** A recording in memory for the engine tests, with counters for what the backup reads. */
internal class FakeBackupRecording(
    override val id: String,
    var segments: List<ByteArray>,
    var details: List<Pair<String, ByteArray>> = listOf("manifest" to """{"id":"$id"}""".toByteArray()),
    override val createdAt: Long = 1_700_000_000_000L,
    override val sampleRate: Int = 48000,
) : BackupRecording {
    var audioOpens = 0
    var segmentReads = 0
    var detailsOpens = 0
    /** Called with the segment index before a segment is handed out; may throw. */
    var onSegment: (Int) -> Unit = {}
    override val chunks get() = segments.size
    override val frames get() = segments.sumOf { it.size / 2L }

    override fun audio(): InputStream {
        audioOpens++
        val snapshot = segments
        return RecordingFrames.encode(sequence { snapshot.forEachIndexed { i, s -> onSegment(i); segmentReads++; yield("audio-$i" to s.copyOf()) } }.iterator())
    }

    override fun details(): InputStream {
        detailsOpens++
        val snapshot = details
        return RecordingFrames.encode(snapshot.map { (name, bytes) -> name to bytes.copyOf() }.iterator())
    }

    companion object {
        /** [count] segments of [size] bytes each, different from one another and from other seeds. */
        fun pcm(seed: Int, count: Int, size: Int = 2000): List<ByteArray> = List(count) { i -> ByteArray(size) { ((it * 31 + i * 7 + seed * 13) and 0xff).toByte() } }
    }
}

/** A [BackupSource] with fixed notes and the recordings the test sets. */
internal class RecordingSource(var recordings: List<BackupRecording> = emptyList()) : BackupSource {
    var asked = 0
    var notes = "notes"
    override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart> = buildList {
        add(BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES, notes.toByteArray(), 1, includeVersions))
        if (includeSettings) add(BackupPart(GoogleBackupFormat.COMPONENT_SETTINGS, GoogleBackup.KEY_SETTINGS, "settings".toByteArray(), 1, false))
    }
    override suspend fun recordings(): List<BackupRecording> { asked++; return recordings }
}

/** Counts the decrypts of voice library members by name (the associated data holds `<id>:<member>`). */
internal class CountingCipher(private val inner: HistoryCipher) : HistoryCipher {
    val reads = mutableListOf<String>()
    override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray = inner.encrypt(bytes, aad)
    override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
        reads += String(aad).substringAfterLast(':')
        return inner.decrypt(bytes, aad)
    }
    /** How many members whose name starts with [prefix] (`audio-`, `text-`, `manifest`, `clean-`) were decrypted. */
    fun count(prefix: String) = reads.count { it.startsWith(prefix) }
    fun clear() = reads.clear()
}

/** A voice library in the cache directory, with a counting cipher, for the end to end tests. */
internal class LibraryKit(context: Context, key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) {
    val cipher = CountingCipher(AesHistoryCipher { key })
    val root = File(context.cacheDir, "kit-${UUID.randomUUID()}")
    val store = VoiceRecordingStore(root, cipher)

    /** Saves a finished recording of [segments] segments and [texts] transcript parts. */
    fun add(id: String, segments: List<ByteArray>, texts: Int = 2, status: String = "saved", createdAt: Long? = null, rate: Int = 48000): VoiceRecording {
        store.create(id, rate)
        segments.forEach { store.append(id, it) }
        for (i in 0 until texts) store.text(id, i, StudioText("original $i of $id", "text $i of $id", "en"))
        var record = store.get(id)
        record = record.copy(status = status, createdAt = createdAt ?: record.createdAt)
        store.update(record)
        return store.get(id)
    }

    fun source(): BackupSource = object : BackupSource {
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
            BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES,
                BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), org.json.JSONObject(), emptyMap(), null)), 0, includeVersions),
        )
        override suspend fun recordings(): List<BackupRecording> =
            store.root.listFiles().orEmpty().filter { File(it, "manifest").exists() }.map { store.get(it.name) }
                .filter { it.status !in setOf("recording", "restoring", "synthetic", VoiceRecording.DISCARDED) && it.chunks > 0 }.sortedByDescending { it.createdAt }.map { StoreRecording(store, it) }
    }

    /** Everything in the recording as (member, plaintext), for comparing two libraries. */
    fun dump(id: String): Map<String, String> {
        val record = store.get(id)
        return store.members(record).associate { (name, bytes) -> name to MessageDigest.getInstance("SHA-256").digest(bytes).toHex() }
    }

    fun delete() { root.deleteRecursively() }
}

/** A restore target that writes recordings into a [LibraryKit] and records the notes and settings. */
internal class KitTarget(val kit: LibraryKit, val scratchDir: File) : RestoreTarget {
    val notes = mutableListOf<BackupSnapshot>()
    val staged = mutableListOf<RecordingSink>()
    override suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult { notes += snapshot; return BackupImportResult(snapshot.entries.size, 0, 0) }
    override fun applySettings(snapshot: BackupSnapshot): Boolean = true
    override fun localRecording(id: String): LocalRecording? =
        if (kit.store.exists(id)) kit.store.get(id).let { LocalRecording(it.createdAt, it.sampleRate, it.chunks) } else null
    override fun stageRecording(): RecordingSink {
        val staging = RecordingStaging(kit.store)
        return object : RecordingSink {
            override fun importMember(name: String, plain: ByteArray) = staging.importMember(name, plain)
            override fun commit(accept: (VoiceRecording) -> Unit): Int = staging.commit("Restored from your Google account", accept)
            override fun close() = staging.close()
        }.also { staged += it }
    }
    /** Whether the network is metered right now; a lambda so a test can switch it part way through a restore. */
    var metered: () -> Boolean = { false }
    override fun onMeteredNetwork() = metered()
    /** Free bytes the target reports; lowered to model a full phone. */
    var free = Long.MAX_VALUE
    override fun freeBytes(): Long = free
    override fun scratchFile(): File { scratchDir.mkdirs(); return File.createTempFile("gdbk-", ".part", scratchDir) }
    /** Staging directories still beside the library (they must be gone after a restore). */
    fun leftoverStaging() = kit.root.parentFile.listFiles().orEmpty().filter { it.name.startsWith("voice-restore-") }
}
