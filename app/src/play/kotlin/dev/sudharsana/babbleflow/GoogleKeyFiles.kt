package dev.sudharsana.babbleflow

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** A key file in the account together with a seal that a holder of the master key has checked. */
internal class AuthenticKey(val keyFile: DriveFile, val seal: DriveFile, val bytes: ByteArray, val generation: Long)

/**
 * Which key file in the account is the real one (ADR-008 section 4, G9 audit M1). A key file's header is public, so anyone who can write to the
 * folder can plant a file that looks like this key's. Next to each key file `K-<key id>` the account holds a seal `A-<key id>`: a generation and an
 * HMAC made from the master key. A phone that holds the master key accepts a key file only with a seal that checks out, so a planted file is
 * ignored and healed away, and the highest generation is the one in force (a password change makes the next generation). Two valid files of the same
 * generation (two phones changing the password at once) are decided the same way on every phone: the smaller SHA-256 wins.
 */
internal object GoogleKeyFiles {
    const val AUTH_PREFIX = "A-"

    fun keyName(vault: BackupVault) = GoogleBackup.KEY_PREFIX + vault.keyId.toHex()
    fun sealName(vault: BackupVault) = AUTH_PREFIX + vault.keyId.toHex()

    suspend fun fetchKeyFile(drive: DriveStore, file: DriveFile): ByteArray = fetch(drive, file, BackupVault.KEY_FILE_BYTES + 4096L)

    private suspend fun fetch(drive: DriveStore, file: DriveFile, limit: Long): ByteArray =
        ByteArrayOutputStream().also { drive.download(file.id, it, limit) }.toByteArray()

    /** What a look at the account's key files found: the pairs whose seal verifies, and the ids of every file that was actually checked. */
    class Inspection(
        val authentic: List<AuthenticKey>, val examined: Set<String>, val named: Set<String> = examined,
        /** Files that are provably not a key file or a seal of this key (wrong size, a header of another key id, a seal that fits no key file): safe to delete whatever else is in the folder. */
        val fake: Set<String> = emptySet(),
    ) {
        /** True when some file under the key or seal name was not looked at (more than [LIMIT] of them): nothing may be decided or deleted from this look. */
        val incomplete: Boolean get() = !examined.containsAll(named)
    }

    /** Every (key file, seal) pair of this key in [files] whose seal verifies. */
    suspend fun authentic(drive: DriveStore, vault: BackupVault, files: List<DriveFile>): List<AuthenticKey> = inspect(drive, vault, files).authentic

    /**
     * Checks every key file and every seal of the right size (up to [LIMIT] of each, a number no honest account comes near): the files are small and
     * fixed in size, and planted junk must not be able to hide the real pair by being listed first (re-audit R2). Only a file that was checked may be
     * deleted as fake or older.
     */
    suspend fun inspect(drive: DriveStore, vault: BackupVault, files: List<DriveFile>): Inspection {
        val allKeys = files.filter { it.name == keyName(vault) && it.size == BackupVault.KEY_FILE_BYTES.toLong() }
        val allSeals = files.filter { it.name == sealName(vault) && it.size == BackupVault.KEY_SEAL_BYTES.toLong() }
        val keys = allKeys.take(LIMIT)
        val seals = allSeals.take(LIMIT)
        // A file under these names with the wrong size cannot be a key file or a seal: it is checked by that, and may go.
        val wrongSize = files.filter { (it.name == keyName(vault) && it.size != BackupVault.KEY_FILE_BYTES.toLong()) || (it.name == sealName(vault) && it.size != BackupVault.KEY_SEAL_BYTES.toLong()) }
        val examined = (keys + seals + wrongSize).map { it.id }.toSet()
        val named = files.filter { it.name == keyName(vault) || it.name == sealName(vault) }.map { it.id }.toSet()
        val fake = HashSet<String>(wrongSize.map { it.id })
        // A key file whose public header names another key id is not this key's, whatever its name says.
        val keyBytes = ArrayList<Pair<DriveFile, ByteArray>>()
        for (key in keys) {
            currentCoroutineContext().ensureActive()
            val bytes = fetch(drive, key, BackupVault.KEY_FILE_BYTES + 4096L)
            val id = BackupVault.keyFileKeyIdOrNull(bytes)
            if (id == null || !MessageDigest.isEqual(id, vault.keyId)) fake += key.id else keyBytes += key to bytes
        }
        if (keyBytes.isEmpty() || seals.isEmpty()) return Inspection(emptyList(), examined, named, fake)
        val out = ArrayList<AuthenticKey>()
        val keysComplete = allKeys.size <= LIMIT
        for ((seal, sealed) in seals.map { it to fetch(drive, it, BackupVault.KEY_SEAL_BYTES + 64L) }) {
            currentCoroutineContext().ensureActive()
            var fits = false
            for ((key, bytes) in keyBytes) {
                val generation = vault.verifyKeyFile(bytes, sealed) ?: continue
                out += AuthenticKey(key, seal, bytes, generation)
                fits = true
            }
            // A seal that fits no key file, when every key file was looked at, is not this key's.
            if (!fits && keysComplete) fake += seal.id
        }
        return Inspection(out, examined, named, fake)
    }

    /** Key files a new phone may try, with the bytes already fetched. [tooMany] means more than [MAX_OPEN_TRIES] could be real: nothing is tried. */
    class Candidates(val files: List<Pair<DriveFile, ByteArray>>, val tooMany: Boolean)

    /**
     * The key files of [keyFiles] (all files named `K-...`) that a password may be tried on, oldest first: of the right size, with a header that parses
     * and names the same key id as the file's own name. Junk under other key ids, or with a header of nothing, costs no password check and cannot
     * crowd out the real file (a password check is a full Argon2id run, so the number tried is bounded and more than that fails closed).
     */
    suspend fun candidates(drive: DriveStore, keyFiles: List<DriveFile>): Candidates {
        val out = ArrayList<Pair<DriveFile, ByteArray>>()
        val rightSize = keyFiles.filter { it.name.startsWith(GoogleBackup.KEY_PREFIX) && it.size == BackupVault.KEY_FILE_BYTES.toLong() }
        // More than any real account has: junk of the right size could crowd the real file out of a capped look, so nothing is decided.
        if (rightSize.size > LIMIT) return Candidates(emptyList(), true)
        for (file in rightSize) {
            currentCoroutineContext().ensureActive()
            val bytes = fetch(drive, file, BackupVault.KEY_FILE_BYTES + 4096L)
            val id = BackupVault.keyFileKeyIdOrNull(bytes) ?: continue
            if (GoogleBackup.KEY_PREFIX + id.toHex() == file.name) out += file to bytes
        }
        val sorted = out.sortedWith(compareBy({ GoogleBackup.modifiedMillis(it.first) ?: Long.MAX_VALUE }, { it.first.name }))
        return Candidates(sorted.take(MAX_OPEN_TRIES), sorted.size > MAX_OPEN_TRIES)
    }

    /** Whether a key file that a password just opened is the one in force. */
    enum class Standing { IN_FORCE, SUPERSEDED, UNVERIFIABLE }

    /**
     * After [opened] was opened with a password (so [vault] is known), checks it against the seals in [files]: a key file that is not the highest
     * authentic generation was replaced by a password change, and its password must not open the account any more (a copy of it can outlive a failed
     * deletion). With no authentic pair at all (a key file from before seals existed) it stands. When not every file could be examined nothing is decided.
     */
    suspend fun standing(drive: DriveStore, vault: BackupVault, files: List<DriveFile>, opened: ByteArray): Standing {
        val inspection = inspect(drive, vault, files)
        if (inspection.incomplete) return Standing.UNVERIFIABLE
        val best = best(inspection.authentic) ?: return Standing.IN_FORCE
        return if (MessageDigest.isEqual(best.bytes, opened)) Standing.IN_FORCE else Standing.SUPERSEDED
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** True when (generation [a], bytes [aBytes]) is in force over (generation [b], bytes [bBytes]). */
    fun beats(a: Long, aBytes: ByteArray, b: Long, bBytes: ByteArray): Boolean {
        if (a != b) return a > b
        val x = digest(aBytes); val y = digest(bBytes)
        for (i in x.indices) { val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff); if (c != 0) return c < 0 }
        return false
    }

    /** The key file in force among [list], or null. */
    fun best(list: List<AuthenticKey>): AuthenticKey? = list.fold(null as AuthenticKey?) { acc, k -> if (acc == null || beats(k.generation, k.bytes, acc.generation, acc.bytes)) k else acc }

    /** Uploads [keyFile] with its seal and returns the two Drive files. */
    suspend fun upload(drive: DriveStore, vault: BackupVault, keyFile: ByteArray, generation: Long): Pair<DriveFile, DriveFile> {
        val key = drive.uploadBytes(keyName(vault), keyFile)
        val seal = drive.uploadBytes(sealName(vault), vault.sealKeyFile(keyFile, generation))
        return key to seal
    }

    const val LIMIT = 200

    /** How many different key files a password is tried on (each try is a full Argon2id run). */
    const val MAX_OPEN_TRIES = 12
}
