package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/** What proves the user may change the backup password: the old password, or the phone's screen lock (the screen has checked it). */
internal sealed interface OldProof {
    class Password(val chars: CharArray) : OldProof
    object ScreenLock : OldProof
}

internal enum class AdminResult {
    DONE, WRONG_PASSWORD, NOT_SET_UP, NOT_CONNECTED, NOT_OFFERED, AUTH, NETWORK, SERVER, OUT_OF_MEMORY, KEY_CHANGED, STORAGE,
    /** Another phone changed the password at the same moment and its change is the one in force. */
    SUPERSEDED,
    /** A Start over or a deletion did not finish: only finishing it (or deleting everything) lifts the pause. */
    PAUSED,
    /** The password changed and is in force, but an old key file or seal could not be removed yet: it is retried on the next backup run. */
    INCOMPLETE,
    /** Far more key files or seals than a real account has (planted): nothing was uploaded, changed or deleted. */
    KEY_FILES,
}

/**
 * Changing the backup password, starting over, and deleting the backups from Google (ADR-008 sections 4 and 5, G9). All three share the process
 * wide lock with backing up and restoring.
 *
 * **Change password** rewraps the same master key under a new password in a new key file with the same name, and removes the old copy: the old
 * file is older, and the earliest key file wins on every phone, so an old copy left behind would bring the old password back. If the old copy
 * cannot be deleted the new one is removed again and nothing has changed. Other phones keep working: they hold the key, and a key file of their
 * key that is not their own copy is adopted, not overwritten ([GoogleBackup]).
 *
 * **Start over** makes a new master key: every file in the folder is deleted (all old key files too, or the earliest would still win) and only if
 * the folder is then empty a new key file is uploaded. The new password key is derived first, so a phone short of memory changes nothing. Other
 * phones find their key id gone and stop with `KEY_CHANGED`.
 *
 * **Delete backups** removes every file and turns backing up off on this phone; notes stay.
 */
internal class GoogleBackupAdmin(
    private val index: BackupIndex,
    private val link: GoogleAccountLink,
    private val driveFor: (token: () -> String) -> DriveStore,
    private val cancelWork: () -> Unit = {},
    private val offered: () -> Boolean = { GoogleBackupAvailability.offered },
    private val lock: Mutex = GoogleBackupLock.mutex,
    private val random: SecureRandom = SecureRandom(),
) {
    private val ledger = BackupLedger(index, random)

    private suspend fun <T> prepared(onNotReady: (AdminResult) -> T, block: suspend (DriveStore) -> T): T {
        if (!offered()) return onNotReady(AdminResult.NOT_OFFERED)
        if (index.account() == null) return onNotReady(AdminResult.NOT_CONNECTED)
        val token = when (val access = link.backgroundAccess()) {
            is BackgroundAccess.Token -> access.value
            BackgroundAccess.NeedsUser, BackgroundAccess.NotConnected -> return onNotReady(AdminResult.AUTH)
            BackgroundAccess.NetworkProblem, BackgroundAccess.NoPlayServices -> return onNotReady(AdminResult.NETWORK)
        }
        return try {
            block(driveFor { token })
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveException) {
            onNotReady(when (e.kind) { DriveErrorKind.AUTH -> AdminResult.AUTH; DriveErrorKind.NETWORK -> AdminResult.NETWORK; else -> AdminResult.SERVER })
        } catch (_: PasswordKeyOutOfMemory) {
            onNotReady(AdminResult.OUT_OF_MEMORY)
        } catch (_: OutOfMemoryError) {
            onNotReady(AdminResult.OUT_OF_MEMORY)
        }
    }

    private suspend fun download(drive: DriveStore, file: DriveFile): ByteArray =
        ByteArrayOutputStream().also { drive.download(file.id, it, BackupVault.KEY_FILE_BYTES + 4096L) }.toByteArray()

    private suspend fun deleteQuietly(drive: DriveStore, id: String): Boolean = try { drive.delete(id); true } catch (e: CancellationException) { throw e } catch (_: DriveException) { false }

    // --- Change password ---

    suspend fun changePassword(proof: OldProof, newPassword: CharArray): AdminResult = lock.withLock {
        try {
            if (ledger.paused() != null) return@withLock AdminResult.PAUSED
            prepared({ it }) { drive -> change(drive, proof, newPassword) }
        } finally {
            if (proof is OldProof.Password) proof.chars.fill('\u0000')
            newPassword.fill('\u0000')
        }
    }

    private suspend fun change(drive: DriveStore, proof: OldProof, newPassword: CharArray): AdminResult {
        val master = ledger.masterKey() ?: return AdminResult.NOT_SET_UP
        val vault = try { BackupVault.fromMasterKey(master) } finally { master.fill(0) }
        vault.use {
            val keyName = GoogleKeyFiles.keyName(vault)
            val sealName = GoogleKeyFiles.sealName(vault)
            val files = drive.listFiles(null)
            val keys = files.filter { it.name.startsWith(GoogleBackup.KEY_PREFIX) }
            val ours = keys.filter { it.name == keyName && it.size == BackupVault.KEY_FILE_BYTES.toLong() }
            if (ours.isEmpty()) return if (keys.isNotEmpty()) AdminResult.KEY_CHANGED else AdminResult.NOT_SET_UP
            val inspected = GoogleKeyFiles.inspect(drive, vault, files)
            val authentic = inspected.authentic
            // Too many key files or seals to look at (planted in bulk): stop before anything is uploaded or deleted.
            if (inspected.incomplete) return AdminResult.KEY_FILES
            if (proof is OldProof.Password) {
                // The old password must open the key file in force (an authentic copy of this key): the phone's screen lock is the other way in.
                val candidates = (GoogleKeyFiles.best(authentic)?.let { listOf(it.bytes) } ?: ours.take(GoogleBackup.MAX_KEY_TRIES).map { download(drive, it) })
                var opened = false
                for (bytes in candidates) {
                    try {
                        BackupVault.openKeyFile(proof.chars, bytes, vault.keyId).close()
                        opened = true
                        break
                    } catch (_: IllegalArgumentException) {
                        // not this one
                    }
                }
                if (!opened) return AdminResult.WRONG_PASSWORD
            }
            // The next generation: one more than anything authentic in the account or on this phone, so it is in force on every phone.
            val generation = maxOf(ledger.keyGen(), GoogleKeyFiles.best(authentic)?.generation ?: 0L) + 1
            val fresh = vault.createKeyFile(newPassword, random)
            val uploaded = GoogleKeyFiles.upload(drive, vault, fresh, generation)
            suspend fun undo() { deleteQuietly(drive, uploaded.first.id); deleteQuietly(drive, uploaded.second.id) }
            if (!MessageDigest.isEqual(download(drive, uploaded.first), fresh)) { undo(); return AdminResult.SERVER }
            // Another phone may have changed the password at the same moment: every phone decides the same way (the higher generation, then the
            // smaller SHA-256). If the other change is in force, ours is withdrawn and said so; the old password does not come back either way.
            val after = drive.listFiles(null)
            val afterInspection = GoogleKeyFiles.inspect(drive, vault, after)
            // Nothing is decided or deleted until everything under these names was looked at: a file that was not could be the real pair.
            if (afterInspection.incomplete) { undo(); return AdminResult.KEY_FILES }
            val winner = GoogleKeyFiles.best(afterInspection.authentic)
            if (winner == null || !MessageDigest.isEqual(winner.bytes, fresh)) {
                undo()
                if (winner != null) ledger.setKeyFile(winner.bytes, winner.generation)
                return AdminResult.SUPERSEDED
            }
            // The new pair is this phone's before anything old is removed. From here nothing is undone: a deletion that is interrupted leaves the
            // new pair in Drive and on the phone, and the old copies (a lower generation, so never in force) are removed by the next backup run.
            if (!ledger.setKeyFile(fresh, generation)) { undo(); return AdminResult.STORAGE }
            // The old copies should go: an old one left behind would be found first by a new phone and opens with the old password.
            var allGone = true
            for (old in after.filter { it.id in afterInspection.examined && it.id != uploaded.first.id && it.id != uploaded.second.id }) if (!deleteQuietly(drive, old.id)) allGone = false
            if (!allGone) { ledger.setKeyCleanup(true); return AdminResult.INCOMPLETE }
            return AdminResult.DONE
        }
    }

    // --- Start over ---

    suspend fun startOver(newPassword: CharArray): AdminResult = lock.withLock {
        try {
            prepared({ it }) { drive -> startNew(drive, newPassword) }
        } finally {
            newPassword.fill('\u0000')
        }
    }

    private suspend fun startNew(drive: DriveStore, newPassword: CharArray): AdminResult {
        if (!ledger.isSetUp()) return AdminResult.NOT_SET_UP
        val vault = BackupVault.create(random)
        vault.use {
            // Derived before anything is deleted: a phone that cannot do it changes nothing.
            val keyFile = vault.createKeyFile(newPassword, random)
            // From here on this phone must not back up under the old key: the next run would put the old (possibly leaked) key file back. The pause
            // is written first and lifted only when the new key is in place.
            if (!ledger.setPaused(PAUSE_START_OVER)) return AdminResult.STORAGE
            cancelWork()
            val everything = drive.listFiles(null)
            for (file in everything) drive.delete(file.id) // an error ends it with its own code; backups stay paused
            // Every old key file must be gone, or the earliest would still win; the rest of the folder should be empty too.
            if (drive.listFiles(null).isNotEmpty()) return AdminResult.SERVER
            val uploaded = GoogleKeyFiles.upload(drive, vault, keyFile, 1)
            if (!MessageDigest.isEqual(download(drive, uploaded.first), keyFile)) return AdminResult.SERVER
            val master = vault.exportMasterKey()
            try {
                if (!ledger.setUp(master, keyFile, vault.keyId, ledger.includeVersions(), ledger.includeSettings(), 1)) return AdminResult.STORAGE
            } finally {
                master.fill(0)
            }
            ledger.resetBackups() // also lifts the pause
            return AdminResult.DONE
        }
    }

    // --- Delete backups ---

    suspend fun deleteBackups(): AdminResult = lock.withLock {
        prepared({ it }) { drive ->
            // Deleting has begun: stop the schedule and pause backups first, so nothing re-uploads while files are going. A failure leaves the pause.
            if (!ledger.setPaused(PAUSE_DELETE)) return@prepared AdminResult.STORAGE
            ledger.setSchedule(ScheduleSettings(ScheduleSettings.OFF, ledger.schedule().wifiOnly, ledger.schedule().chargingOnly))
            cancelWork()
            for (file in drive.listFiles(null)) drive.delete(file.id)
            if (drive.listFiles(null).isNotEmpty()) return@prepared AdminResult.SERVER
            // Backing up is off now: no keys, no schedule. Notes on the phone are untouched.
            if (ledger.clearBackup()) AdminResult.DONE else AdminResult.STORAGE
        }
    }

    companion object {
        const val PAUSE_START_OVER = "start_over"
        const val PAUSE_DELETE = "delete"
    }
}
