package dev.sudharsana.babbleflow

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Where the "Google account backup" section stands. Local facts only: nothing here needs the network. */
enum class CloudBackupMode {
    /** No Google Play services on this phone. The section shows one line and offers nothing. */
    NEEDS_PLAY_SERVICES,
    OFF,
    CONNECTING,
    /** The local state is wiped and the permission is being removed at Google. */
    DISCONNECTING,
    ON,
}

/** What the section shows. [email] is set when [mode] is [CloudBackupMode.ON]. [message] is a short note for the user, or null. */
data class CloudBackupUi(val mode: CloudBackupMode, val email: String? = null, val message: String? = null)

/**
 * Where the backup itself stands, once an account is connected. [available] is false in builds that do not offer backing up yet
 * (ADR-008 G5 to G6: a debug switch until restore exists), and then the screen shows only connect and disconnect.
 */
data class CloudBackupStatus(
    val available: Boolean = false,
    /** A backup password was made (or the account's existing one entered) and the keys are on this phone. */
    val setUp: Boolean = false,
    val settingUp: Boolean = false,
    val running: Boolean = false,
    val includeVersions: Boolean = true,
    val includeSettings: Boolean = true,
    /** Recordings are large, so they are off until the user turns them on. */
    val includeRecordings: Boolean = false,
    /** Connections and flows without keys (off until chosen). */
    val includeRouting: Boolean = false,
    /** The saved recordings on this phone and their size on disk (file sizes only, nothing is decrypted), for the picker. */
    val recordingCount: Int = 0,
    val recordingBytes: Long = 0,
    /** Why the Settings in the latest backup are not today's: `frozen:<millis>` or `left_out` (the snippets file cannot be read), else null. */
    val settingsNote: String? = null,
    /** Changing the password, starting over or deleting the backups is under way. */
    val adminBusy: Boolean = false,
    /** `start_over` or `delete` while a Start over or deletion that did not finish keeps backing up paused, else null. */
    val paused: String? = null,
    /** Counts finished password changes, start overs and deletions, so a dialog knows when to close. */
    val adminDone: Int = 0,
    /** Automatic backups: `off`, `daily` or `weekly`, on Wi-Fi only and only while charging unless the user turned those off. */
    val schedule: String = "off",
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = true,
    /** Recordings still to go when the last run ended early (`CONTINUE`), else 0. */
    val recordingsLeft: Int = 0,
    val lastBackupAt: Long? = null,
    val lastBytes: Long? = null,
    val lastNotes: Int? = null,
    /** When the last run (any result) ended; null before the first. */
    val lastRunAt: Long? = null,
    /** The last run's result code (`OK`, `AUTH`, `QUOTA`, `NETWORK`, ...), or null. */
    val lastResult: String? = null,
    val message: String? = null,
)

enum class RestoreStage {
    IDLE,
    /** This phone has no key for the account's backups: ask for the backup password. */
    NEEDS_PASSWORD,
    WORKING,
    LISTED,
    DONE,
}

/** One backup that can be restored: a phone and a time, with what it holds. [id] is opaque. */
data class RestoreChoiceUi(
    val id: String, val device: String, val atMillis: Long, val notes: Int?, val hasSettings: Boolean,
    val recordings: Int = 0, val recordingBytes: Long = 0,
    /** The backup carries connections and flows without keys. */
    val hasRouting: Boolean = false,
)

/** Where "Restore from Google account" stands. [warning] is true when backups of this phone seem to be missing from the account. */
data class CloudRestoreUi(
    val stage: RestoreStage = RestoreStage.IDLE,
    val choices: List<RestoreChoiceUi> = emptyList(),
    val warning: Boolean = false,
    val skipped: Int = 0,
    val message: String? = null,
    val result: String? = null,
)

/** The password rules for the backup password dialog. The play build answers them with [BackupPassword]. */
interface PasswordRules {
    /** "Too short", "Too common", "OK" or "Strong". */
    fun strength(password: CharSequence, emailName: String?): String
    /** Why [password] cannot be used, in a short sentence, or null when it can. */
    fun problem(password: CharSequence, emailName: String?): String?
    /** A strong password. The caller shows it, offers to copy it and wipes it. */
    fun suggest(): CharArray
}

data class BackupPerformanceCheck(val running: Boolean = false, val medianMs: Long? = null, val failed: Boolean = false) {
    val passed: Boolean get() = !running && !failed && medianMs != null && medianMs <= 3000L
}

/**
 * The optional Google account backup (ADR-008), as the screen sees it. The play flavor implements it; the oss flavor has no
 * implementation, [cloudBackup] returns null there, and the section never appears.
 *
 * Calls come from the screen and take its coroutine scope. [connect] may need Google's own consent screen, which only the
 * foreground can show: it hands the screen an [IntentSender] to launch and a flow number, and the answer comes back through
 * [resolutionResult] with that number. The screen keeps the number in saved state, so an answer that arrives after the screen was
 * recreated, or the process died, still connects.
 */
interface CloudBackup {
    val ui: StateFlow<CloudBackupUi>

    /** Re-reads the local state (Play services present, account connected). */
    fun refresh()

    fun connect(scope: CoroutineScope, launchResolution: (IntentSender, Long) -> Unit)

    /** The consent screen finished. [data] is its result intent, or null when the user backed out. [flow] is the number [connect] gave out (0: none). */
    fun resolutionResult(scope: CoroutineScope, data: Intent?, flow: Long)

    /** Revokes the grant, stops backup work and wipes the local index. */
    fun disconnect(scope: CoroutineScope)

    /** The backup state. Not available (and idle) in builds that do not offer backing up yet. */
    val backup: StateFlow<CloudBackupStatus> get() = NO_BACKUP

    val passwordRules: PasswordRules? get() = null

    /** Only the explicit owner validation build offers this local timing check. No account or personal data is read. */
    val performanceCheck: StateFlow<BackupPerformanceCheck>? get() = null
    fun checkBackupPerformance() {}

    /** Makes the backup password's keys (or opens the account's existing ones) and keeps them on this phone. Takes seconds. */
    fun setUpBackup(scope: CoroutineScope, password: CharArray, includeVersions: Boolean, includeSettings: Boolean) {}

    fun setComponents(includeVersions: Boolean, includeSettings: Boolean, includeRecordings: Boolean) {}

    /** Changes the backup password. [old] is the current password, or null when the phone's screen lock was confirmed instead. Both arrays are wiped. */
    fun changePassword(scope: CoroutineScope, old: CharArray?, newPassword: CharArray) { old?.fill('\u0000'); newPassword.fill('\u0000') }

    /** Deletes every file in the account's backup folder (old key files too) and makes a new key under [newPassword]. Other phones must use the new password. */
    fun startOver(scope: CoroutineScope, newPassword: CharArray) { newPassword.fill('\u0000') }

    /** Deletes every backup from Google and turns backing up off on this phone. Notes on the phone stay. */
    fun deleteBackups(scope: CoroutineScope) {}

    /** Like [deleteBackups] but waits for the end: null when the backups are gone, else the sentence to show the user (never silently skipped). */
    suspend fun deleteBackupsAndWait(): String? = null

    /** Disconnect, after deleting the backups from Google when [alsoDeleteBackups]. If the deletion fails nothing is disconnected. */
    fun disconnect(scope: CoroutineScope, alsoDeleteBackups: Boolean) = disconnect(scope)

    /** Sets automatic backups: [mode] is `off`, `daily` or `weekly`. The work is updated in place, or cancelled when off. */
    fun setSchedule(mode: String, wifiOnly: Boolean, chargingOnly: Boolean) {}

    /** Asks WorkManager for one backup run, on the network the user chose (charging is ignored: the user is present). */
    fun backUpNow() {}

    /** The state of restoring from the account. */
    val restore: StateFlow<CloudRestoreUi> get() = NO_RESTORE

    /** Lists the backups in the account. [password] is needed when this phone does not hold the key; null otherwise. Takes seconds with a password. */
    fun findBackups(scope: CoroutineScope, password: CharArray?) {}

    /** Restores the backup [id] from the last listing: its notes, its settings, its recordings, or any of them. */
    fun restoreBackup(scope: CoroutineScope, id: String, notes: Boolean, settings: Boolean, recordings: Boolean, allowMobileData: Boolean = true, routing: Boolean = false) {}

    /** Whether connections and flows (without keys) go into backups. */
    fun setIncludeRouting(on: Boolean) {}

    /** True when the phone is on a metered network (mobile data): restoring recordings asks first. A restore runs now, on whatever network the phone has. */
    fun onMeteredNetwork(): Boolean = false

    /** Closes the restore and wipes the keys it holds. Also Cancel while it works: it ends the listing or restore and keeps what already arrived. */
    fun dismissRestore() {}

    companion object {
        private val NO_BACKUP: StateFlow<CloudBackupStatus> = MutableStateFlow(CloudBackupStatus())
        private val NO_RESTORE: StateFlow<CloudRestoreUi> = MutableStateFlow(CloudRestoreUi())
        const val NEEDS_PLAY_SERVICES_LINE = "Needs Google Play services on this phone. Use Backup file instead."
    }
}

/** The Google account backup of this build, or null when the build has none (oss). Defined once per flavor. */
internal fun cloudBackup(context: Context): CloudBackup? = flavorCloudBackup(context)
