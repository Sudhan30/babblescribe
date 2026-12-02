package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Why a restore step could not go on. The screen has a sentence for each; none repeats anything from Drive. */
internal enum class RestoreFailure {
    NOT_OFFERED, NOT_CONNECTED, AUTH, NETWORK, SERVER,
    /** The phone left Wi-Fi for mobile data while recordings were coming and the user had not agreed to that: paused, to be asked again. */
    METERED, NO_BACKUP, NEEDS_PASSWORD, WRONG_PASSWORD, KEY_CHANGED, OUT_OF_MEMORY,
    /** The password opened a key file that a password change has replaced: the new password is needed. */
    PASSWORD_CHANGED,
    /** Far more key files than a real account has: planted. Nothing was decided. */
    KEY_FILES,
    /** A blob the backup names is not in Drive. */
    INCOMPLETE,
    /** A blob that does not match what its manifest says, or that does not open: nothing was written. */
    CORRUPT,
    /** The notes or settings could not be written to this phone. */
    LOCAL,
    /** The chosen backup is no longer in the session (it was listed again or closed). */
    STALE,
}

/** One component of a backup, as its sealed manifest declares it. Every number was checked against the fixed limits before this was built. */
internal class ComponentEntry(val blob: String, val plainSize: Long, val plainSha256: String, val sealedSize: Long, val items: Int, val versions: Boolean)

/** One recording of a backup: its identity and its two blobs. Every number was checked against the fixed limits before this was built. */
internal class RecordingEntry(
    val id: String, val createdAt: Long, val sampleRate: Int, val chunks: Int, val frames: Long, val audio: ComponentEntry, val details: ComponentEntry,
)

/** One committed backup. [id] is the name of its manifest. [recordingsLeftOut] counts manifest entries that were outside the limits and are ignored. */
internal class BackupChoice(
    val id: String, val deviceId: String, val deviceLabel: String, val seq: Long, val createdAt: Long, val appVersion: String,
    val notes: ComponentEntry?, val settings: ComponentEntry?,
    val recordings: List<RecordingEntry> = emptyList(), val recordingsLeftOut: Int = 0,
    /** Connections and flows without keys (G10), when the backup carries them. */
    val routing: ComponentEntry? = null,
) {
    /** The sealed bytes of the recordings, for the picker. */
    val recordingBytes: Long get() = recordings.sumOf { it.audio.sealedSize + it.details.sealedSize }
}

/** What the phone already holds of a recording: enough to tell the same recording from another one with the same id. */
internal data class LocalRecording(val createdAt: Long, val sampleRate: Int, val chunks: Int)

/** One recording being staged: members go in, then [commit] validates them and moves the recording into the library. Closing deletes the staging. */
internal interface RecordingSink : AutoCloseable {
    /** [name] is `<recording id>/<member>`. */
    fun importMember(name: String, plain: ByteArray)

    /** Validates what was staged ([accept] sees its manifest and may throw) and moves it in. Returns how many recordings were added (0 or 1). Throws [IllegalArgumentException] for a recording that is invalid or conflicts with a local one, which is then kept untouched. */
    fun commit(accept: (VoiceRecording) -> Unit): Int
}

/** Where a restore writes. The app writes the notes in one transaction and the settings after; the tests record. */
internal interface RestoreTarget {
    /** All or none: a failure leaves the notes as they were. */
    suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult
    fun applySettings(snapshot: BackupSnapshot): Boolean

    /** Adds the connections and flows of a backup, without keys and with every step held. Returns a sentence without names or addresses, or "". */
    fun applyRouting(snapshot: RoutingBackup.Snapshot): String = ""

    /** Merges the snippets of a settings snapshot (the phone wins a clash). Returns a phrase without a final period that holds no snippet text, or "" when there were none. */
    fun applySnippets(snapshot: BackupSnapshot): String = ""

    /** The identity of the recording [id] on this phone, or null when there is none. */
    fun localRecording(id: String): LocalRecording? = null

    /** A fresh staging for one recording. */
    fun stageRecording(): RecordingSink = throw UnsupportedOperationException("This target holds no recordings")

    /** Whether the active network is metered (mobile data), asked again before each recording. */
    fun onMeteredNetwork(): Boolean = false

    /** Free bytes for a recording on its way in: the smaller of the cache (the sealed download) and the library's volume (the staged copy). */
    fun freeBytes(): Long = Long.MAX_VALUE

    /** An empty file for a sealed blob on its way down (ciphertext only). The caller deletes it. */
    fun scratchFile(): java.io.File = throw UnsupportedOperationException("This target has no scratch space")
}

internal class RepositoryRestoreTarget(
    private val context: android.content.Context,
    private val snippetStore: () -> SnippetStore = { SnippetStore.get(context) },
    private val repository: () -> TranscriptRepository,
) : RestoreTarget {
    override fun applyRouting(snapshot: RoutingBackup.Snapshot): String = RoutingBackup.describe(RoutingBackup.apply(context, snapshot))

    override fun applySnippets(snapshot: BackupSnapshot): String =
        SnippetBackup.googleLine(context, SnippetBackup.restoreInto(snippetStore, snapshot, command = { snippetCommandPhrase(context) }))

    override suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult = repository().importBackup(snapshot.entries, snapshot.versions)
    override fun applySettings(snapshot: BackupSnapshot): Boolean = BackupArchive.applySettings(context.appPrefs(), snapshot.preferences, snapshot.polishing, snapshot.languagePair)

    override fun localRecording(id: String): LocalRecording? {
        val store = VoiceRecordingStore.get(context)
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,128}")) || !store.exists(id)) return null
        return runCatching { store.get(id).let { LocalRecording(it.createdAt, it.sampleRate, it.chunks) } }.getOrNull()
    }

    override fun stageRecording(): RecordingSink {
        val staging = RecordingStaging(VoiceRecordingStore.get(context))
        return object : RecordingSink {
            override fun importMember(name: String, plain: ByteArray) = staging.importMember(name, plain)
            override fun commit(accept: (VoiceRecording) -> Unit): Int = staging.commit("Restored from your Google account", accept)
            override fun close() = staging.close()
        }
    }

    override fun scratchFile(): java.io.File = java.io.File.createTempFile("gdbk-", ".part", context.cacheDir)

    override fun freeBytes(): Long = minOf(context.cacheDir.usableSpace, context.noBackupFilesDir.usableSpace)

    override fun onMeteredNetwork(): Boolean = context.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    companion object {
        /** Download files an interrupted restore left in [directory] (the process was killed): ciphertext only, but possibly gigabytes. */
        fun deleteLeftoverScratch(directory: java.io.File) {
            directory.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("gdbk-") && it.name.endsWith(".part") }.forEach { it.delete() }
        }
    }
}

internal class RestoreSummary(
    val added: Int, val skipped: Int, val conflicts: Int, val settingsApplied: Boolean?, val polishingDropped: Boolean,
    /** What happened to the snippets in the settings (a sentence without snippet text), or "" when the backup had none or settings were not chosen. */
    val snippetsLine: String = "",
    /** What happened to the connections and flows (a sentence without names or addresses), or "" when they were not chosen. */
    val routingLine: String = "",
    /** Recordings added, skipped because the phone has them, kept apart because the phone has another recording with that id, and not restorable. */
    val recordingsAdded: Int = 0, val recordingsSkipped: Int = 0, val recordingsConflicts: Int = 0, val recordingsFailed: Int = 0,
    /** Recordings left because the phone had too little free space for them. */
    val recordingsNoSpace: Int = 0,
    /** Why the recordings step stopped early (the connection dropped, Google needed the account again), after something was already restored; null when it ran to the end. */
    val stoppedBy: RestoreFailure? = null,
    /** The settings carried a `language_pair` object that failed validation and was dropped. */
    val languagePairDropped: Boolean = false,
)

internal sealed interface RestoreResult {
    class Done(val summary: RestoreSummary) : RestoreResult
    class Failed(val reason: RestoreFailure) : RestoreResult
}

/**
 * The backups found in the account, newest first, with the vault that opened them. [close] wipes the keys; the screen closes it when the
 * restore ends or is dismissed. [rollbackWarning] is true when this phone's own newest manifest in Drive is older than the last backup
 * it committed: someone with the Google account may have deleted newer manifests.
 */
internal class BackupSession(private val vault: BackupVault, val choices: List<BackupChoice>, val skipped: Int, val rollbackWarning: Boolean) : AutoCloseable {
    internal fun vault(): BackupVault = vault
    override fun close() = vault.close()
}

internal sealed interface ListResult {
    class Found(val session: BackupSession) : ListResult
    class Failed(val reason: RestoreFailure) : ListResult
}

/**
 * Restoring notes and settings from the Google account (ADR-008 section 6).
 *
 * **Everything in a manifest is untrusted**, even though it opened: whoever knows the password could have written it. The manifest is at most
 * 1 MB and passes the shared JSON check; component names come from a fixed set; blob names, sizes and hashes are checked against fixed shapes
 * and against each other; each blob download is limited to its declared size plus 4 KiB and must match the declared size, SHA-256 and the
 * Drive file's size. Notes then go through the same V3 parser and validators as a file backup.
 *
 * **Nothing is written until everything has been checked:** all chosen blobs are downloaded, opened, hash checked and parsed first. Then the notes
 * are imported in one transaction (all or none) and the settings applied. A repeat restore adds nothing.
 */
internal class GoogleRestore(
    private val index: BackupIndex,
    private val link: GoogleAccountLink,
    private val driveFor: (token: () -> String) -> DriveStore,
    private val target: RestoreTarget,
    private val offered: () -> Boolean = { GoogleBackupAvailability.offered },
    private val lock: Mutex = GoogleBackupLock.mutex,
    /** Opens a key file with the password; replaced in tests to model a phone short of memory. */
    private val openKeyFile: (CharArray, ByteArray) -> BackupVault = { password, file -> BackupVault.openKeyFile(password, file) },
) {
    private val ledger = BackupLedger(index)

    /**
     * Lists the backups in the account. A phone that already holds the key needs no [password]; otherwise the password opens the earliest key
     * file. Argon2id takes seconds: call this off the main thread. The returned session holds the keys until it is closed.
     */
    suspend fun list(password: CharArray?): ListResult = lock.withLock {
        if (!offered()) return ListResult.Failed(RestoreFailure.NOT_OFFERED)
        if (index.account() == null) return ListResult.Failed(RestoreFailure.NOT_CONNECTED)
        val token = when (val access = link.backgroundAccess()) {
            is BackgroundAccess.Token -> access.value
            BackgroundAccess.NeedsUser, BackgroundAccess.NotConnected -> return ListResult.Failed(RestoreFailure.AUTH)
            BackgroundAccess.NetworkProblem, BackgroundAccess.NoPlayServices -> return ListResult.Failed(RestoreFailure.NETWORK)
        }
        val drive = driveFor { token }
        var vault: BackupVault? = null
        try {
            val files = drive.listFiles(null)
            val keyFiles = files.filter { it.name.startsWith(GoogleBackup.KEY_PREFIX) && it.size == BackupVault.KEY_FILE_BYTES.toLong() }
            if (keyFiles.isEmpty()) return ListResult.Failed(RestoreFailure.NO_BACKUP)
            val opening = openVault(drive, keyFiles, password, files)
            vault = opening.vault ?: return ListResult.Failed(when {
                password == null -> RestoreFailure.NEEDS_PASSWORD
                opening.replaced -> RestoreFailure.PASSWORD_CHANGED
                opening.tooMany -> RestoreFailure.KEY_FILES
                opening.unverifiable -> RestoreFailure.SERVER
                else -> RestoreFailure.WRONG_PASSWORD
            })
            currentCoroutineContext().ensureActive()
            val choices = ArrayList<BackupChoice>()
            var skipped = 0
            // Someone with the Google account (but not the key) can plant any number of files: look at the newest few, and at most a fixed
            // number of bytes in all, and count the rest as not opened.
            val listed = files.filter { it.name.startsWith(GoogleBackup.MANIFEST_PREFIX) }.sortedByDescending { GoogleBackup.modifiedMillis(it) ?: 0L }
            skipped += (listed.size - MAX_MANIFESTS).coerceAtLeast(0)
            var budget = MAX_MANIFEST_BYTES_IN_ALL
            for (file in listed.take(MAX_MANIFESTS)) {
                currentCoroutineContext().ensureActive()
                val size = file.size
                if (size == null || size > MAX_MANIFEST_SEALED || size > budget) { skipped++; continue }
                budget -= size
                val choice = try {
                    val out = ByteArrayOutputStream()
                    drive.download(file.id, out, size + 4096)
                    parseManifest(vault, file.name, vault.openManifest(file.name, out.toByteArray()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DriveException) {
                    // Gone or too big is a manifest that cannot be used; a network or server trouble is not a statement about the manifest.
                    if (e.kind != DriveErrorKind.NOT_FOUND && e.kind != DriveErrorKind.TOO_LARGE) throw e
                    null
                } catch (_: IllegalArgumentException) {
                    null // another key, damaged, or not shaped like a manifest
                }
                if (choice == null) skipped++ else choices += choice
            }
            val ordered = choices.sortedWith(compareByDescending<BackupChoice> { it.createdAt }.thenByDescending { it.seq })
            val mine = ledger.deviceId()
            val last = ledger.last()
            val newestOwn = if (mine == null) null else choices.filter { it.deviceId == mine }.maxOfOrNull { it.seq }
            val warning = last != null && (newestOwn == null || newestOwn < last.seq)
            val session = BackupSession(vault, ordered, skipped, warning)
            vault = null
            ListResult.Found(session)
        } catch (e: DriveException) {
            ListResult.Failed(when (e.kind) { DriveErrorKind.AUTH -> RestoreFailure.AUTH; DriveErrorKind.NETWORK -> RestoreFailure.NETWORK; else -> RestoreFailure.SERVER })
        } catch (_: PasswordKeyOutOfMemory) {
            ListResult.Failed(RestoreFailure.OUT_OF_MEMORY)
        } catch (_: OutOfMemoryError) {
            ListResult.Failed(RestoreFailure.OUT_OF_MEMORY)
        } finally {
            vault?.close()
        }
    }

    private class Opening(val vault: BackupVault?, val replaced: Boolean = false, val unverifiable: Boolean = false, val tooMany: Boolean = false)

    /** The vault from this phone's saved key when its key file is in the account, else from a key file that [password] opens and that is in force. */
    private suspend fun openVault(drive: DriveStore, keyFiles: List<DriveFile>, password: CharArray?, files: List<DriveFile>): Opening {
        val saved = ledger.masterKey()
        val savedId = ledger.keyIdHex()
        try {
            if (saved != null && savedId != null && keyFiles.any { it.name == GoogleBackup.KEY_PREFIX + savedId }) return Opening(BackupVault.fromMasterKey(saved))
        } finally {
            saved?.fill(0)
        }
        if (password == null) return Opening(null)
        // The earliest key file is the one every phone should use, but its time can be set by anyone who can write to the folder, so a planted
        // file could make the right password fail: try the first few in order. An out of memory error is not a wrong password and ends it.
        var replaced = false
        val candidates = GoogleKeyFiles.candidates(drive, keyFiles)
        if (candidates.tooMany) return Opening(null, tooMany = true)
        for ((_, bytes) in candidates.files) {
            val opened = try {
                openKeyFile(password, bytes)
            } catch (_: IllegalArgumentException) {
                continue // not this one
            }
            // A key file that a password change replaced can outlive a failed deletion, and its old (possibly leaked) password still opens it:
            // only the key file in force may be used, whatever its age.
            when (GoogleKeyFiles.standing(drive, opened, files, bytes)) {
                GoogleKeyFiles.Standing.IN_FORCE -> return Opening(opened)
                GoogleKeyFiles.Standing.SUPERSEDED -> { opened.close(); replaced = true }
                GoogleKeyFiles.Standing.UNVERIFIABLE -> { opened.close(); return Opening(null, unverifiable = true) }
            }
        }
        return Opening(null, replaced = replaced)
    }

    /** A manifest's JSON as a [BackupChoice], or null if anything in it is outside the limits. */
    private fun parseManifest(vault: BackupVault, name: String, plain: ByteArray): BackupChoice? {
        val text = String(plain, Charsets.UTF_8)
        if (JsonGuard.problem(text, 8) != null) return null
        val json = try { JsonGuard.objectValue(text) } catch (_: JSONException) { return null } catch (_: StackOverflowError) { return null }
        if (json.optInt("v", -1) != 1 || json.optString("key_id") != vault.keyId.toHex()) return null
        val device = json.optString("device_id")
        val seq = json.optLong("seq", -1)
        val created = json.optLong("created_at", -1)
        if (!HEX32.matches(device) || seq < 0 || created !in 0..4_102_444_800_000L) return null
        val label = json.optString("device_label").filter { !it.isISOControl() }.take(80)
        val components = json.optJSONObject("components") ?: return null
        if (components.length() > 16) return null
        val notes = components.optJSONObject(GoogleBackup.KEY_NOTES)?.let { component(it, notes = true) ?: return null }
        val settings = components.optJSONObject(GoogleBackup.KEY_SETTINGS)?.let { component(it, notes = false) ?: return null }
        // A routing entry outside the limits is ignored, not a reason to hide the rest of the backup.
        val routing = components.optJSONObject(GoogleBackup.KEY_ROUTING)?.let { component(it, notes = false)?.takeIf { e -> e.plainSize <= RoutingBackup.MAX_BYTES } }
        var leftOut = 0
        val recordings = ArrayList<RecordingEntry>()
        if (json.has("recordings")) {
            val list = json.optJSONArray("recordings") ?: return null
            if (list.length() > MAX_RECORDINGS) return null
            val ids = HashSet<String>()
            for (i in 0 until list.length()) {
                val entry = list.optJSONObject(i)?.let(::recording)
                if (entry == null || !ids.add(entry.id)) leftOut++ else recordings += entry
            }
        }
        if (notes == null && settings == null && recordings.isEmpty() && routing == null) return null
        return BackupChoice(name, device, label, seq, created, json.optString("app_version").filter { !it.isISOControl() }.take(40), notes, settings, recordings, leftOut, routing)
    }

    /** One recording entry, or null when anything in it is outside the limits or disagrees with the rest (the sizes are functions of the counts). */
    private fun recording(json: JSONObject): RecordingEntry? {
        val id = json.optString("id")
        val created = json.optLong("created_at", -1)
        val rate = json.optInt("sample_rate", -1)
        val chunks = json.optInt("chunks", -1)
        val frames = json.optLong("frames", -1)
        if (!RECORDING_ID.matches(id) || created !in 0..4_102_444_800_000L || rate !in VoiceManifest.SAMPLE_RATES) return null
        if (chunks !in 1..VoiceManifest.MAX_CHUNKS || frames !in 1..chunks.toLong() * rate * 30) return null
        return try {
            val audio = blobEntry(json.optJSONObject("audio") ?: return null) ?: return null
            val details = blobEntry(json.optJSONObject("details") ?: return null) ?: return null
            if (audio.plainSize != RecordingFrames.audioSize(chunks, frames) || audio.sealedSize != SealedStream.sealedSize(audio.plainSize)) return null
            if (details.plainSize !in 1..RecordingFrames.MAX_DETAILS_BYTES || details.sealedSize != SealedStream.sealedSize(details.plainSize)) return null
            RecordingEntry(id, created, rate, chunks, frames, audio, details)
        } catch (_: IllegalArgumentException) {
            null // a size no blob can have
        }
    }

    private fun blobEntry(json: JSONObject): ComponentEntry? {
        val blob = json.optString("blob")
        val sha = json.optString("plain_sha256")
        val plain = json.optLong("plain_size", -1)
        val sealed = json.optLong("sealed_size", -1)
        if (!BLOB_NAME.matches(blob) || !SHA256_HEX.matches(sha) || plain < 0 || sealed < 0) return null
        return ComponentEntry(blob, plain, sha, sealed, 0, false)
    }

    private fun component(json: JSONObject, notes: Boolean): ComponentEntry? {
        val blob = json.optString("blob")
        val plainSize = json.optLong("plain_size", -1)
        val sealedSize = json.optLong("sealed_size", -1)
        val sha = json.optString("plain_sha256")
        val items = json.optInt("items", -1)
        if (!BLOB_NAME.matches(blob) || !SHA256_HEX.matches(sha) || plainSize !in 0..BackupArchive.MAX_BYTES.toLong()) return null
        if (items !in 0..(if (notes) BackupArchive.MAX_ENTRIES else 100)) return null
        // The sealed size is a function of the plain size (padding, header, tags); a manifest that disagrees is lying about one of them.
        val padded = ((plainSize + 4 + GoogleBackupFormat.PAD_BYTES - 1) / GoogleBackupFormat.PAD_BYTES) * GoogleBackupFormat.PAD_BYTES
        if (sealedSize != SealedStream.sealedSize(padded)) return null
        return ComponentEntry(blob, plainSize, sha, sealedSize, items, json.optBoolean("versions", false))
    }

    /**
     * Restores [choice] from [session]: the notes, the settings, or both. Returns [RestoreFailure.CORRUPT] or [RestoreFailure.INCOMPLETE] with
     * nothing written if any chosen blob is missing, does not open, or does not match its manifest.
     */
    suspend fun restore(
        session: BackupSession, choice: BackupChoice, notes: Boolean, settings: Boolean, recordings: Boolean = false,
        /** False: the user has not agreed to mobile data, so the restore pauses before a recording if the phone is on a metered network. */
        allowMobileData: Boolean = true,
        /** Connections and flows without keys, when the backup has them. */
        routing: Boolean = false,
    ): RestoreResult = lock.withLock {
        if (!offered()) return RestoreResult.Failed(RestoreFailure.NOT_OFFERED)
        if (choice !in session.choices) return RestoreResult.Failed(RestoreFailure.STALE)
        val wantNotes = if (notes) choice.notes else null
        val wantSettings = if (settings) choice.settings else null
        val wantRouting = if (routing) choice.routing else null
        val wantRecordings = if (recordings) choice.recordings else emptyList()
        if (wantNotes == null && wantSettings == null && wantRecordings.isEmpty() && wantRouting == null) return RestoreResult.Failed(RestoreFailure.STALE)
        val token = when (val access = link.backgroundAccess()) {
            is BackgroundAccess.Token -> access.value
            BackgroundAccess.NeedsUser, BackgroundAccess.NotConnected -> return RestoreResult.Failed(RestoreFailure.AUTH)
            BackgroundAccess.NetworkProblem, BackgroundAccess.NoPlayServices -> return RestoreResult.Failed(RestoreFailure.NETWORK)
        }
        val drive = driveFor { token }
        val documents = ArrayList<ByteArray>()
        try {
            val blobs = drive.listFiles(GoogleBackup.BLOB_PREFIX)
            // 1. Download, open, check and parse everything. No write yet.
            val notesSnapshot = wantNotes?.let { load(drive, session.vault(), blobs, it, GoogleBackupFormat.COMPONENT_NOTES, documents) ?: return failureOf(blobs, it) }
            val settingsSnapshot = wantSettings?.let { load(drive, session.vault(), blobs, it, GoogleBackupFormat.COMPONENT_SETTINGS, documents) ?: return failureOf(blobs, it) }
            // Untrusted like everything else: parsed and checked now, so a bad document stops the restore before anything is written.
            val routingSnapshot = wantRouting?.let { entry ->
                loadWith(drive, session.vault(), blobs, entry, GoogleBackupFormat.COMPONENT_ROUTING, documents) { RoutingBackup.parse(it) } ?: return failureOf(blobs, entry)
            }
            currentCoroutineContext().ensureActive()
            // 2. Write. Notes in one transaction; then the settings.
            var imported = BackupImportResult(0, 0, 0)
            if (notesSnapshot != null) {
                imported = try {
                    target.importNotes(notesSnapshot)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return RestoreResult.Failed(RestoreFailure.LOCAL)
                }
            }
            val applied = settingsSnapshot?.let { s -> try { target.applySettings(s) } catch (e: CancellationException) { throw e } catch (_: Exception) { false } }
            val routingLine = routingSnapshot?.let { r -> try { target.applyRouting(r) } catch (e: CancellationException) { throw e } catch (_: Exception) { "Your connections could not be restored" } }.orEmpty()
            val snippetsLine = settingsSnapshot?.let { s -> try { target.applySnippets(s) } catch (e: CancellationException) { throw e } catch (_: Exception) { "Your snippets could not be restored" } }.orEmpty()
            // 3. The recordings, one at a time: each is staged, checked and moved in on its own, so an interruption keeps what arrived and a
            //    repeat restore skips it.
            val tally = IntArray(RecordingOutcome.values().size)
            var stoppedBy: RestoreFailure? = null
            try {
                for (entry in wantRecordings) {
                    currentCoroutineContext().ensureActive()
                    // Wi-Fi can drop during a long restore: ask again rather than spend mobile data nobody agreed to.
                    if (!allowMobileData && (try { target.onMeteredNetwork() } catch (e: CancellationException) { throw e } catch (_: Exception) { false })) {
                        if (notesSnapshot == null && settingsSnapshot == null && tally[RecordingOutcome.ADDED.ordinal] == 0) return RestoreResult.Failed(RestoreFailure.METERED)
                        stoppedBy = RestoreFailure.METERED
                        break
                    }
                    tally[restoreRecording(drive, session.vault(), blobs, entry).ordinal]++
                }
            } catch (e: DriveException) {
                val reason = when (e.kind) { DriveErrorKind.AUTH -> RestoreFailure.AUTH; DriveErrorKind.NETWORK -> RestoreFailure.NETWORK; else -> RestoreFailure.SERVER }
                // Nothing at all arrived (no notes, no settings, no recording): that is a failure. Otherwise say truthfully what did.
                if (notesSnapshot == null && settingsSnapshot == null && tally[RecordingOutcome.ADDED.ordinal] == 0) return RestoreResult.Failed(reason)
                stoppedBy = reason
            }
            RestoreResult.Done(RestoreSummary(
                imported.added, imported.skipped, imported.conflicts, applied, settingsSnapshot?.polishingDropped == true, snippetsLine, routingLine,
                tally[RecordingOutcome.ADDED.ordinal], tally[RecordingOutcome.SKIPPED.ordinal], tally[RecordingOutcome.CONFLICT.ordinal], tally[RecordingOutcome.FAILED.ordinal],
                tally[RecordingOutcome.NO_SPACE.ordinal], stoppedBy, settingsSnapshot?.languagePairDropped == true,
            ))
        } catch (_: OutOfMemoryError) {
            RestoreResult.Failed(RestoreFailure.OUT_OF_MEMORY) // a large blob on a phone short of memory: nothing was written
        } catch (e: DriveException) {
            RestoreResult.Failed(when (e.kind) {
                DriveErrorKind.AUTH -> RestoreFailure.AUTH
                DriveErrorKind.NETWORK -> RestoreFailure.NETWORK
                DriveErrorKind.TOO_LARGE, DriveErrorKind.NOT_FOUND -> RestoreFailure.CORRUPT
                else -> RestoreFailure.SERVER
            })
        } finally {
            documents.forEach { it.fill(0) }
        }
    }

    private enum class RecordingOutcome { ADDED, SKIPPED, CONFLICT, FAILED, NO_SPACE }

    /**
     * One recording: skipped when the phone already holds it, kept apart when the phone holds another recording with its id. Otherwise
     * both blobs are downloaded to a scratch file (sealed bytes only), opened chunk by chunk into a staging, and only a recording that
     * passes [VoiceManifest.validate] and [VoiceManifest.verifyStaged] is moved into the library.
     */
    private suspend fun restoreRecording(drive: DriveStore, vault: BackupVault, blobs: List<DriveFile>, entry: RecordingEntry): RecordingOutcome {
        val local = try { target.localRecording(entry.id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (local != null) {
            return if (local == LocalRecording(entry.createdAt, entry.sampleRate, entry.chunks)) RecordingOutcome.SKIPPED else RecordingOutcome.CONFLICT
        }
        // The sealed download and the staged copy are both on the phone at once: about twice the recording, and a margin.
        val free = try { target.freeBytes() } catch (e: CancellationException) { throw e } catch (_: Exception) { Long.MAX_VALUE }
        if (free < 2 * entry.audio.sealedSize + entry.details.sealedSize + MIN_FREE_MARGIN) return RecordingOutcome.NO_SPACE
        val audioCopies = candidates(blobs, entry.audio)
        val detailsCopies = candidates(blobs, entry.details)
        if (audioCopies.isEmpty() || detailsCopies.isEmpty()) return RecordingOutcome.FAILED
        // Every copy of a blob name is tried (an older copy that could not be deleted can sit beside the good one), each attempt in a fresh staging.
        for (details in detailsCopies) for (audio in audioCopies) {
            try {
                return stageRecording(drive, vault, entry, audio, details)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveException) {
                if (e.kind == DriveErrorKind.NOT_FOUND || e.kind == DriveErrorKind.TOO_LARGE) continue
                throw e
            } catch (_: IllegalArgumentException) {
                // Not authentic, not what the manifest says, invalid, or in conflict with a recording of this phone (which stays as it is): try the next copy.
            } catch (_: java.io.IOException) {
                // The recording could not be written here.
            } catch (_: java.security.GeneralSecurityException) {
                // Does not open.
            }
        }
        return RecordingOutcome.FAILED
    }

    private suspend fun stageRecording(drive: DriveStore, vault: BackupVault, entry: RecordingEntry, audio: DriveFile, details: DriveFile): RecordingOutcome {
        target.stageRecording().use { sink ->
            openFrames(drive, vault, details, entry.details, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, RecordingFrames.DETAILS_NAME, RecordingFrames.MAX_DETAILS_FRAMES) { name, data ->
                sink.importMember("${entry.id}/$name", data)
            }
            var segments = 0
            openFrames(drive, vault, audio, entry.audio, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, RecordingFrames.AUDIO_NAME, entry.chunks) { name, data ->
                require(name.removePrefix("audio-").toInt() < entry.chunks) { "A segment beyond the recording" }
                segments++
                sink.importMember("${entry.id}/$name", data)
            }
            require(segments == entry.chunks) { "The recording is missing segments" }
            val added = sink.commit { record ->
                require(record.id == entry.id && record.createdAt == entry.createdAt && record.sampleRate == entry.sampleRate &&
                    record.chunks == entry.chunks && record.frames == entry.frames) { "The recording does not match its backup entry" }
            }
            return if (added > 0) RecordingOutcome.ADDED else RecordingOutcome.SKIPPED
        }
    }

    /**
     * Downloads [file] (resuming a broken download by range) into a scratch file, opens it chunk by chunk and hands every frame to
     * [onFrame]. The plaintext must be exactly the size and SHA-256 [entry] declares. The scratch file is deleted on every way out.
     */
    private suspend fun openFrames(
        drive: DriveStore, vault: BackupVault, file: DriveFile, entry: ComponentEntry, component: Int, allowed: Regex, maxFrames: Int,
        onFrame: (String, ByteArray) -> Unit,
    ) {
        val scratch = target.scratchFile()
        try {
            downloadTo(drive, file.id, scratch, entry.sealedSize)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val reader = RecordingFrames.Reader(allowed, maxFrames, onFrame)
            val sink = object : java.io.OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    digest.update(b, off, len)
                    total += len
                    reader.write(b, off, len)
                }
            }
            scratch.inputStream().buffered().use { vault.openBlob(component, entry.blob, it, sink, entry.plainSize) }
            reader.finish()
            require(total == entry.plainSize && MessageDigest.isEqual(digest.digest(), entry.plainSha256.hexToBytes())) { "The blob does not match its manifest" }
        } finally {
            scratch.delete()
        }
    }

    /** Downloads exactly [size] bytes of [id] into [file]. A download that breaks after some bytes continues by range from the last byte that arrived. */
    private suspend fun downloadTo(drive: DriveStore, id: String, file: java.io.File, size: Long) {
        var attempts = 0
        while (true) {
            val have = file.length()
            if (have == size) return
            require(have < size) { "The download is longer than declared" }
            try {
                java.io.FileOutputStream(file, true).use { out ->
                    drive.download(id, out, size - have + 4096, if (have == 0L) null else have until size + 4096)
                }
            } catch (e: DriveException) {
                // Only a break after bytes arrived can continue, and only while it makes progress.
                if (e.kind != DriveErrorKind.PARTIAL || e.bytesWritten <= 0 || ++attempts > MAX_DOWNLOAD_RESUMES) throw e
                continue
            }
            require(file.length() == size) { "The download is not the declared size" }
        }
    }

    private fun failureOf(blobs: List<DriveFile>, entry: ComponentEntry): RestoreResult =
        RestoreResult.Failed(if (blobs.none { it.name == entry.blob }) RestoreFailure.INCOMPLETE else RestoreFailure.CORRUPT)

    /** One blob as a validated snapshot, or null when it is missing, the wrong size or does not match its manifest entry. */
    private suspend fun load(
        drive: DriveStore, vault: BackupVault, blobs: List<DriveFile>, entry: ComponentEntry, component: Int, documents: MutableList<ByteArray>,
    ): BackupSnapshot? = loadWith(drive, vault, blobs, entry, component, documents) { BackupArchive.parseDocument(it) }

    /** Like [load] for any document: [parse] turns the checked bytes into the result, or throws for bytes that are not one. */
    private suspend fun <T> loadWith(
        drive: DriveStore, vault: BackupVault, blobs: List<DriveFile>, entry: ComponentEntry, component: Int, documents: MutableList<ByteArray>,
        parse: (ByteArray) -> T,
    ): T? {
        // Every file of that name and size is tried: an older copy that Drive kept (the delete failed) must not hide the good one.
        for (file in candidates(blobs, entry)) {
            currentCoroutineContext().ensureActive()
            // Sized once so a blob of up to 32 MB is not copied again and again while it grows.
            val out = ByteArrayOutputStream(entry.sealedSize.toInt().coerceIn(32, 40 * 1024 * 1024))
            drive.download(file.id, out, entry.sealedSize + 4096)
            val sealed = out.toByteArray()
            if (sealed.size.toLong() != entry.sealedSize) continue
            val document = try {
                vault.openSmall(component, entry.blob, sealed, maxPlainBytes = entry.plainSize.toInt())
            } catch (_: IllegalArgumentException) {
                continue
            }
            documents += document
            if (document.size.toLong() != entry.plainSize || !MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(document), entry.plainSha256.hexToBytes())) continue
            return try { parse(document) } catch (_: IllegalArgumentException) { null } catch (_: JSONException) { null }
        }
        return null
    }

    private fun candidates(blobs: List<DriveFile>, entry: ComponentEntry): List<DriveFile> = blobs.filter { it.name == entry.blob && it.size == entry.sealedSize }

    companion object {
        /** More than a 1 MB manifest can list; the limit of ADR-008 section 6. */
        private const val MAX_RECORDINGS = 20_000
        private const val MAX_DOWNLOAD_RESUMES = 50
        /** Free space kept beyond a recording's own need. */
        private const val MIN_FREE_MARGIN = 64L * 1024 * 1024
        /** Manifests looked at in a listing, and the most sealed bytes downloaded for them in all. */
        private const val MAX_MANIFESTS = 100
        private const val MAX_MANIFEST_BYTES_IN_ALL = 64L * 1024 * 1024
        private val RECORDING_ID = Regex("[A-Za-z0-9_-]{1,128}")
        private val HEX32 = Regex("[0-9a-f]{32}")
        private val SHA256_HEX = Regex("[0-9a-f]{64}")
        private val BLOB_NAME = Regex("B-[0-9a-f]{32}")
        private val MAX_MANIFEST_SEALED = SealedStream.sealedSize(GoogleBackupFormat.MAX_MANIFEST_BYTES + 4L + GoogleBackupFormat.PAD_BYTES)
    }
}
