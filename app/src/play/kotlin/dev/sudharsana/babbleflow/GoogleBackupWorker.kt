package dev.sudharsana.babbleflow

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * One Google backup run (ADR-008 section 7). No foreground service: it runs as ordinary background work on the network the user chose,
 * and cancelling it (Disconnect, the system) leaves the upload in progress saved so the next run continues it. The result of every run
 * is in the sealed index; nothing is shown from here.
 */
open class GoogleBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    /** The engine, the follow-up request and the notices: replaced in tests, so the wiring below is run for real with a fake of each. */
    internal open fun backup(): GoogleBackup = GoogleBackupRuntime.get(applicationContext).backup
    internal open fun followUp(scheduled: Boolean) = enqueue(applicationContext, scheduled, ExistingWorkPolicy.APPEND_OR_REPLACE)
    internal open fun notify(code: String): Boolean = BackupNotifier.post(applicationContext, code)
    internal open fun clearNotice() = BackupNotifier.clear(applicationContext)

    override suspend fun doWork(): Result {
        val scheduled = inputData.getBoolean(GoogleBackupScheduler.INPUT_SCHEDULED, false)
        val code = runOnce(backup(), scheduled, followUp = ::followUp, notify = ::notify, clear = ::clearNotice)
        return resultFor(code, runAttemptCount)
    }

    companion object {
        /**
         * `OK` succeeds, and so does `CONTINUE` (the next slice is queued by [doWork]); `NETWORK` and `SERVER` are tried again a few times; every other code is final (the user or the account must act),
         * including `NOT_OFFERED`: a build that does not offer backing up never runs one, however the work got queued.
         */
        internal fun resultFor(code: String, attempt: Int): Result = when (code) {
            "OK", "CONTINUE" -> Result.success()
            "NETWORK", "SERVER" -> if (attempt < MAX_ATTEMPTS) Result.retry() else Result.failure()
            else -> Result.failure()
        }

        const val MAX_ATTEMPTS = 3

        /**
         * One run and what follows it. [scheduled] is whether this work was the automatic one: a run that stopped for time queues its follow-up
         * slice with the same flag (so it keeps the charging and battery rules of an automatic run, or none for Back up now), and only an automatic
         * run can raise a notice. Returns the result code.
         */
        internal suspend fun runOnce(engine: GoogleBackup, scheduled: Boolean, followUp: (scheduled: Boolean) -> Unit, notify: (String) -> Boolean, clear: () -> Unit): String {
            val result = engine.run()
            if (result.code == "CONTINUE") followUp(scheduled)
            if (scheduled) engine.afterScheduledRun(notify, clear)
            return result.code
        }

        /**
         * One run now, under the saved settings: the network the user chose, and for a [scheduled] run (the continuation of an automatic one) the
         * charging and battery rules too. Back up now is not scheduled, so it ignores charging. An unfinished request is kept, not doubled.
         */
        fun enqueue(context: Context, scheduled: Boolean = false, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val settings = GoogleBackupRuntime.get(context).backup.schedule()
            WorkManager.getInstance(context).enqueueUniqueWork(GoogleBackupRuntime.WORK_RUN, policy, request(settings, scheduled))
        }

        /** The one time request for [settings]: what Back up now and every continuation ask WorkManager for. */
        internal fun request(settings: ScheduleSettings, scheduled: Boolean): androidx.work.OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<GoogleBackupWorker>()
                .setConstraints(GoogleBackupScheduler.constraints(settings, scheduled))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, GoogleBackupScheduler.BACKOFF.toMillis(), TimeUnit.MILLISECONDS)
                .setInputData(androidx.work.workDataOf(GoogleBackupScheduler.INPUT_SCHEDULED to scheduled))
                .build()
    }
}
