package dev.sudharsana.babbleflow

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The running state from WorkManager's two unique works, named in one place: [infos] gives the work infos of a unique work name. */
internal fun runningFlow(infos: (String) -> kotlinx.coroutines.flow.Flow<List<WorkInfo>>): kotlinx.coroutines.flow.Flow<Boolean> =
    kotlinx.coroutines.flow.combine(infos(GoogleBackupRuntime.WORK_RUN), infos(GoogleBackupRuntime.WORK_PERIODIC)) { now, automatic -> backupRunning(now, automatic) }

/**
 * Whether a backup is waiting or running. Back up now (and a follow-up slice) counts from the moment it is queued; the automatic work is always
 * queued between runs, so it counts only while it runs. The screen then shows "Backing up", refuses a second Back up now and re-reads the last run
 * when an automatic run ends.
 */
internal fun backupRunning(now: List<WorkInfo>, automatic: List<WorkInfo>): Boolean =
    now.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } || automatic.any { it.state == WorkInfo.State.RUNNING }

/** The play flavor's [CloudBackup]: the account link behind the "Google account backup" section. */
internal class GoogleCloudBackup(
    private val link: GoogleAccountLink,
    /** Work that must finish when the screen goes away (disconnect) runs here, not on the screen's scope. */
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val engine: GoogleBackup? = null,
    private val index: BackupIndex? = null,
    /** Whether this build offers backing up yet: debug or explicit owner validation builds only. */
    private val backupOffered: Boolean = false,
    /** True while a backup run is queued or running. */
    private val running: Flow<Boolean> = emptyFlow(),
    private val enqueueRun: () -> Unit = {},
    override val passwordRules: PasswordRules? = null,
    private val restorer: GoogleRestore? = null,
    /** The saved recordings on this phone and their size on disk. File sizes only: nothing is decrypted. */
    private val recordingSummary: () -> Pair<Int, Long> = { 0 to 0L },
    /** Puts WorkManager's periodic work in line with the saved schedule (null in tests that do not look at it). */
    private val applySchedule: (ScheduleSettings) -> Unit = {},
    /** Whether the active network is metered (mobile data). */
    private val metered: () -> Boolean = { false },
    private val admin: GoogleBackupAdmin? = null,
) : CloudBackup {
    private val performance = MutableStateFlow(BackupPerformanceCheck())
    override val performanceCheck: StateFlow<BackupPerformanceCheck>?
        get() = if (BuildConfig.OWNER_BACKUP_VALIDATION) performance else null

    override fun checkBackupPerformance() {
        if (!BuildConfig.OWNER_BACKUP_VALIDATION || performance.value.running) return
        performance.value = BackupPerformanceCheck(running = true)
        appScope.launch(Dispatchers.Default) {
            val password = "owner validation timing fixture".toCharArray()
            try {
                val salt = ByteArray(16)
                BackupPassword.derive(password, salt, BackupPassword.A1).fill(0)
                val times = (1..5).map {
                    val start = System.nanoTime()
                    BackupPassword.derive(password, salt, BackupPassword.A1).fill(0)
                    (System.nanoTime() - start) / 1_000_000L
                }
                performance.value = BackupPerformanceCheck(medianMs = times.sorted()[2])
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                performance.value = BackupPerformanceCheck(failed = true)
            } finally {
                password.fill('\u0000')
                performance.update { it.copy(running = false) }
            }
        }
    }

    override fun onMeteredNetwork(): Boolean = try { metered() } catch (_: Exception) { false }


    /** The recording library's count and size, read off the main thread (it lists a folder) and once per refresh; the status shows the last value read. */
    @Volatile private var summary: Pair<Int, Long> = 0 to 0L

    private fun refreshSummary() {
        if (!backupOffered || engine == null) return
        appScope.launch(Dispatchers.IO) {
            val read = try { recordingSummary() } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
            if (read != summary) {
                summary = read
                status.update { it.copy(recordingCount = read.first, recordingBytes = read.second) }
            }
        }
    }

    private val mutable = MutableStateFlow(map(link.state.value, null))
    override val ui: StateFlow<CloudBackupUi> get() = mutable

    private val status = MutableStateFlow(readBackup(running = false, settingUp = false))
    override val backup: StateFlow<CloudBackupStatus> get() = status

    init {
        refreshSummary()
        if (backupOffered && engine != null) {
            // One atomic update: a tap that sets settingUp between the read and the write must not be overwritten with the old value.
            appScope.launch { running.collect { isRunning -> status.update { cur -> readBackup(running = cur.running, settingUp = cur.settingUp).copy(running = isRunning, message = cur.message) } } }
        }
    }

    private fun readBackup(running: Boolean = status.value.running, settingUp: Boolean = status.value.settingUp): CloudBackupStatus {
        if (!backupOffered || engine == null || index?.email() == null) return CloudBackupStatus()
        val last = engine.last()
        val lastRun = index.lastRun()
        return CloudBackupStatus(
            available = true, setUp = engine.isSetUp(), running = running, settingUp = settingUp,
            includeVersions = engine.includeVersions(), includeSettings = engine.includeSettings(),
            includeRecordings = engine.includeRecordings(), includeRouting = engine.includeRouting(), settingsNote = engine.settingsNote(), paused = engine.paused(),
            schedule = engine.schedule().mode, wifiOnly = engine.schedule().wifiOnly, chargingOnly = engine.schedule().chargingOnly,
            recordingCount = summary.first, recordingBytes = summary.second, recordingsLeft = engine.recordingsLeft(),
            lastBackupAt = last?.atMillis, lastBytes = last?.bytes, lastNotes = last?.notes, lastResult = lastRun?.code, lastRunAt = lastRun?.atMillis,
        )
    }

    // --- Restore ---

    private val restoreState = MutableStateFlow(CloudRestoreUi())
    override val restore: StateFlow<CloudRestoreUi> get() = restoreState
    private var session: BackupSession? = null
    /** The listing or restore in progress. Cancel, Disconnect and a new listing end it; a listing that ends after that closes its keys at once. */
    private var restoreJob: kotlinx.coroutines.Job? = null

    private fun closeSession() {
        session?.close()
        session = null
    }

    override fun findBackups(scope: CoroutineScope, password: CharArray?) {
        val restorer = restorer
        val stage = restoreState.value.stage
        if (restorer == null || !status.value.available || stage == RestoreStage.WORKING) {
            password?.fill('\u0000')
            return
        }
        closeSession()
        restoreJob?.cancel()
        restoreState.value = CloudRestoreUi(RestoreStage.WORKING)
        // Argon2id takes seconds, and a listing must finish if the screen goes away: it runs on the app scope.
        restoreJob = appScope.launch {
            try {
                val listed = restorer.list(password)
                // Cancelled (Cancel, Disconnect) while the password was being checked: the keys are wiped, not kept, and nothing is shown.
                if (!isActive) { (listed as? ListResult.Found)?.session?.close(); return@launch }
                when (val result = listed) {
                    is ListResult.Found -> {
                        session = result.session
                        restoreState.value = CloudRestoreUi(
                            RestoreStage.LISTED, result.session.choices.map { c -> RestoreChoiceUi(c.id, c.deviceLabel.ifBlank { "A phone" }, c.createdAt, c.notes?.items, c.settings != null, c.recordings.size, c.recordingBytes, c.routing != null) },
                            warning = result.session.rollbackWarning, skipped = result.session.skipped,
                            message = if (result.session.choices.isEmpty()) RESTORE_MESSAGES.getValue(RestoreFailure.NO_BACKUP) else null,
                        )
                    }
                    is ListResult.Failed -> restoreState.value = when (result.reason) {
                        RestoreFailure.NEEDS_PASSWORD -> CloudRestoreUi(RestoreStage.NEEDS_PASSWORD)
                        RestoreFailure.WRONG_PASSWORD, RestoreFailure.PASSWORD_CHANGED -> CloudRestoreUi(RestoreStage.NEEDS_PASSWORD, message = RESTORE_MESSAGES[result.reason])
                        else -> CloudRestoreUi(message = RESTORE_MESSAGES[result.reason])
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                restoreState.value = CloudRestoreUi(message = RESTORE_MESSAGES.getValue(RestoreFailure.SERVER))
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    override fun restoreBackup(scope: CoroutineScope, id: String, notes: Boolean, settings: Boolean, recordings: Boolean, allowMobileData: Boolean, routing: Boolean) {
        val restorer = restorer ?: return
        val open = session ?: return
        val current = restoreState.value
        if (current.stage != RestoreStage.LISTED) return
        val choice = open.choices.firstOrNull { it.id == id } ?: return
        restoreState.value = current.copy(stage = RestoreStage.WORKING, message = null)
        restoreJob = appScope.launch {
            try {
                val restored = restorer.restore(open, choice, notes, settings, recordings, allowMobileData, routing)
                if (!isActive) return@launch // cancelled meanwhile: the screen was already reset
                when (val result = restored) {
                    is RestoreResult.Done -> {
                        closeSession()
                        restoreState.value = CloudRestoreUi(RestoreStage.DONE, result = summaryText(result.summary, notes, settings, recordings, routing))
                    }
                    is RestoreResult.Failed -> restoreState.value = current.copy(stage = RestoreStage.LISTED, message = RESTORE_MESSAGES[result.reason])
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                restoreState.value = current.copy(stage = RestoreStage.LISTED, message = RESTORE_MESSAGES.getValue(RestoreFailure.SERVER))
            }
        }
    }

    override fun dismissRestore() {
        restoreJob?.cancel()
        restoreJob = null
        closeSession()
        restoreState.value = CloudRestoreUi()
    }

    private fun summaryText(summary: RestoreSummary, notes: Boolean, settings: Boolean, recordings: Boolean, routing: Boolean): String = buildString {
        if (notes) append("Restored ${summary.added} notes; skipped ${summary.skipped} that were already here. ${summary.conflicts} conflicting edits were kept as separate notes.")
        if (settings) {
            if (isNotEmpty()) append(' ')
            append(if (summary.settingsApplied == true) "Settings restored." else "Settings could not be restored.")
            if (summary.polishingDropped) append(" The polishing style in this backup could not be restored.")
            if (summary.languagePairDropped) append(" Two-language setting skipped (not valid).")
            if (summary.snippetsLine.isNotEmpty()) append(' ').append(summary.snippetsLine).append('.')
        }
        if (recordings) {
            if (isNotEmpty()) append(' ')
            append("Restored ${summary.recordingsAdded} recordings; skipped ${summary.recordingsSkipped} that were already here.")
            if (summary.recordingsConflicts > 0) append(" ${summary.recordingsConflicts} were kept as they are on this phone because another recording has the same id.")
            if (summary.recordingsFailed > 0) append(" ${summary.recordingsFailed} could not be restored.")
            if (summary.recordingsNoSpace > 0) append(" ${summary.recordingsNoSpace} need more free space on this phone and were left.")
            summary.stoppedBy?.let { append(" Stopped early: ${STOPPED_TEXT[it] ?: "something went wrong"}. Restore again to continue; what arrived is kept.") }
        }
        if (routing && summary.routingLine.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append(summary.routingLine.trimEnd('.')).append('.')
        }
    }

    override fun setIncludeRouting(on: Boolean) {
        engine?.setIncludeRouting(on)
        status.value = readBackup()
    }

    override fun setComponents(includeVersions: Boolean, includeSettings: Boolean, includeRecordings: Boolean) {
        engine?.setComponents(includeVersions, includeSettings, includeRecordings)
        status.value = readBackup()
    }

    override fun setSchedule(mode: String, wifiOnly: Boolean, chargingOnly: Boolean) {
        val current = status.value
        if (engine == null || !current.available || !current.setUp || mode !in ScheduleSettings.MODES) return
        val settings = ScheduleSettings(mode, wifiOnly, chargingOnly)
        if (!engine.setSchedule(settings)) return
        // Work that cannot be queued (WorkManager not ready) leaves the choice saved; the next change or start applies it.
        try { applySchedule(settings) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        status.value = readBackup()
    }

    override fun backUpNow() {
        val current = status.value
        if (!current.available || !current.setUp || current.running || current.paused != null) return
        status.value = current.copy(running = true, message = null)
        enqueueRun()
    }

    override fun setUpBackup(scope: CoroutineScope, password: CharArray, includeVersions: Boolean, includeSettings: Boolean) {
        // Every way out wipes the typed password, not only the one that ends in a try.
        if ((BuildConfig.OWNER_BACKUP_VALIDATION && !performance.value.passed) ||
            engine == null || status.value.settingUp || !status.value.available) {
            password.fill('\u0000')
            return
        }
        status.value = status.value.copy(settingUp = true, message = null)
        // The key derivation takes seconds and the work must finish if the screen goes away: it runs on the app scope.
        appScope.launch {
            val result = try {
                engine.setUp(password, includeVersions, includeSettings)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SetUpResult.SERVER
            } finally {
                password.fill('\u0000')
            }
            status.value = readBackup().copy(settingUp = false, message = SETUP_MESSAGES[result])
        }
    }

    private fun map(state: LinkState, message: String?) = when (state) {
        LinkState.NoPlayServices -> CloudBackupUi(CloudBackupMode.NEEDS_PLAY_SERVICES)
        LinkState.Disconnected -> CloudBackupUi(CloudBackupMode.OFF, message = message)
        LinkState.Connecting -> CloudBackupUi(CloudBackupMode.CONNECTING)
        LinkState.Disconnecting -> CloudBackupUi(CloudBackupMode.DISCONNECTING)
        is LinkState.Connected -> CloudBackupUi(CloudBackupMode.ON, state.email, message)
    }

    override fun refresh() {
        link.refresh()
        mutable.value = map(link.state.value, null)
        status.value = readBackup().copy(message = status.value.message)
        refreshSummary()
    }

    /**
     * Runs [block] on [scope]. Whatever goes wrong becomes [failure], a short message; nothing escapes to crash the app. If the scope is
     * cancelled, the section is shown as the link now stands (a connect dropped before consent is off again).
     */
    private fun guarded(scope: CoroutineScope, failure: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                mutable.value = map(link.state.value, null)
                throw e
            } catch (_: Exception) {
                link.refresh(force = true)
                mutable.value = map(link.state.value, failure)
            }
        }
    }

    override fun connect(scope: CoroutineScope, launchResolution: (IntentSender, Long) -> Unit) {
        val busy = mutable.value.mode
        if (busy == CloudBackupMode.CONNECTING || busy == CloudBackupMode.DISCONNECTING) return
        mutable.value = CloudBackupUi(CloudBackupMode.CONNECTING)
        guarded(scope, MESSAGES.getValue("AUTH")) { handle(link.connect(), launchResolution) }
    }

    override fun resolutionResult(scope: CoroutineScope, data: Intent?, flow: Long) {
        guarded(scope, MESSAGES.getValue("AUTH")) { handle(link.resolved(data, flow), null) }
    }

    private fun handle(step: ConnectStep, launchResolution: ((IntentSender, Long) -> Unit)?) {
        when (step) {
            ConnectStep.Done -> mutable.value = map(link.state.value, null)
            is ConnectStep.Resolve -> {
                if (launchResolution == null) mutable.value = map(link.state.value, MESSAGES.getValue("AUTH"))
                else launchResolution(step.intentSender, step.flow)
            }
            is ConnectStep.Failed ->
                // A stale result changes nothing on screen; BUSY means a connect is already under way.
                if (step.reason == "BUSY" || step.reason == "STALE") mutable.value = map(link.state.value, null)
                else mutable.value = map(link.state.value, MESSAGES[step.reason] ?: MESSAGES.getValue("AUTH"))
        }
    }

    // --- Change password, start over, delete backups ---

    /**
     * Runs one of the account actions and shows the outcome. Returns the message for a problem, or null when it finished. A Start over or a deletion
     * that stops part way leaves backing up paused (the old key must not be put back); the message says so, and does not claim nothing was lost.
     */
    private suspend fun runAdmin(passwords: List<CharArray>, ok: String, destructive: Boolean, work: suspend (GoogleBackupAdmin) -> AdminResult): String? {
        val engine = admin
        val current = status.value
        // Every way out wipes what was typed.
        if (engine == null || !current.available || !current.setUp || current.adminBusy || current.running || current.settingUp) {
            passwords.forEach { it.fill('\u0000') }
            return BUSY_MESSAGE
        }
        status.update { it.copy(adminBusy = true, message = null) }
        val result = try {
            work(this.admin!!)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            AdminResult.SERVER
        } finally {
            passwords.forEach { it.fill('\u0000') }
        }
        // INCOMPLETE is a change that took effect: the dialog closes, and the screen says truthfully what is left to do.
        val finished = result == AdminResult.DONE || result == AdminResult.INCOMPLETE
        val problem = if (finished) null else messageFor(result, destructive && this.engine?.paused() != null)
        status.update {
            readBackup().copy(adminBusy = false, adminDone = it.adminDone + if (finished) 1 else 0, message = if (result == AdminResult.INCOMPLETE) INCOMPLETE_MESSAGE else problem ?: ok)
        }
        return problem
    }

    private fun administer(passwords: List<CharArray>, ok: String, destructive: Boolean = false, work: suspend (GoogleBackupAdmin) -> AdminResult) {
        if (admin == null || !status.value.available || !status.value.setUp || status.value.adminBusy || status.value.running || status.value.settingUp) {
            passwords.forEach { it.fill('\u0000') }
            return
        }
        appScope.launch { runAdmin(passwords, ok, destructive, work) }
    }

    private fun messageFor(result: AdminResult, pausedNow: Boolean): String {
        val base = ADMIN_MESSAGES[result] ?: "Something went wrong."
        // "Nothing was lost; try again" is true of a password change, not of a deletion that started.
        return if (pausedNow) PAUSED_MESSAGES[result] ?: ("$base Backing up is paused until you try again.") else base
    }

    override fun changePassword(scope: CoroutineScope, old: CharArray?, newPassword: CharArray) =
        administer(listOfNotNull(old, newPassword), "Backup password changed. Other phones keep working; use the new password to restore.") {
            it.changePassword(if (old == null) OldProof.ScreenLock else OldProof.Password(old.copyOf()), newPassword.copyOf())
        }

    override fun startOver(scope: CoroutineScope, newPassword: CharArray) =
        administer(listOf(newPassword), "Started over. Your old backups were deleted; other phones will ask for the new password.", destructive = true) { it.startOver(newPassword.copyOf()) }

    override fun deleteBackups(scope: CoroutineScope) =
        administer(emptyList(), "Your backups were deleted from Google. Notes on this phone stay. Backing up is off.", destructive = true) { it.deleteBackups() }

    override suspend fun deleteBackupsAndWait(): String? =
        runAdmin(emptyList(), "Your backups were deleted from Google. Notes on this phone stay. Backing up is off.", destructive = true) { it.deleteBackups() }

    override fun disconnect(scope: CoroutineScope, alsoDeleteBackups: Boolean) {
        val engine = admin
        if (!alsoDeleteBackups || engine == null || !status.value.setUp) return disconnect(scope)
        if (mutable.value.mode == CloudBackupMode.DISCONNECTING || status.value.adminBusy) return
        status.update { it.copy(adminBusy = true, message = null) }
        appScope.launch {
            val result = try { engine.deleteBackups() } catch (e: CancellationException) { throw e } catch (_: Exception) { AdminResult.SERVER }
            status.update { readBackup().copy(adminBusy = false, message = if (result == AdminResult.DONE) null else ADMIN_MESSAGES[result]) }
            // If the backups could not be deleted nothing is disconnected: the user chose both.
            if (result == AdminResult.DONE) disconnect(scope) else mutable.value = map(link.state.value, "Your backups could not be deleted (some may be gone), so Google is still connected. Backing up is paused until you try again.")
        }
    }

    override fun disconnect(scope: CoroutineScope) {
        if (mutable.value.mode == CloudBackupMode.DISCONNECTING) return
        dismissRestore() // a restore session holds keys in memory; Disconnect ends it
        link.beginDisconnect()
        mutable.value = CloudBackupUi(CloudBackupMode.DISCONNECTING)
        guarded(appScope, DISCONNECT_FAILED) {
            val result = link.disconnect()
            mutable.value = map(link.state.value, if (result.revoked) null else REVOKE_FAILED)
        }
    }

    companion object {
        private val MESSAGES = mapOf(
            "CANCELED" to "Google account not connected.",
            "NO_PLAY_SERVICES" to CloudBackup.NEEDS_PLAY_SERVICES_LINE,
            "NO_EMAIL" to "Google did not share the account. Try again.",
            "NETWORK" to "Could not reach Google. Check the connection and try again.",
            "AUTH" to "Could not connect the Google account. Try again.",
            "STORAGE" to "Could not save the connection on this phone. Try again.",
        )
        private const val DISCONNECT_FAILED = "Something went wrong while disconnecting. Try again."
        private const val REVOKE_FAILED = "Disconnected. Google could not be reached, so remove BabbleScribe in your Google Account under Third party connections."

        private const val BUSY_MESSAGE = "A backup or another change is running. Wait for it to finish, then delete the backups in Settings, Backup and restore."
        private val PAUSED_MESSAGES = mapOf(
            AdminResult.NETWORK to "Could not reach Google part way. Some backups may be gone. Backing up is paused until you try again.",
            AdminResult.SERVER to "Google Drive did not finish. Some backups may be gone. Backing up is paused until you try again.",
            AdminResult.AUTH to "Google needs you to connect the account again. Backing up is paused until you try again.",
        )

        private const val KEY_FILES_MESSAGE = "Far too many unexpected files sit where BabbleScribe keeps its backup key in your Google Drive. Nothing was changed. A phone that already backs up here removes the fake ones over the next backups; or use Start over."
        private const val PASSWORD_CHANGED_MESSAGE = "This backup's password was changed. Use the new password."
        private const val INCOMPLETE_MESSAGE = "Your password was changed, but the old copy of the key could not be removed from Google yet. Until it is, the old password may still open older copies. New phones refuse it. BabbleScribe will try again on the next backup."

        private val ADMIN_MESSAGES = mapOf(
            AdminResult.SUPERSEDED to "Another phone changed the password at the same moment, and its password is the one in force. Your change was withdrawn; the old password is not back.",
            AdminResult.PAUSED to "Backing up is paused because a Start over or a deletion did not finish. Finish it first.",
            AdminResult.WRONG_PASSWORD to "That is not your current backup password.",
            AdminResult.NOT_SET_UP to "Turn on backup first.",
            AdminResult.NOT_CONNECTED to "Connect a Google account first.",
            AdminResult.NOT_OFFERED to "Not available in this version yet.",
            AdminResult.AUTH to "Google needs you to connect the account again.",
            AdminResult.NETWORK to "Could not reach Google. Check the connection and try again.",
            AdminResult.SERVER to "Google Drive did not finish the change. Nothing was lost; try again.",
            AdminResult.OUT_OF_MEMORY to "Not enough memory on this phone. Close other apps and try again.",
            AdminResult.KEY_CHANGED to "Your Google backup was reset on another phone.",
            AdminResult.STORAGE to "Could not save the change on this phone. Try again.",
            AdminResult.INCOMPLETE to INCOMPLETE_MESSAGE,
            AdminResult.KEY_FILES to KEY_FILES_MESSAGE,
        )

        private val STOPPED_TEXT = mapOf(
            RestoreFailure.NETWORK to "could not reach Google",
            RestoreFailure.AUTH to "Google needs you to connect the account again",
            RestoreFailure.SERVER to "Google Drive did not answer as expected",
            RestoreFailure.METERED to "you are no longer on Wi-Fi and have not agreed to use mobile data",
        )

        private val RESTORE_MESSAGES = mapOf(
            RestoreFailure.NOT_OFFERED to "Restoring is not available in this version yet.",
            RestoreFailure.NOT_CONNECTED to "Connect a Google account first.",
            RestoreFailure.AUTH to "Google needs you to connect the account again.",
            RestoreFailure.NETWORK to "Could not reach Google. Check the connection and try again.",
            RestoreFailure.SERVER to "Google Drive did not answer as expected. Try again later.",
            RestoreFailure.NO_BACKUP to "No BabbleScribe backup in this Google account.",
            RestoreFailure.NEEDS_PASSWORD to "Enter your backup password.",
            RestoreFailure.WRONG_PASSWORD to "That password does not open this backup.",
            RestoreFailure.KEY_CHANGED to "Your Google backup was reset on another phone.",
            RestoreFailure.PASSWORD_CHANGED to PASSWORD_CHANGED_MESSAGE,
            RestoreFailure.KEY_FILES to KEY_FILES_MESSAGE,
            RestoreFailure.OUT_OF_MEMORY to "Not enough memory on this phone. Close other apps and try again.",
            RestoreFailure.INCOMPLETE to "This backup is incomplete in your Google account. Nothing was restored.",
            RestoreFailure.CORRUPT to "This backup could not be verified, so nothing was restored.",
            RestoreFailure.LOCAL to "The notes could not be saved on this phone. Nothing was changed.",
            RestoreFailure.STALE to "That backup is no longer available. Look again.",
            RestoreFailure.METERED to "You are no longer on Wi-Fi, so the recordings were not restored. Connect to Wi-Fi, or restore again and agree to use mobile data.",
        )

        private val SETUP_MESSAGES = mapOf(
            SetUpResult.DONE to null,
            SetUpResult.WRONG_PASSWORD to "That password does not open the backup in this Google account.",
            SetUpResult.PASSWORD_CHANGED to PASSWORD_CHANGED_MESSAGE,
            SetUpResult.KEY_FILES to KEY_FILES_MESSAGE,
            SetUpResult.NOT_CONNECTED to "Connect a Google account first.",
            SetUpResult.NOT_OFFERED to "Backing up is not available in this version yet.",
            SetUpResult.AUTH to "Google needs you to connect the account again.",
            SetUpResult.NETWORK to "Could not reach Google. Check the connection and try again.",
            SetUpResult.SERVER to "Google Drive did not answer as expected. Try again later.",
            SetUpResult.OUT_OF_MEMORY to "Not enough memory to check the password. Close other apps and try again.",
            SetUpResult.STORAGE to "Could not save the backup keys on this phone. Try again.",
        )

        @Volatile private var instance: GoogleCloudBackup? = null

        fun get(context: Context): GoogleCloudBackup = instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

        private fun build(context: Context): GoogleCloudBackup {
            val runtime = GoogleBackupRuntime.get(context)
            return GoogleCloudBackup(
                runtime.link, engine = runtime.backup, index = runtime.index, backupOffered = GoogleBackupAvailability.offered,
                // WorkManager is only asked for in builds that offer backing up, and a phone or test where it is not set up just reports "idle".
                running = if (!GoogleBackupAvailability.offered) emptyFlow() else runCatching {
                    val manager = WorkManager.getInstance(context)
                    runningFlow { manager.getWorkInfosForUniqueWorkFlow(it) }
                }.getOrDefault(emptyFlow()),
                enqueueRun = { GoogleBackupWorker.enqueue(context) },
                passwordRules = BackupPasswordRules,
                restorer = runtime.restore,
                recordingSummary = { localRecordingSummary(VoiceRecordingStore.get(context).root) },
                applySchedule = { GoogleBackupScheduler.apply(context, it) },
                metered = { (context.getSystemService(android.net.ConnectivityManager::class.java))?.isActiveNetworkMetered == true },
                admin = runtime.admin,
            )
        }

        const val WORK_PERIODIC = GoogleBackupRuntime.WORK_PERIODIC
        const val WORK_RUN = GoogleBackupRuntime.WORK_RUN
    }
}
