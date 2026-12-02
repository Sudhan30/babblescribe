package dev.sudharsana.babbleflow

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom

/** A blob the index knows is in Drive. [plainSha256] is the hash of the document inside, [md5] Drive's checksum of the sealed bytes. */
internal data class BlobRecord(val name: String, val driveId: String, val plainSha256: String, val plainSize: Long, val sealedSize: Long, val md5: String, val uploadedAt: Long)

/** An upload in progress, kept so it can resume after a restart. The token fields are what [ResumeToken] needs. */
internal data class SavedSession(
    val name: String, val component: Int, val uri: String?, val startedAt: Long,
    val salt: ByteArray, val paddedSha256: String, val paddedSize: Long,
    /** The SHA-256 of each 1 MiB chunk of a streamed blob (a recording), 32 bytes each; empty for a small blob. */
    val chunkHashes: ByteArray = ByteArray(0),
) {
    override fun equals(other: Any?) = other is SavedSession && name == other.name && component == other.component && uri == other.uri &&
        startedAt == other.startedAt && salt.contentEquals(other.salt) && paddedSha256 == other.paddedSha256 && paddedSize == other.paddedSize &&
        chunkHashes.contentEquals(other.chunkHashes)
    override fun hashCode() = name.hashCode() * 31 + paddedSha256.hashCode()
}

internal data class LastBackup(val atMillis: Long, val manifest: String, val seq: Long, val bytes: Long, val notes: Int)

/**
 * The backup half of the sealed [BackupIndex] (ADR-008 section 5): the backup master key wrapped by the Keystore (the whole index is
 * sealed under it), the key file copy, the device id, the sequence number, the chosen components, the blobs known to be in Drive, the
 * upload in progress and the last committed backup. Every write goes through [BackupIndex.update], which refuses once the index has
 * been wiped, so a run that outlives a disconnect cannot bring any of this back.
 */
internal class BackupLedger(private val index: BackupIndex, private val random: SecureRandom = SecureRandom()) {
    companion object {
        /** How many of this phone's own latest manifests are searched for a component that could not be made whole. */
        const val RECENT_MANIFESTS = 3
        const val FOREIGN_SEEN_MAX = 500
        /** Uploads in progress kept at once (a few big recordings); the oldest are dropped beyond this. */
        const val MAX_SESSIONS = 8
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(text: String) = Base64.decode(text, Base64.NO_WRAP)

    fun isSetUp(): Boolean = index.inspect { it.has("bmk") } == true

    /** Keeps the master key and the sealed key file, makes the device id once, and resets the sequence. */
    fun setUp(masterKey: ByteArray, keyFile: ByteArray, keyId: ByteArray, includeVersions: Boolean, includeSettings: Boolean, keyGen: Long = 0): Boolean = index.update {
        it.put("bmk", b64(masterKey)).put("keyFile", b64(keyFile)).put("keyId", keyId.toHex())
        it.put("keyGen", keyGen)
        it.put("inclVersions", includeVersions).put("inclSettings", includeSettings)
        if (!it.has("device")) it.put("device", ByteArray(16).also(random::nextBytes).toHex())
        // The sequence number carries on when this phone sets up again (same device id): resetting it would make retention delete the newest backup.
        if (!it.has("seq")) it.put("seq", 0L)
        it.put("blobs", JSONObject()).remove("sessions")
    }

    fun setComponents(includeVersions: Boolean, includeSettings: Boolean, includeRecordings: Boolean? = null): Boolean =
        index.update {
            it.put("inclVersions", includeVersions).put("inclSettings", includeSettings)
            if (includeRecordings != null) it.put("inclRecordings", includeRecordings)
        }

    fun includeVersions(): Boolean = index.inspect { it.optBoolean("inclVersions", true) } ?: true
    fun includeSettings(): Boolean = index.inspect { it.optBoolean("inclSettings", true) } ?: true
    /** Recordings are large, so they are off until the user turns them on (ADR-008 section 3). */
    fun includeRecordings(): Boolean = index.inspect { it.optBoolean("inclRecordings", false) } ?: false
    /** Connections and flows without keys: off until chosen (ADR-008 section 3, owner question 3 answered yes). */
    fun includeRouting(): Boolean = index.inspect { it.optBoolean("inclRouting", false) } ?: false
    fun setIncludeRouting(on: Boolean): Boolean = index.update { it.put("inclRouting", on) }
    fun deviceId(): String? = index.inspect { it.optString("device", "").ifEmpty { null } }
    fun keyIdHex(): String? = index.inspect { it.optString("keyId", "").ifEmpty { null } }

    /** A copy of the master key; the caller wipes it. */
    fun masterKey(): ByteArray? = index.inspect { it.optString("bmk", "").takeIf { s -> s.isNotEmpty() }?.let(::unb64) }
    fun keyFile(): ByteArray? = index.inspect { it.optString("keyFile", "").takeIf { s -> s.isNotEmpty() }?.let(::unb64) }

    /** The next sequence number, saved. Null when the index is gone. */
    fun nextSeq(): Long? {
        var next = 0L
        val saved = index.update { next = it.optLong("seq", 0) + 1; it.put("seq", next) }
        return if (saved) next else null
    }

    fun blob(name: String): BlobRecord? = index.inspect { doc ->
        doc.optJSONObject("blobs")?.optJSONObject(name)?.let {
            BlobRecord(name, it.optString("id"), it.optString("sha"), it.optLong("psize"), it.optLong("ssize"), it.optString("md5"), it.optLong("t"))
        }
    }

    /** Every blob record in one read: a run with many blobs must not open the sealed index once per blob. */
    fun blobs(): Map<String, BlobRecord> = index.inspect { doc ->
        val all = doc.optJSONObject("blobs") ?: return@inspect emptyMap<String, BlobRecord>()
        buildMap {
            all.keys().forEach { name ->
                all.optJSONObject(name)?.let { put(name, BlobRecord(name, it.optString("id"), it.optString("sha"), it.optLong("psize"), it.optLong("ssize"), it.optString("md5"), it.optLong("t"))) }
            }
        }
    } ?: emptyMap()

    fun putBlob(record: BlobRecord): Boolean = index.update { doc ->
        val blobs = doc.optJSONObject("blobs") ?: JSONObject().also { doc.put("blobs", it) }
        blobs.put(record.name, JSONObject().put("id", record.driveId).put("sha", record.plainSha256).put("psize", record.plainSize)
            .put("ssize", record.sealedSize).put("md5", record.md5).put("t", record.uploadedAt))
    }

    fun removeBlob(name: String): Boolean = index.update { it.optJSONObject("blobs")?.remove(name) }

    private fun sessionOf(name: String, it: JSONObject) = SavedSession(name, it.optInt("comp"), it.optString("uri", "").ifEmpty { null }, it.optLong("started"),
        unb64(it.optString("salt")), it.optString("sha"), it.optLong("size"), unb64(it.optString("ch")))

    /** Every upload in progress, one per blob, oldest first: a note that changes must not throw away a big recording's progress. */
    fun sessions(): List<SavedSession> = index.inspect { doc ->
        val all = doc.optJSONObject("sessions") ?: return@inspect emptyList<SavedSession>()
        all.keys().asSequence().mapNotNull { name -> all.optJSONObject(name)?.let { Pair(it.optLong("n"), sessionOf(name, it)) } }.sortedBy { it.first }.map { it.second }.toList()
    } ?: emptyList()

    /** The upload in progress for blob [name], if any. */
    fun session(name: String): SavedSession? = index.inspect { doc -> doc.optJSONObject("sessions")?.optJSONObject(name)?.let { sessionOf(name, it) } }

    /** The newest upload in progress (what a single slot would hold), or null. */
    fun session(): SavedSession? = sessions().lastOrNull()

    /** Saves the session of its blob, replacing that blob's earlier one. At most [MAX_SESSIONS] are kept: the oldest go. */
    fun saveSession(session: SavedSession): Boolean = index.update { doc ->
        val all = doc.optJSONObject("sessions") ?: JSONObject().also { doc.put("sessions", it) }
        val order = all.optJSONObject(session.name)?.optLong("n") ?: ((all.keys().asSequence().maxOfOrNull { all.optJSONObject(it)?.optLong("n") ?: 0L } ?: 0L) + 1)
        all.put(session.name, JSONObject().put("n", order).put("comp", session.component).put("started", session.startedAt)
            .put("salt", b64(session.salt)).put("sha", session.paddedSha256).put("size", session.paddedSize)
            .apply {
                session.uri?.let { uri -> put("uri", uri) }
                if (session.chunkHashes.isNotEmpty()) put("ch", b64(session.chunkHashes))
            })
        val names = all.keys().asSequence().sortedBy { all.optJSONObject(it)?.optLong("n") ?: 0L }.toList()
        for (old in names.dropLast(MAX_SESSIONS)) all.remove(old)
    }

    fun clearSession(name: String): Boolean = index.update { it.optJSONObject("sessions")?.remove(name) }

    /** Forgets every upload in progress. */
    fun clearSession(): Boolean = index.update { it.remove("sessions") }

    fun last(): LastBackup? = index.inspect { doc ->
        doc.optJSONObject("last")?.let { LastBackup(it.optLong("t"), it.optString("m"), it.optLong("seq"), it.optLong("bytes"), it.optInt("notes")) }
    }

    /** The names of the last [RECENT_MANIFESTS] manifests this phone committed, newest first (the one in [last] at least). Other phones' manifests never appear. */
    fun recentManifests(): List<String> = index.inspect { doc ->
        val names = recentManifestsOf(doc)
        names.ifEmpty { listOfNotNull(doc.optJSONObject("last")?.optString("m")?.takeIf { it.isNotEmpty() }) }
    } ?: emptyList()

    private fun recentManifestsOf(doc: JSONObject): List<String> =
        doc.optJSONArray("mine")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } } ?: emptyList()

    fun setLast(last: LastBackup): Boolean = index.update {
        it.put("mine", org.json.JSONArray((listOf(last.manifest) + recentManifestsOf(it)).distinct().take(RECENT_MANIFESTS)))
        it.put("last", JSONObject().put("t", last.atMillis).put("m", last.manifest).put("seq", last.seq).put("bytes", last.bytes).put("notes", last.notes))
    }

    /**
     * The blob names the last [KEEP] committed manifests of this phone reference. A blob in this set is protected from other phones' clean up
     * for as long as its manifest exists, so it may be reused however old it is.
     */
    fun recentRefs(): Set<String> = index.inspect { doc ->
        val sets = doc.optJSONArray("refs") ?: return@inspect emptySet<String>()
        buildSet { for (i in 0 until sets.length()) sets.optJSONArray(i)?.let { names -> for (j in 0 until names.length()) add(names.getString(j)) } }
    } ?: emptySet()

    fun addRefs(names: Collection<String>, keep: Int): Boolean = index.update { doc ->
        val sets = doc.optJSONArray("refs") ?: org.json.JSONArray()
        sets.put(org.json.JSONArray(names.toList()))
        val kept = org.json.JSONArray()
        for (i in maxOf(0, sets.length() - keep) until sets.length()) kept.put(sets.get(i))
        doc.put("refs", kept)
    }

    /** How many recordings the last run left for the next one (it ran out of time part way), shown as "still to go". */
    fun recordingsLeft(): Int = index.inspect { it.optInt("left", 0) } ?: 0
    fun setRecordingsLeft(count: Int): Boolean = index.update { it.put("left", count) }

    /** Automatic backups: off by default; Wi-Fi only and only while charging are on by default (ADR-008 section 7). */
    fun schedule(): ScheduleSettings = index.inspect {
        ScheduleSettings(it.optString("schedule", ScheduleSettings.OFF).takeIf { m -> m in ScheduleSettings.MODES } ?: ScheduleSettings.OFF,
            it.optBoolean("wifiOnly", true), it.optBoolean("chargingOnly", true))
    } ?: ScheduleSettings()
    fun setSchedule(settings: ScheduleSettings, now: Long = System.currentTimeMillis()): Boolean = index.update {
        it.put("schedule", settings.mode).put("wifiOnly", settings.wifiOnly).put("chargingOnly", settings.chargingOnly)
        // Turning automatic backups on starts the seven day clock from now when nothing has been backed up yet.
        if (settings.automatic && !it.has("autoSince")) it.put("autoSince", now)
        if (!settings.automatic) it.remove("autoSince")
    }
    fun autoSince(): Long? = index.inspect { if (it.has("autoSince")) it.optLong("autoSince") else null }

    /** The trouble code already shown to the user, so one trouble gives one notice. */
    fun alerted(): String? = index.inspect { it.optString("alerted", "").ifEmpty { null } }
    fun setAlerted(code: String?): Boolean = index.update { if (code == null) it.remove("alerted") else it.put("alerted", code) }

    /** The name of a manifest this phone uploaded and has not yet read back, so a later run can remove it if it is still in Drive. */
    fun pendingManifest(): String? = index.inspect { it.optString("pendingManifest", "").ifEmpty { null } }
    fun setPendingManifest(name: String?): Boolean = index.update { if (name == null) it.remove("pendingManifest") else it.put("pendingManifest", name) }

    /** The note about the Settings in the latest backup (`frozen:<millis>` or `left_out`), or null when they are today's. */
    fun settingsNote(): String? = index.inspect { it.optString("settingsNote", "").ifEmpty { null } }
    fun setSettingsNote(note: String?): Boolean = index.update { if (note == null) it.remove("settingsNote") else it.put("settingsNote", note) }

    /** Keeps [keyFile] as the copy of the key file in the account, with the generation its seal vouches for (after this phone changed the password, or saw another phone's). */
    fun setKeyFile(keyFile: ByteArray, generation: Long): Boolean = index.update {
        it.put("keyFile", b64(keyFile)).put("keyGen", generation)
    }

    /** The generation of the key file this phone holds (0 when it never saw a seal: a key file from before seals existed). */
    fun keyGen(): Long = index.inspect { it.optLong("keyGen", 0) } ?: 0

    /**
     * Why backing up is paused: `start_over` (a Start over that did not finish: deleting began, so the old key must not be put back) or `delete` (a deletion
     * that did not finish). Null when not paused. Only finishing the same action, or turning backing up off, lifts it.
     */
    fun paused(): String? = index.inspect { it.optString("paused", "").ifEmpty { null } }
    /** A password change could not remove the old key file or seal: the next run retries before any other work (the old password may open older copies until then). */
    fun keyCleanup(): Boolean = index.inspect { it.optBoolean("keyCleanup", false) } ?: false
    fun setKeyCleanup(on: Boolean): Boolean = index.update { if (on) it.put("keyCleanup", true) else it.remove("keyCleanup") }

    /**
     * When this phone first saw each well formed foreign key file (by name), for the grace period before an unsealed one is removed. Drive's own modified
     * time is not used for that: whoever plants a file can set it. Bounded to [FOREIGN_SEEN_MAX] names.
     */
    fun foreignSeen(): Map<String, Long> = index.inspect { doc ->
        val o = doc.optJSONObject("foreignSeen") ?: return@inspect emptyMap<String, Long>()
        o.keys().asSequence().associateWith { o.optLong(it) }
    } ?: emptyMap()
    fun setForeignSeen(seen: Map<String, Long>): Boolean = index.update { doc ->
        if (seen.isEmpty()) doc.remove("foreignSeen") else doc.put("foreignSeen", JSONObject().also { o -> seen.entries.take(FOREIGN_SEEN_MAX).forEach { o.put(it.key, it.value) } })
    }

    fun setPaused(reason: String?): Boolean = index.update { if (reason == null) it.remove("paused") else it.put("paused", reason) }

    /** Forgets what was backed up (the account was started over): blobs, uploads in progress, the last backup, references and notices. Keys, device and sequence stay. */
    fun resetBackups(): Boolean = index.update {
        it.put("blobs", JSONObject()).remove("sessions")
        for (key in listOf("last", "refs", "pendingManifest", "left", "alerted", "paused")) it.remove(key)
    }

    /** Turns backing up off on this phone: the keys go with everything resetBackups forgets, and automatic backups are off. The device id and sequence stay. */
    fun clearBackup(): Boolean = index.update {
        for (key in listOf("bmk", "keyFile", "keyGen", "paused", "keyCleanup", "foreignSeen", "keyId", "last", "refs", "pendingManifest", "left", "alerted", "sessions", "autoSince")) it.remove(key)
        it.put("blobs", JSONObject()).put("schedule", ScheduleSettings.OFF)
    }

    /** Drops every blob record: the next run checks Drive again. */
    fun forgetBlobs(): Boolean = index.update { it.put("blobs", JSONObject()) }

}
