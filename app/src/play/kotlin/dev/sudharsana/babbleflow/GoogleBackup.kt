package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant

/** One process wide lock: a backup run, and (later) restore, Clear history and Disconnect take it (ADR-008 section 7). */
internal object GoogleBackupLock {
    val mutex = Mutex()
}

/** A component's plaintext document. [document] is wiped by the engine when it is done with it. */
internal class BackupPart(
    val component: Int, val key: String, val document: ByteArray, val items: Int, val versions: Boolean,
    /**
     * The document could not be made whole (the snippets file cannot be read): do not upload [document]; the new backup names the same component
     * as the previous one, if that is still in Drive. Otherwise the run ends `LOCAL`. Else after three runs no backup would hold the snippets.
     */
    val reuseLast: Boolean = false,
    /** Why: `unreadable` (the file cannot be read) or `unfit` (the snippets fail the export rules, too many or too large). Only the words shown to the user differ. */
    val reuseReason: String = REASON_UNREADABLE,
) {
    companion object {
        const val REASON_UNREADABLE = "unreadable"
        const val REASON_UNFIT = "unfit"
    }
}

/** Where the plaintext of a backup comes from. The app reads the notes and settings; the tests give fixed documents. */
internal interface BackupSource {
    suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart>

    /** The saved recordings that may be backed up, newest first: never one still recording or restoring, never a private take. */
    suspend fun recordings(): List<BackupRecording> = emptyList()

    /** The connections and flows document without keys (component 5), or null when this source has none. Asked for only when the user chose it. */
    suspend fun routing(): BackupPart? = null
}

/**
 * How a run ended. [code] is `OK`, or a short code for the index and the notification rule: `AUTH`, `QUOTA`, `NETWORK`, `SERVER`,
 * `KEY_CHANGED`, `KEY_FILES` (far too many files under the key name: planted), `TOO_LARGE`, `LOCAL` (a note or setting could not be read or is invalid), `INTERNAL` (anything unexpected), `NOT_SET_UP`,
 * `NO_PLAY_SERVICES`, `NOT_OFFERED` (this build does not offer backing up), `CONTINUE` (the run's time ran out part way through the
 * recordings: what is complete was committed and the next run continues). [recorded] is true when the account link already wrote it to the run log.
 */
internal class RunResult(
    val code: String, val bytesUploaded: Long = 0, val recorded: Boolean = false, val manifest: String? = null,
    /** Recordings that are not in the backup yet and will be continued (`CONTINUE`). */
    val remaining: Int = 0,
    /** Recordings left out of this run because they could not be read or changed while they were read. */
    val skipped: Int = 0,
    /**
     * Set when the Settings in this backup are not today's because the snippets file could not be read: `frozen:<millis>` (the Settings are those of the
     * backup made at that time) or `left_out` (there were none to keep, so the backup holds the notes without Settings). Null otherwise.
     */
    val settingsNote: String? = null,
)

internal enum class SetUpResult { DONE, WRONG_PASSWORD, NOT_CONNECTED, NOT_OFFERED, AUTH, NETWORK, SERVER, OUT_OF_MEMORY, STORAGE,
    /** The password opened a key file that a password change has replaced: use the new password. */
    PASSWORD_CHANGED,
    /** Far more key files than a real account has: planted. Nothing was decided or changed. */
    KEY_FILES }

/**
 * Backing up notes and settings to the hidden Drive folder (ADR-008 sections 5 and 7). Everything uploaded is sealed on the phone
 * first ([BackupVault]); Drive sees only sizes and times.
 *
 * **A run never corrupts the previous backup.** Blobs are uploaded first, each checked against Drive's size and MD5, then every
 * referenced blob is checked to exist, and only then is the new sealed manifest uploaded and read back. Until that read back
 * succeeds the older manifests and their blobs are untouched; if the run stops at any step, they still restore.
 *
 * **Incremental:** a blob is named by a keyed hash of the device, the component and the document's SHA-256, so an unchanged document
 * has the same name and is not uploaded again.
 */
internal class GoogleBackup(
    private val index: BackupIndex,
    private val link: GoogleAccountLink,
    private val source: BackupSource,
    private val driveFor: (token: () -> String) -> DriveStore,
    private val deviceLabel: String,
    private val appVersion: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val lock: Mutex = GoogleBackupLock.mutex,
    /** Whether this build offers backing up. The screen checks it too; this is the engine's own gate, so no other caller (the worker) can run a backup in a build that does not offer it. */
    private val offered: () -> Boolean = { GoogleBackupAvailability.offered },
    private val newVault: (SecureRandom) -> BackupVault = { BackupVault.create(it) },
    /** How long one run may keep uploading recordings (WorkManager allows 10 minutes; ADR-008 section 7). */
    private val sliceMillis: Long = SLICE_MS,
    /** How long setting up waits for Play services to hand out a token. A token request that never answers must not keep the dialog busy forever. */
    private val tokenTimeoutMillis: Long = TOKEN_TIMEOUT_MS,
) {
    private val ledger = BackupLedger(index, random)
    /** When this run stops starting new parts, and how many parts it has served (the first always goes). */
    private var deadline = Long.MAX_VALUE
    private var servedParts = 0

    fun isSetUp(): Boolean = ledger.isSetUp()
    fun last(): LastBackup? = ledger.last()
    fun includeVersions(): Boolean = ledger.includeVersions()
    fun includeSettings(): Boolean = ledger.includeSettings()
    fun includeRecordings(): Boolean = ledger.includeRecordings()
    fun includeRouting(): Boolean = ledger.includeRouting()
    fun setIncludeRouting(on: Boolean): Boolean = ledger.setIncludeRouting(on)
    fun recordingsLeft(): Int = ledger.recordingsLeft()
    /** Why the Settings in the latest backup are not today's (see [RunResult.settingsNote]), or null. */
    fun settingsNote(): String? = ledger.settingsNote()
    /** `start_over` or `delete` while an unfinished Start over or deletion pauses backing up, else null. */
    fun paused(): String? = ledger.paused()
    fun schedule(): ScheduleSettings = ledger.schedule()
    fun setSchedule(settings: ScheduleSettings): Boolean = ledger.setSchedule(settings, clock())

    /**
     * After an automatic run: tells the user once if the rule in [BackupAlert] says so, and forgets an earlier notice once a run is good.
     * [notify] shows it (the worker passes the real notification; tests pass a recorder). Returns the code notified, or null.
     */
    fun afterScheduledRun(notify: (String) -> Boolean, clear: () -> Unit = {}): String? {
        val runs = index.runs()
        val latest = runs.lastOrNull()?.code
        if (latest == "OK" || latest == "CONTINUE") {
            if (ledger.alerted() != null) { ledger.setAlerted(null); clear() }
            return null
        }
        val settings = ledger.schedule()
        val code = BackupAlert.due(runs, settings.automatic, clock(), listOfNotNull(ledger.last()?.atMillis, ledger.autoSince()).maxOrNull(), ledger.alerted()) ?: return null
        if (notify(code)) { ledger.setAlerted(code); return code }
        return null
    }
    fun setComponents(includeVersions: Boolean, includeSettings: Boolean, includeRecordings: Boolean? = null): Boolean =
        ledger.setComponents(includeVersions, includeSettings, includeRecordings)

    // --- Setting up ---

    /**
     * Makes the backup password's key file, or opens the one that is already in the account. The first phone creates the master key and
     * uploads `K-<key id>`; a later phone enters the same password and shares the key. Argon2id takes seconds: call this off the main
     * thread. Nothing is kept unless it all works.
     */
    suspend fun setUp(password: CharArray, includeVersions: Boolean, includeSettings: Boolean): SetUpResult = lock.withLock {
        if (!offered()) return SetUpResult.NOT_OFFERED
        if (index.account() == null) return SetUpResult.NOT_CONNECTED
        val access = kotlinx.coroutines.withTimeoutOrNull(tokenTimeoutMillis) { link.backgroundAccess() } ?: return SetUpResult.NETWORK
        val token = when (access) {
            is BackgroundAccess.Token -> access.value
            BackgroundAccess.NeedsUser, BackgroundAccess.NotConnected -> return SetUpResult.AUTH
            BackgroundAccess.NetworkProblem, BackgroundAccess.NoPlayServices -> return SetUpResult.NETWORK
        }
        val drive = driveFor { token }
        // The master key lives in this vault from the moment it is made until the keys are saved; every way out closes it.
        var vault: BackupVault? = null
        try {
            val existing = drive.listFiles(KEY_PREFIX)
            var chosen = earliestKey(existing)
            // The earliest key file is the one to use, but its time can be set by anyone who can write to the folder: every key file whose
            // header fits its own name is tried (a bounded number) before the password is called wrong, so junk cannot hide the real one.
            var candidateFiles = existing
            var keyFile: ByteArray? = null
            var keyGen = 0L
            if (chosen == null) {
                val created = newVault(random)
                vault = created
                val sealedKey = try {
                    created.createKeyFile(password, random)
                } catch (_: PasswordKeyOutOfMemory) {
                    return SetUpResult.OUT_OF_MEMORY
                }
                val (ours, oursSeal) = GoogleKeyFiles.upload(drive, created, sealedKey, 1)
                // Two phones can set up at the same moment and each make a key. The earliest key file wins, on both: the later one deletes
                // its own and takes the earliest one's key instead (the password must open it).
                val winner = earliestKey(drive.listFiles(KEY_PREFIX))
                if (winner != null && winner.id != ours.id) {
                    runCatching { drive.delete(ours.id) }
                    runCatching { drive.delete(oursSeal.id) }
                    created.close()
                    vault = null
                    chosen = winner
                    candidateFiles = listOf(winner)
                } else {
                    keyFile = sealedKey
                    keyGen = 1
                }
            }
            if (chosen != null) {
                var replaced = false
                val candidates = GoogleKeyFiles.candidates(drive, candidateFiles)
                if (candidates.tooMany) return SetUpResult.KEY_FILES
                for ((_, downloaded) in candidates.files) {
                    try {
                        val opened = BackupVault.openKeyFile(password, downloaded)
                        // A key file that a password change replaced still opens with the old password if its deletion failed: never use it.
                        when (GoogleKeyFiles.standing(drive, opened, drive.listFiles(null), downloaded)) {
                            GoogleKeyFiles.Standing.IN_FORCE -> { vault = opened; keyFile = downloaded; break }
                            GoogleKeyFiles.Standing.SUPERSEDED -> { opened.close(); replaced = true }
                            GoogleKeyFiles.Standing.UNVERIFIABLE -> { opened.close(); return SetUpResult.SERVER }
                        }
                    } catch (_: IllegalArgumentException) {
                        // not this one
                    } catch (_: PasswordKeyOutOfMemory) {
                        return SetUpResult.OUT_OF_MEMORY
                    }
                }
                if (vault == null) return if (replaced) SetUpResult.PASSWORD_CHANGED else SetUpResult.WRONG_PASSWORD
                // The key file in force is the one with an authentic seal (a stranger's file with a copied header has none). A key file from before
                // seals existed gets one now, since this phone holds the key and the password just opened it.
                val authentic = GoogleKeyFiles.best(GoogleKeyFiles.authentic(drive, vault!!, drive.listFiles(null)))
                if (authentic != null) {
                    keyFile = authentic.bytes
                    keyGen = authentic.generation
                } else {
                    drive.uploadBytes(GoogleKeyFiles.sealName(vault!!), vault!!.sealKeyFile(keyFile!!, 1))
                    keyGen = 1
                }
            }
            val master = vault!!.exportMasterKey()
            try {
                if (!ledger.setUp(master, keyFile!!, vault.keyId, includeVersions, includeSettings, keyGen)) return SetUpResult.STORAGE
            } finally {
                master.fill(0)
            }
            return SetUpResult.DONE
        } catch (e: DriveException) {
            return when (e.kind) {
                DriveErrorKind.AUTH -> SetUpResult.AUTH
                DriveErrorKind.NETWORK -> SetUpResult.NETWORK
                else -> SetUpResult.SERVER
            }
        } finally {
            vault?.close()
        }
    }

    /** The key file that was made first (by Drive's time, then by name): the one every phone must end up using. */
    private fun earliestKey(files: List<DriveFile>): DriveFile? = keyFilesByAge(files).firstOrNull()

    private fun keyFilesByAge(files: List<DriveFile>): List<DriveFile> = files.filter { it.size == BackupVault.KEY_FILE_BYTES.toLong() }
        .sortedWith(compareBy({ modifiedMillis(it) ?: Long.MAX_VALUE }, { it.name }))

    // --- A run ---

    /** Runs one backup. Cancelling it leaves the upload in progress saved, so the next run continues it. */
    suspend fun run(): RunResult = lock.withLock {
        if (!offered()) return RunResult("NOT_OFFERED", recorded = true)
        // A Start over or a deletion that did not finish: the old key must not be put back, and nothing is uploaded, until it is finished.
        if (ledger.paused() != null) { index.recordRun("PAUSED", 0, 0); return RunResult("PAUSED", recorded = true) }
        val started = clock()
        deadline = started + sliceMillis
        servedParts = 0
        val result = try {
            runLocked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveException) {
            RunResult(codeFor(e))
        } catch (_: BackupTooLarge) {
            RunResult("TOO_LARGE")
        } catch (_: OutOfMemoryError) {
            RunResult("TOO_LARGE")
        } catch (_: BackupFailure) {
            RunResult("LOCAL") // a note's versions could not be read
        } catch (_: IllegalArgumentException) {
            RunResult("LOCAL") // a note or setting that does not pass the backup rules
        } catch (_: Exception) {
            RunResult("INTERNAL") // nothing escapes: the run log and the screen always get a result
        }
        if (!result.recorded) index.recordRun(result.code, result.bytesUploaded, clock() - started)
        result
    }

    private fun codeFor(e: DriveException) = when (e.kind) {
        DriveErrorKind.AUTH -> "AUTH"
        DriveErrorKind.QUOTA -> "QUOTA"
        DriveErrorKind.NETWORK -> "NETWORK"
        else -> "SERVER"
    }

    private suspend fun runLocked(): RunResult {
        val master = ledger.masterKey() ?: return RunResult("NOT_SET_UP")
        val deviceId = ledger.deviceId() ?: return RunResult("NOT_SET_UP")
        val keyFile = ledger.keyFile()
        val vault = try { BackupVault.fromMasterKey(master) } finally { master.fill(0) }
        vault.use {
            val access = link.backgroundAccess()
            val first = when (access) {
                is BackgroundAccess.Token -> access.value
                BackgroundAccess.NeedsUser -> return RunResult("AUTH", recorded = true)
                BackgroundAccess.NetworkProblem -> return RunResult("NETWORK", recorded = true)
                BackgroundAccess.NoPlayServices -> return RunResult("NO_PLAY_SERVICES", recorded = true)
                BackgroundAccess.NotConnected -> return RunResult("AUTH")
            }
            var token = first
            val drive = driveFor { token }
            try {
                return commit(vault, deviceId, keyFile, drive)
            } catch (e: DriveException) {
                if (e.kind != DriveErrorKind.AUTH) throw e
                // A 401 once: drop the cached token, ask again, and go through the whole run again (every step can be repeated).
                link.tokenRefused(token)
                val again = link.backgroundAccess() as? BackgroundAccess.Token ?: return RunResult("AUTH")
                token = again.value
                return commit(vault, deviceId, keyFile, drive)
            }
        }
    }

    private suspend fun commit(vault: BackupVault, deviceId: String, keyFile: ByteArray?, drive: DriveStore): RunResult {
        val keyName = KEY_PREFIX + vault.keyId.toHex()
        var files = drive.listFiles(null)
        currentCoroutineContext().ensureActive()

        // 1. The key file. A key file's header is public, so a file is believed only with a seal made from the master key (GoogleKeyFiles). The one in
        //    force is the highest authentic generation: another phone's password change is adopted, an older or planted one is not. When nothing
        //    authentic at least as new as ours is there, ours goes back (uploaded first, then the others are removed). Another key id and none of
        //    ours: the account was started over elsewhere.
        val named = files.filter { it.name == keyName }
        val mine = keyFile
        val ledgerGen = ledger.keyGen()
        val inspection = GoogleKeyFiles.inspect(drive, vault, files)
        // More key files or seals than were looked at (planted in bulk): nothing is decided or deleted from a partial look; the run stops and tries again.
        if (inspection.incomplete) {
            // The files that are provably not ours go (a bounded number per run), so later runs make progress; the user is told, because the
            // run cannot do anything else until the folder is cleared.
            for (id in inspection.fake.take(MAX_FAKE_DELETES_PER_RUN)) deleteQuietly(drive, id)
            return RunResult("KEY_FILES")
        }
        val best = GoogleKeyFiles.best(inspection.authentic)
        // This phone's generation never goes down (re-audit R1): the same bytes under a lower generation (the seal was deleted and another phone
        // sealed them again at 1) are not "in force"; this phone's copy goes back at its own generation, so a replayed old pair cannot win a tie.
        val inForce = best != null && (mine == null || ledgerGen == 0L || (MessageDigest.isEqual(best.bytes, mine) && best.generation >= ledgerGen) ||
            GoogleKeyFiles.beats(best.generation, best.bytes, ledgerGen, mine))
        if (best != null && inForce) {
            if (mine == null || !MessageDigest.isEqual(best.bytes, mine) || ledgerGen != best.generation) ledger.setKeyFile(best.bytes, best.generation)
            // Anything else under these names (an older pair, a planted file) would be found first by a new phone: it goes, best effort.
            // Only files that were checked and are fake or older are removed.
            sweepKeyFiles(drive, files.filter { it.id in inspection.examined && it.id != best.keyFile.id && it.id != best.seal.id })
            // Key files under other names. Provably junk ones go (right size but the header does not parse, or names another key id than the file's
            // own name). A well formed foreign key file is left alone, sealed or not: it can be another phone's setup in progress, a setup race or a
            // legacy file. Only when a new phone would give up (more well formed key files than it will try, GoogleKeyFiles.MAX_OPEN_TRIES) are the
            // ones with no seal of their own removed as well, if this phone first saw them more than a week ago (its own clock: a planter can set
            // Drive's modified time), a few hundred per run, so the count comes back under the limit within a few runs. A file of another size is
            // never judged (a later format would look like that). A seal counts only at its exact size.
            val others = files.filter { it.name.startsWith(KEY_PREFIX) && it.name != keyName && it.size == BackupVault.KEY_FILE_BYTES.toLong() }
            if (others.size > STRAY_CEILING) return RunResult("KEY_FILES")
            val sealedIds = files.filter { it.name.startsWith(GoogleKeyFiles.AUTH_PREFIX) && it.size == BackupVault.KEY_SEAL_BYTES.toLong() }
                .map { it.name.removePrefix(GoogleKeyFiles.AUTH_PREFIX) }.toSet()
            val now = clock()
            val seenBefore = ledger.foreignSeen()
            val seen = HashMap<String, Long>()
            var removed = 0
            val wellFormed = ArrayList<DriveFile>()
            for (stray in others) {
                currentCoroutineContext().ensureActive()
                val id = BackupVault.keyFileKeyIdOrNull(GoogleKeyFiles.fetchKeyFile(drive, stray))
                val junk = id == null || KEY_PREFIX + id.toHex() != stray.name
                if (junk) { if (removed < STRAY_DELETES_PER_RUN && deleteQuietly(drive, stray.id)) removed++ } else wellFormed += stray
            }
            val overLimit = wellFormed.size + 1 > GoogleKeyFiles.MAX_OPEN_TRIES
            var left = wellFormed.size
            for (stray in wellFormed) {
                val first = seenBefore[stray.name] ?: now
                if (seen.size < BackupLedger.FOREIGN_SEEN_MAX) seen[stray.name] = first
                val unsealedAndOld = overLimit && stray.name.removePrefix(KEY_PREFIX) !in sealedIds && now - first > STRAY_GRACE_MS
                if (unsealedAndOld && removed < STRAY_DELETES_PER_RUN && deleteQuietly(drive, stray.id)) { removed++; left--; seen.remove(stray.name) }
            }
            if (seen != seenBefore) ledger.setForeignSeen(seen)
            // Still more than a new phone will try: it cannot tell which key file is real, so the user is told (and the next run goes on clearing).
            if (left + 1 > GoogleKeyFiles.MAX_OPEN_TRIES) return RunResult("KEY_FILES")
        } else {
            if (named.isEmpty() && files.any { it.name.startsWith(KEY_PREFIX) }) return RunResult("KEY_CHANGED")
            if (mine == null) return RunResult("NOT_SET_UP")
            val generation = maxOf(ledgerGen, 1L)
            val replaced = GoogleKeyFiles.upload(drive, vault, mine, generation)
            ledger.setKeyFile(mine, generation)
            sweepKeyFiles(drive, files.filter { it.id in inspection.examined && it.id != replaced.first.id && it.id != replaced.second.id })
            if (named.isEmpty()) ledger.forgetBlobs() // the folder was emptied: nothing recorded as uploaded can be trusted
            files = drive.listFiles(null)
        }

        // An earlier run uploaded a manifest it could not read back and could not delete: it was never confirmed, so it must not stay.
        ledger.pendingManifest()?.let { pending ->
            val leftover = files.filter { it.name == pending }
            if (leftover.all { deleteQuietly(drive, it.id) }) {
                ledger.setPendingManifest(null)
                files = files.filter { it.name != pending }
            }
        }

        // 2. The documents, their blob names and sizes.
        val parts = source.parts(ledger.includeVersions(), ledger.includeSettings()) + listOfNotNull(if (ledger.includeRouting()) source.routing() else null)
        val plannedPadded = ArrayList<ByteArray>()
        try {
            var settingsNote: String? = null
            val planned = parts.mapNotNull { part ->
                if (part.reuseLast) {
                    // The document could not be made whole. The previous Settings are kept, with their date; with none to keep, the notes are
                    // backed up without Settings and the user is told why, rather than failing a run that has nothing wrong with the notes.
                    val previous = previousComponent(vault, drive, files, part, deviceId)
                    // The kept Settings keep their own date across runs: the date of the manifest that carries them moves on, theirs does not.
                    val since = ledger.settingsNote()?.substringBefore('/')?.takeIf { it.startsWith("frozen:") }?.removePrefix("frozen:")?.toLongOrNull()
                    val why = if (part.reuseReason == BackupPart.REASON_UNFIT) "/unfit" else ""
                    settingsNote = (if (previous == null) "left_out" else "frozen:${since ?: previous.second}") + why
                    return@mapNotNull previous?.first
                }
                val docSha = sha256(part.document).toHex()
                val name = BLOB_PREFIX + vault.blobName(deviceId, part.component, docSha)
                val padded = BackupVault.pad(part.document).also(plannedPadded::add)
                Planned(part, docSha, name, padded, SealedStream.sealedSize(padded.size.toLong()))
            }
            // The recordings, when the user chose them. A recording that cannot be read is left out of this backup and counted.
            var skipped = 0
            val recordings = ArrayList<RecordingPlan>()
            // Held ones ([BackupRecording.held]) are left alone: nothing of them is read, and what is backed up already stays in the backup.
            val held = HashSet<String>()
            if (ledger.includeRecordings()) {
                val found = source.recordings()
                if (found.size > MAX_RECORDINGS) throw BackupTooLarge("Too many recordings for one backup")
                for (recording in found) {
                    currentCoroutineContext().ensureActive()
                    if (recording.held) { held += recording.id; skipped++; continue }
                    val plan = try { planRecording(vault, deviceId, recording) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    if (plan == null) skipped++ else recordings += plan
                }
            }
            val streams = recordings.flatMap { listOf(it.details, it.audio) }
            var uploaded = 0L

            // 3. Quota, before anything is uploaded.
            val protectedNames = ledger.recentRefs()
            // One look at the index and one at the listing per check, not one per blob: a backup can hold a thousand recordings.
            var records = ledger.blobs()
            var groupedFor: List<DriveFile>? = null
            var byName = emptyMap<String, List<DriveFile>>()
            // Drive's own time, never the phone's: the newest time on any file in the listing is a floor for "now" at Google.
            var driveNow = 0L
            fun reusable(name: String, sealedSize: Long?, listing: List<DriveFile>): Boolean {
                if (groupedFor !== listing) { byName = listing.groupBy { it.name }; groupedFor = listing; driveNow = listing.maxOfOrNull { modifiedMillis(it) ?: 0L } ?: 0L }
                val record = records[name] ?: return false
                return byName[name].orEmpty().any { f ->
                    f.size == (sealedSize ?: record.sealedSize) &&
                        // Drive's copy must be the bytes this phone uploaded, not just a file of the right name and size.
                        record.md5.isNotEmpty() && record.md5.equals(f.md5Checksum, ignoreCase = true) &&
                        // And it must be safe from another phone's clean up: referenced by one of our manifests, or too young to be deleted.
                        // The phone's clock and Drive's must both say it is young: either one alone can be wrong.
                        (name in protectedNames || ((modifiedMillis(f) ?: 0L) > driveNow - REUSE_MAX_AGE_MS && record.uploadedAt > clock() - REUSE_MAX_AGE_MS))
                }
            }
            fun missing(listing: List<DriveFile>) = planned.filter { !it.fixed && !reusable(it.name, it.sealedSize, listing) }
            fun reuseStream(p: StreamPlan, listing: List<DriveFile>): Boolean {
                if (!reusable(p.name, if (p.sha != null) p.sealedSize else null, listing)) return false
                val record = records[p.name] ?: return false
                // The record fixes what a blob that was uploaded earlier holds.
                p.sha = record.plainSha256; p.plainSize = record.plainSize; p.sealedSize = record.sealedSize
                return true
            }
            // Copies of a blob name that are not the bytes this phone uploaded (an older copy that could not be deleted) go now, best effort.
            var removedCopies = false
            for ((name, copies) in files.filter { it.name.startsWith(BLOB_PREFIX) }.groupBy { it.name }) {
                val record = records[name] ?: continue
                if (copies.size < 2 || copies.none { record.md5.equals(it.md5Checksum, ignoreCase = true) }) continue
                for (other in copies) if (!record.md5.equals(other.md5Checksum, ignoreCase = true) && deleteQuietly(drive, other.id)) removedCopies = true
            }
            if (removedCopies) { files = drive.listFiles(null); groupedFor = null }
            streams.forEach { it.done = reuseStream(it, files) }
            val need = missing(files).sumOf { it.sealedSize } + streams.filter { !it.done }.sumOf { it.sealedSize } + MANIFEST_ALLOWANCE
            if (need > 0) {
                val about = drive.about()
                if (about.limitBytes != null && about.usageBytes != null && about.usageBytes + need > about.limitBytes) return RunResult("QUOTA")
            }

            // 4. Upload what is missing; then check every referenced blob is there. One repeat if Drive lost one. A run stops uploading
            //    recordings when its time is used up: what is complete is committed, and the next run continues.
            var allThere = false
            var completedNow = 0
            var sliceOver = false
            // The upload in progress goes first: a session belongs to one blob, and starting another would throw its progress away.
            val inFlight = ledger.sessions().map { it.name }.toSet()
            for (round in 0..1) {
                for (p in missing(files)) {
                    currentCoroutineContext().ensureActive()
                    val stale = files.filter { it.name == p.name }
                    ledger.removeBlob(p.name)
                    uploaded += upload(vault, drive, p)
                    completedNow++
                    // The copy that could not be trusted goes only after the new one is safely there: an older backup that names this blob
                    // keeps a readable blob at every moment.
                    val fresh = ledger.blob(p.name)?.driveId
                    for (old in stale) if (old.id != fresh) deleteQuietly(drive, old.id)
                }
                for (p in streams.sortedByDescending { it.name in inFlight }) {
                    if (p.done || p.failed || sliceOver) continue
                    currentCoroutineContext().ensureActive()
                    // Out of time before this blob starts: do not even read it.
                    if (servedParts > 0 && clock() >= deadline) { sliceOver = true; continue }
                    val stale = files.filter { it.name == p.name }
                    ledger.removeBlob(p.name)
                    val outcome = uploadStreamed(vault, drive, p)
                    uploaded += outcome.bytes
                    when {
                        outcome.completed -> {
                            p.done = true
                            completedNow++
                            val fresh = ledger.blob(p.name)?.driveId
                            for (old in stale) if (old.id != fresh) deleteQuietly(drive, old.id)
                        }
                        outcome.sliceOver -> sliceOver = true
                        else -> p.failed = true // changed while being read: left out of this backup
                    }
                }
                files = drive.listFiles(BLOB_PREFIX) + files.filter { !it.name.startsWith(BLOB_PREFIX) }
                records = ledger.blobs()
                for (p in streams) if (p.done && !reusable(p.name, p.sealedSize, files)) p.done = false // Drive lost one: it goes again
                if (missing(files).isEmpty() && (sliceOver || streams.all { it.done || it.failed })) { allThere = true; break }
            }
            if (!allThere) return RunResult("SERVER")
            // A component taken over from the previous backup must still be there.
            if (planned.any { it.fixed && files.none { f -> f.name == it.name && f.size == it.sealedSize } }) return RunResult("SERVER")

            val complete = recordings.filter { it.audio.done && it.details.done }
            val left = recordings.size - complete.size - recordings.count { it.audio.failed || it.details.failed }
            skipped += recordings.count { it.audio.failed || it.details.failed }
            // A slice that finished no blob has nothing new to commit; its progress is in the saved session.
            ledger.setRecordingsLeft(if (sliceOver) left else 0)
            if (sliceOver && completedNow == 0) return RunResult("CONTINUE", uploaded, remaining = left, skipped = skipped)

            // 5. The manifest, read back. This is the commit.
            val seq = ledger.nextSeq() ?: return RunResult("NOT_SET_UP")
            val now = clock()
            val manifestName = MANIFEST_PREFIX + ByteArray(16).also(random::nextBytes).toHex()
            val kept = previousRecordings(vault, drive, files, held, deviceId)
            val json = manifest(vault, deviceId, seq, now, planned, complete, kept).toByteArray(Charsets.UTF_8)
            val sealed = vault.sealManifest(manifestName, json, random)
            // Written down before the upload: if this run dies, or cannot delete the file again, the next run removes it.
            ledger.setPendingManifest(manifestName)
            val file = drive.uploadBytes(manifestName, sealed)
            val back = ByteArrayOutputStream()
            drive.download(file.id, back, sealed.size + 4096L)
            val opened = try { vault.openManifest(manifestName, back.toByteArray()) } catch (_: IllegalArgumentException) { null }
            if (opened == null || !MessageDigest.isEqual(opened, json)) {
                if (deleteQuietly(drive, file.id)) ledger.setPendingManifest(null)
                return RunResult("SERVER")
            }
            ledger.setPendingManifest(null) // read back: this backup exists
            uploaded += sealed.size
            val notes = planned.firstOrNull { it.part.key == KEY_NOTES }?.part?.items ?: 0
            ledger.setLast(LastBackup(now, manifestName, seq, uploaded, notes))
            ledger.setSettingsNote(settingsNote)
            ledger.addRefs(planned.map { it.name } + complete.flatMap { listOf(it.audio.name, it.details.name) } +
                kept.flatMap { entry -> listOf("audio", "details").map { entry.getJSONObject(it).getString("blob") } }, KEEP_MANIFESTS)

            // 6. Retention and garbage collection never fail a backup that is already committed.
            try {
                retain(vault, deviceId, drive, modifiedMillis(file))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The next run tries again.
            }
            return RunResult(if (sliceOver) "CONTINUE" else "OK", uploaded, manifest = manifestName, remaining = left, skipped = skipped, settingsNote = settingsNote)
        } finally {
            parts.forEach { it.document.fill(0) }
            plannedPadded.forEach { it.fill(0) }
        }
    }

    private class Planned(
        val part: BackupPart, val docSha: String, val name: String, val padded: ByteArray, val sealedSize: Long,
        /** Taken over from the previous manifest, not uploaded now. */
        val fixed: Boolean = false, val plainSize: Long = part.document.size.toLong(), val items: Int = part.items, val versions: Boolean = part.versions,
    )

    /**
     * The entries of the recordings [ids] in this phone's kept manifests, the newest entry of each, as long as both its blobs are still in
     * [files]. They go into the new manifest as they are: a recording that is only held for now is not one that was deleted.
     */
    private suspend fun previousRecordings(vault: BackupVault, drive: DriveStore, files: List<DriveFile>, ids: Set<String>, deviceId: String): List<JSONObject> {
        if (ids.isEmpty()) return emptyList()
        val wanted = HashSet(ids)
        val found = ArrayList<JSONObject>()
        val there = files.map { it.name to it.size }.toHashSet()
        for (file in ledger.recentManifests().mapNotNull { name -> files.firstOrNull { it.name == name } }) {
            if (wanted.isEmpty()) break
            if (file.size == null || file.size > MANIFEST_DOWNLOAD_LIMIT) continue
            val list = try {
                val out = ByteArrayOutputStream()
                drive.download(file.id, out, MANIFEST_DOWNLOAD_LIMIT)
                val json = JsonGuard.objectValue(String(vault.openManifest(file.name, out.toByteArray()), Charsets.UTF_8))
                if (json.optString("device_id") != deviceId) continue
                json.optJSONArray("recordings") ?: continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveException) {
                if (e.kind == DriveErrorKind.NOT_FOUND) continue
                throw e
            } catch (_: IllegalArgumentException) {
                continue
            }
            for (i in 0 until list.length()) {
                val entry = list.optJSONObject(i) ?: continue
                if (entry.optString("id") !in wanted) continue
                val whole = listOf("audio", "details").all { kind ->
                    entry.optJSONObject(kind)?.let { (it.optString("blob") to it.optLong("sealed_size")) in there } == true
                }
                if (whole) { wanted.remove(entry.optString("id")); found += entry }
            }
        }
        return found
    }

    /**
     * The entry of [part]'s component in this phone's last committed manifest, as a planned blob that is not uploaded: used when the document
     * could not be made whole this time. Null when there is no such manifest, it cannot be opened, or its blob is no longer in [files].
     */
    private suspend fun previousComponent(vault: BackupVault, drive: DriveStore, files: List<DriveFile>, part: BackupPart, deviceId: String): Pair<Planned, Long>? {
        // This phone's kept backups, newest first: the last one it committed, then the others. The newest that has the component, with its blob
        // still in Drive, wins; a backup without it (Settings were off that time) is passed over, not taken as "no Settings to keep".
        // Only the manifests this phone itself committed (the ledger's last three, newest first): other phones' newer backups cannot push them out.
        val candidates = ledger.recentManifests().mapNotNull { name -> files.firstOrNull { it.name == name } }
        for (file in candidates) {
            if (file.size == null || file.size > MANIFEST_DOWNLOAD_LIMIT) continue
            var madeAt = 0L
            // A network or server error is not an answer: it ends the run (and is tried again), instead of backing up without Settings.
            val entry = try {
                val out = ByteArrayOutputStream()
                drive.download(file.id, out, MANIFEST_DOWNLOAD_LIMIT)
                val json = JsonGuard.objectValue(String(vault.openManifest(file.name, out.toByteArray()), Charsets.UTF_8))
                if (json.optString("device_id") != deviceId) continue
                madeAt = json.optLong("created_at")
                json.optJSONObject("components")?.optJSONObject(part.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveException) {
                if (e.kind == DriveErrorKind.NOT_FOUND) continue
                throw e
            } catch (_: IllegalArgumentException) {
                continue
            } ?: continue
            val blob = entry.optString("blob")
            val sealed = entry.optLong("sealed_size", -1)
            if (!blob.startsWith(BLOB_PREFIX) || files.none { it.name == blob && it.size == sealed }) continue
            return keptComponent(part, entry, blob, sealed) to madeAt
        }
        return null
    }

    private fun keptComponent(part: BackupPart, entry: JSONObject, blob: String, sealed: Long): Planned {
        return Planned(part, entry.optString("plain_sha256"), blob, ByteArray(0), sealed, fixed = true,
            plainSize = entry.optLong("plain_size"), items = entry.optInt("items"), versions = entry.optBoolean("versions"))
    }

    /** One streamed blob of a recording. [sha] is the plaintext hash once known (details: at once; audio: after the first pass over it). */
    private class StreamPlan(
        val recording: BackupRecording, val component: Int, val name: String, val open: () -> InputStream,
        var plainSize: Long, var sealedSize: Long, var sha: String?,
    ) {
        var done = false
        var failed = false
    }

    private class RecordingPlan(val recording: BackupRecording, val audio: StreamPlan, val details: StreamPlan)

    /** Names and sizes the two blobs of [recording]. The audio is not read: its name comes from its identity and its size from its counts. */
    private fun planRecording(vault: BackupVault, deviceId: String, recording: BackupRecording): RecordingPlan {
        require(recording.chunks in 1..VoiceManifest.MAX_CHUNKS && recording.frames > 0 && recording.sampleRate in VoiceManifest.SAMPLE_RATES)
        val audioId = sha256("recording|${recording.id}|${recording.createdAt}|${recording.sampleRate}|${recording.chunks}|${recording.frames}".toByteArray()).toHex()
        val audioPlain = RecordingFrames.audioSize(recording.chunks, recording.frames)
        val audio = StreamPlan(
            recording, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, BLOB_PREFIX + vault.blobName(deviceId, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, audioId),
            recording::audio, audioPlain, SealedStream.sealedSize(audioPlain), null,
        )
        // The details are small and can change (Transcribe again), so they are read to name them by their own hash.
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        recording.details().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                size += count
                require(size <= RecordingFrames.MAX_DETAILS_BYTES) { "Details are too large" }
            }
            buffer.fill(0)
        }
        val detailsSha = digest.digest().toHex()
        val details = StreamPlan(
            recording, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, BLOB_PREFIX + vault.blobName(deviceId, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, detailsSha),
            recording::details, size, SealedStream.sealedSize(size), detailsSha,
        )
        return RecordingPlan(recording, audio, details)
    }

    /** Uploads one blob, resuming a saved session when it is for this very blob. Returns the sealed bytes uploaded. */
    private suspend fun upload(vault: BackupVault, drive: DriveStore, p: Planned): Long {
        var attempt = 0
        while (true) {
            attempt++
            var session = ledger.session(p.name)?.takeIf { clock() - it.startedAt < SESSION_MAX_AGE_MS }
            if (session == null) {
                ledger.clearSession(p.name)
                val token = vault.planBlob(p.part.component, p.name, ByteArrayInputStream(p.padded), random)
                session = SavedSession(p.name, p.part.component, null, clock(), token.salt, token.plaintextSha256.toHex(), token.size)
                ledger.saveSession(session)
            }
            val token = ResumeToken(session.salt, session.paddedSha256.hexToBytes(), session.paddedSize, p.part.component, p.name)
            val sealed = ByteArrayOutputStream()
            try {
                vault.sealBlob(p.part.component, p.name, p.padded, sealed, token)
            } catch (_: IllegalArgumentException) {
                ledger.clearSession(p.name) // the saved plan does not match this document: plan again
                if (attempt > 2) throw DriveException(DriveErrorKind.PROTOCOL, message = "Could not prepare the upload")
                continue
            }
            val bytes = sealed.toByteArray()
            val md5 = MessageDigest.getInstance("MD5").digest(bytes).toHex()
            val uri = session.uri ?: drive.startUpload(p.name, bytes.size.toLong()).also { ledger.saveSession(session.copy(uri = it, startedAt = clock())) }
            val file = try {
                drive.upload(uri, bytes.size.toLong()) { offset -> ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt()) }
            } catch (e: DriveException) {
                if (e.kind == DriveErrorKind.SESSION_EXPIRED && attempt <= 2) { ledger.clearSession(p.name); continue }
                throw e
            }
            if (file.size != bytes.size.toLong() || !file.md5Checksum.equals(md5, ignoreCase = true)) {
                runCatching { drive.delete(file.id) }
                ledger.clearSession(p.name)
                throw DriveException(DriveErrorKind.PROTOCOL, message = "Drive did not keep the upload exactly")
            }
            ledger.putBlob(BlobRecord(p.name, file.id, p.docSha, p.part.document.size.toLong(), bytes.size.toLong(), md5, clock()))
            ledger.clearSession(p.name)
            bytes.fill(0)
            return p.sealedSize
        }
    }

    /** Deletes a file and says whether it is gone (or was already). Any Drive error is ignored: the next run looks again. */
    /**
     * Removes the old and fake key files and seals in [leftovers]. A pending cleanup (a password change could not remove its old copies) is retried
     * here, before any other backup work; the marker stays until every one of them is gone.
     */
    private suspend fun sweepKeyFiles(drive: DriveStore, leftovers: List<DriveFile>) {
        var allGone = true
        for (other in leftovers) if (!deleteQuietly(drive, other.id)) allGone = false
        if (!allGone) ledger.setKeyCleanup(true) else if (ledger.keyCleanup()) ledger.setKeyCleanup(false)
    }

    private suspend fun deleteQuietly(drive: DriveStore, id: String): Boolean = try {
        drive.delete(id)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: DriveException) {
        false
    }

    private class SliceOver : RuntimeException()

    private class StreamOutcome(val completed: Boolean, val sliceOver: Boolean, val bytes: Long)

    /**
     * Uploads one recording blob without holding it in memory: the plaintext is read and sealed one chunk at a time and sent in the
     * client's parts. The plan (salt, hashes, per-chunk hashes) is saved before the first byte leaves the phone, so a restart, a kill
     * or the end of this run's time resumes from the offset Drive reports. Each chunk is compared with the plan right before it is
     * sealed ([BackupVault.sealedInput]); a recording that changes while it is read is left out and never sealed twice under one salt.
     */
    private suspend fun uploadStreamed(vault: BackupVault, drive: DriveStore, p: StreamPlan): StreamOutcome {
        var attempt = 0
        var sent = 0L
        val expectedSha = if (p.component == GoogleBackupFormat.COMPONENT_RECORDING_DETAILS) p.sha else null
        // What the manifest will say the audio holds, from the recording's own counts. A restore refuses an entry whose size disagrees with its counts.
        val expectedPlain = if (p.component == GoogleBackupFormat.COMPONENT_RECORDING_AUDIO) p.plainSize else null
        while (true) {
            attempt++
            var session = ledger.session(p.name)?.takeIf {
                it.component == p.component && it.chunkHashes.isNotEmpty() && clock() - it.startedAt < SESSION_MAX_AGE_MS
            }
            val plan: UploadPlan
            if (session == null) {
                ledger.clearSession(p.name)
                plan = try {
                    p.open().use { vault.planUpload(p.component, p.name, it, random) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return StreamOutcome(completed = false, sliceOver = false, bytes = sent) // unreadable now: left out of this backup
                }
                session = SavedSession(p.name, p.component, null, clock(), plan.token.salt, plan.token.plaintextSha256.toHex(), plan.token.size, plan.chunkHashes)
                ledger.saveSession(session)
            } else {
                plan = try {
                    UploadPlan(ResumeToken(session.salt, session.paddedSha256.hexToBytes(), session.paddedSize, p.component, p.name), session.chunkHashes)
                } catch (_: IllegalArgumentException) {
                    ledger.clearSession(p.name)
                    if (attempt > 2) return StreamOutcome(false, false, sent)
                    continue
                }
            }
            // The details are named by their hash. If they changed since they were named (Transcribe again), this blob would not match its
            // name: leave it for the next run.
            if (expectedSha != null && expectedSha != plan.token.plaintextSha256.toHex()) {
                ledger.clearSession(p.name)
                return StreamOutcome(completed = false, sliceOver = false, bytes = sent)
            }
            if (expectedPlain != null && plan.token.size != expectedPlain) {
                // The audio is not the size its counts say: it would back up and then be refused at restore. Left out and counted.
                ledger.clearSession(p.name)
                return StreamOutcome(completed = false, sliceOver = false, bytes = sent)
            }
            p.plainSize = plan.token.size
            p.sealedSize = SealedStream.sealedSize(plan.token.size)
            p.sha = plan.token.plaintextSha256.toHex()
            val uri = session.uri ?: drive.startUpload(p.name, p.sealedSize).also { ledger.saveSession(session.copy(uri = it, startedAt = clock())) }
            val feed = StreamFeed(vault, p, plan)
            val file = try {
                drive.upload(uri, p.sealedSize) { offset -> feed.at(offset) }
            } catch (_: SliceOver) {
                return StreamOutcome(completed = false, sliceOver = true, bytes = sent + feed.served)
            } catch (e: DriveException) {
                if (e.kind == DriveErrorKind.SESSION_EXPIRED && attempt <= 2) { sent += feed.served; ledger.clearSession(p.name); continue }
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!feed.sourceFailed) throw e
                // The recording could not be read, or a chunk differs from the plan (it changed while it was read): left out of this backup.
                ledger.clearSession(p.name)
                return StreamOutcome(completed = false, sliceOver = false, bytes = sent + feed.served)
            } finally {
                feed.close()
            }
            sent += feed.served
            val expectedMd5 = feed.md5OrNull() ?: md5OfSealed(vault, p, plan)
            if (file.size != p.sealedSize || expectedMd5 == null || !file.md5Checksum.equals(expectedMd5, ignoreCase = true)) {
                runCatching { drive.delete(file.id) }
                ledger.clearSession(p.name)
                if (expectedMd5 == null) return StreamOutcome(false, false, sent)
                throw DriveException(DriveErrorKind.PROTOCOL, message = "Drive did not keep the upload exactly")
            }
            ledger.putBlob(BlobRecord(p.name, file.id, p.sha!!, p.plainSize, p.sealedSize, expectedMd5, clock()))
            ledger.clearSession(p.name)
            return StreamOutcome(completed = true, sliceOver = false, bytes = sent)
        }
    }

    /** MD5 of the whole sealed stream, by sealing it once more into the digest. Only a resumed upload needs this; null when the data changed. */
    private fun md5OfSealed(vault: BackupVault, p: StreamPlan, plan: UploadPlan): String? = try {
        val md5 = MessageDigest.getInstance("MD5")
        vault.sealedInput(p.component, p.name, p.open, plan).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                md5.update(buffer, 0, count)
            }
        }
        md5.digest().toHex()
    } catch (_: IllegalStateException) {
        null
    } catch (_: java.io.IOException) {
        null
    }

    /**
     * The sealed stream of one blob for the uploader, which asks for it part by part. Consecutive parts continue the same underlying
     * stream (reopening at an offset would read the plaintext from its start again). Time is checked before each part: once the run's
     * time is used up, the next part is refused with [SliceOver] and the session stays saved.
     */
    private inner class StreamFeed(private val vault: BackupVault, private val p: StreamPlan, private val plan: UploadPlan) {
        private var current: InputStream? = null
        private var position = 0L
        private val md5 = MessageDigest.getInstance("MD5")
        private var hashed = 0L
        private var md5Valid = true
        var served = 0L
            private set
        /** True once reading the recording failed (or a chunk differed from the plan): the uploader's error is then ours, not the network's. */
        var sourceFailed = false
            private set

        fun at(offset: Long): InputStream {
            // The first part of a run always goes, so a run makes progress however slow the network is.
            if (servedParts > 0 && clock() >= deadline) throw SliceOver()
            servedParts++
            if (current == null || position != offset) {
                current?.close()
                current = null
                if (offset != hashed) md5Valid = false
                try {
                    current = vault.sealedInput(p.component, p.name, p.open, plan, offset)
                } catch (e: Exception) {
                    sourceFailed = true
                    throw e
                }
                position = offset
            }
            val underlying = current!!
            return object : InputStream() {
                override fun read(): Int {
                    val b = ByteArray(1)
                    return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val count = try {
                        underlying.read(b, off, len)
                    } catch (e: Exception) {
                        sourceFailed = true
                        throw e
                    }
                    if (count > 0) {
                        if (md5Valid && position == hashed) { md5.update(b, off, count); hashed += count } else md5Valid = false
                        position += count
                        served += count
                    }
                    return count
                }
                /** The uploader closes each part; the stream goes on to the next one. */
                override fun close() {}
            }
        }

        /** The MD5 of the sealed stream when every byte passed through here in order from the start, else null. */
        fun md5OrNull(): String? = if (md5Valid && hashed == p.sealedSize) md5.digest().toHex() else null

        fun close() { current?.close(); current = null }
    }

    private fun manifest(vault: BackupVault, deviceId: String, seq: Long, now: Long, planned: List<Planned>, recordings: List<RecordingPlan>, kept: List<JSONObject>): String {
        val components = JSONObject()
        for (p in planned) {
            components.put(p.part.key, JSONObject().put("blob", p.name).put("plain_size", p.plainSize).put("plain_sha256", p.docSha)
                .put("sealed_size", p.sealedSize).put("items", p.items).put("versions", p.versions))
        }
        val root = JSONObject().put("v", 1).put("key_id", vault.keyId.toHex()).put("device_id", deviceId).put("device_label", deviceLabel.take(80))
            .put("app_version", appVersion.take(40)).put("seq", seq).put("created_at", now).put("components", components)
        if (recordings.isNotEmpty() || kept.isNotEmpty()) {
            val list = org.json.JSONArray()
            for (r in recordings) {
                fun blob(p: StreamPlan) = ManifestBlob(p.name, p.plainSize, p.sha!!, p.sealedSize)
                list.put(recordingEntry(r.recording.id, r.recording.createdAt, r.recording.sampleRate, r.recording.chunks, r.recording.frames, blob(r.audio), blob(r.details)))
            }
            kept.forEach(list::put)
            root.put("recordings", list)
        }
        return root.toString()
    }

    /**
     * Keeps this device's newest [KEEP_MANIFESTS] manifests and deletes its older ones. Then deletes every blob that no remaining manifest
     * of any device references and that is older than 24 hours (another phone's upload in progress is protected by its age). If any
     * manifest cannot be opened, the blob clean up is skipped: a blob is never deleted on a guess.
     */
    private suspend fun retain(vault: BackupVault, deviceId: String, drive: DriveStore, driveNow: Long?) {
        val manifests = drive.listFiles(MANIFEST_PREFIX)
        class Seen(val file: DriveFile, val device: String, val seq: Long, val blobs: Set<String>)
        val seen = ArrayList<Seen>()
        var allOpened = true
        for (file in manifests) {
            currentCoroutineContext().ensureActive()
            val json = try {
                val out = ByteArrayOutputStream()
                drive.download(file.id, out, MANIFEST_DOWNLOAD_LIMIT)
                JsonGuard.objectValue(String(vault.openManifest(file.name, out.toByteArray()), Charsets.UTF_8))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                allOpened = false
                continue
            }
            val components = json.optJSONObject("components")
            val blobs = HashSet<String>()
            components?.keys()?.forEach { key -> components.optJSONObject(key)?.optString("blob")?.takeIf { it.isNotEmpty() }?.let(blobs::add) }
            val recordings = json.optJSONArray("recordings")
            if (recordings != null) {
                for (i in 0 until recordings.length()) {
                    val entry = recordings.optJSONObject(i) ?: continue
                    for (kind in listOf("audio", "details")) entry.optJSONObject(kind)?.optString("blob")?.takeIf { it.isNotEmpty() }?.let(blobs::add)
                }
            }
            seen += Seen(file, json.optString("device_id"), json.optLong("seq"), blobs)
        }
        val mine = seen.filter { it.device == deviceId }.sortedByDescending { it.seq }
        val dropped = mine.drop(KEEP_MANIFESTS)
        for (old in dropped) drive.delete(old.file.id)
        if (!allOpened) return
        val referenced = seen.filter { it !in dropped }.flatMap { it.blobs }.toSet()
        // Drive's time as of the manifest just uploaded, not the phone's clock; without it nothing is deleted on a guess.
        val cutoff = (driveNow ?: return) - GC_MIN_AGE_MS
        for (blob in drive.listFiles(BLOB_PREFIX)) {
            if (blob.name in referenced) continue
            val modified = modifiedMillis(blob) ?: continue // unknown age: keep
            if (modified <= cutoff && drive.delete(blob.id)) ledger.removeBlob(blob.name)
        }
    }

    internal class ManifestBlob(val name: String, val plainSize: Long, val plainSha256: String, val sealedSize: Long)

    companion object {
        internal const val TOKEN_TIMEOUT_MS = 30_000L
        /** One recording's entry in the sealed manifest. [MAX_RECORDINGS] of the longest possible entries fit [GoogleBackupFormat.MAX_MANIFEST_BYTES]. */
        internal fun recordingEntry(id: String, createdAt: Long, sampleRate: Int, chunks: Int, frames: Long, audio: ManifestBlob, details: ManifestBlob): JSONObject {
            fun blob(b: ManifestBlob) = JSONObject().put("blob", b.name).put("plain_size", b.plainSize).put("plain_sha256", b.plainSha256).put("sealed_size", b.sealedSize)
            return JSONObject().put("id", id).put("created_at", createdAt).put("sample_rate", sampleRate).put("chunks", chunks).put("frames", frames)
                .put("audio", blob(audio)).put("details", blob(details))
        }

        const val KEY_PREFIX = "K-"
        const val MANIFEST_PREFIX = "M-"
        const val BLOB_PREFIX = "B-"
        const val KEY_NOTES = "notes"
        const val KEY_SETTINGS = "settings"
        const val KEY_ROUTING = "routing"
        const val KEEP_MANIFESTS = 3
        /** How many of this phone's kept backups are looked through for Settings to keep. */
        /** Key files tried with the password before it is called wrong (a planted file can have an early time). */
        const val MAX_FAKE_DELETES_PER_RUN = 100
        const val STRAY_DELETES_PER_RUN = 300
        const val STRAY_CEILING = 2000
        const val STRAY_GRACE_MS = 7 * 24 * 3_600_000L
        const val MAX_KEY_TRIES = 3
        /** One run's share of WorkManager's 10 minutes. */
        const val SLICE_MS = 9L * 60 * 1000
        /** The most recordings one backup lists: 1,200 entries with the longest ids still fit the 1 MB manifest. */
        const val MAX_RECORDINGS = 1200
        const val GC_MIN_AGE_MS = 24L * 60 * 60 * 1000
        const val SESSION_MAX_AGE_MS = 6L * 24 * 60 * 60 * 1000
        /** A blob not referenced by one of our manifests is reused only while it is younger than this, well inside the 24 hours before another phone may delete it. */
        const val REUSE_MAX_AGE_MS = 12L * 60 * 60 * 1000
        private const val MANIFEST_ALLOWANCE = 64L * 1024
        private val MANIFEST_DOWNLOAD_LIMIT = SealedStream.sealedSize(GoogleBackupFormat.MAX_MANIFEST_BYTES + 4L + GoogleBackupFormat.PAD_BYTES) + 4096L

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes).toHex()
        internal fun modifiedMillis(file: DriveFile): Long? = file.modifiedTime?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    }
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0)
    return ByteArray(length / 2) { ((Character.digit(this[2 * it], 16) shl 4) or Character.digit(this[2 * it + 1], 16)).toByte() }
}
