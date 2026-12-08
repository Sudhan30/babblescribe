package dev.sudharsana.babbleflow

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * When and how the phone backs up by itself (ADR-008 section 7). [mode] is `off`, `daily` or `weekly`. [wifiOnly] asks for an unmetered
 * network (otherwise any connected one, roaming allowed by WorkManager's own rules); [chargingOnly] applies to automatic runs only, because
 * Back up now is a tap by someone who is there.
 */
internal data class ScheduleSettings(val mode: String = OFF, val wifiOnly: Boolean = true, val chargingOnly: Boolean = true) {
    val automatic get() = mode == DAILY || mode == WEEKLY

    companion object {
        const val OFF = "off"
        const val DAILY = "daily"
        const val WEEKLY = "weekly"
        val MODES = setOf(OFF, DAILY, WEEKLY)
    }
}

/** The one place that turns [ScheduleSettings] into WorkManager requests. No foreground service, no expedited work, no new permission. */
internal object GoogleBackupScheduler {
    const val INPUT_SCHEDULED = "scheduled"
    /** Automatic runs start in the quiet hours: the next 02:00 local time, then every period, with a window to let the system pick a good moment. */
    const val START_HOUR = 2
    val FLEX: Duration = Duration.ofHours(6)
    val BACKOFF: Duration = Duration.ofMinutes(30)

    /** Back up now and its continuations ignore charging; automatic runs and their continuations follow the settings. */
    fun constraints(settings: ScheduleSettings, scheduled: Boolean): Constraints = Constraints.Builder()
        // Not on Wi-Fi only: any network, but not while roaming (ADR-008 section 7).
        .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.NOT_ROAMING)
        .setRequiresCharging(scheduled && settings.chargingOnly)
        .setRequiresBatteryNotLow(scheduled)
        .build()

    fun period(settings: ScheduleSettings): Duration = if (settings.mode == ScheduleSettings.WEEKLY) Duration.ofDays(7) else Duration.ofDays(1)

    /**
     * The delay to give WorkManager so the first run window opens at [START_HOUR] local time. WorkManager opens the first window an interval minus
     * the flex after the initial delay, so that part is taken off: the window is [START_HOUR] to [START_HOUR] plus the flex. The start is the first
     * such time at least that far away (the delay cannot be negative), so the first run is at most a day later than the next 02:00 for a daily
     * schedule.
     */
    fun initialDelay(now: ZonedDateTime, period: Duration = Duration.ofDays(1)): Duration {
        val lead = period.minus(FLEX)
        var start = now.withHour(START_HOUR).withMinute(0).withSecond(0).withNano(0)
        if (!start.isAfter(now)) start = start.plusDays(1)
        while (Duration.between(now, start) < lead) start = start.plusDays(1)
        return Duration.between(now, start).minus(lead)
    }

    /** The periodic request for [settings], or null when automatic backups are off. */
    fun request(settings: ScheduleSettings, now: ZonedDateTime = ZonedDateTime.now()): PeriodicWorkRequest? {
        if (!settings.automatic) return null
        val period = period(settings)
        return PeriodicWorkRequest.Builder(GoogleBackupWorker::class.java, period.toMillis(), TimeUnit.MILLISECONDS, FLEX.toMillis(), TimeUnit.MILLISECONDS)
            .setConstraints(constraints(settings, scheduled = true))
            .setInitialDelay(initialDelay(now, period).toMillis(), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF.toMillis(), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(INPUT_SCHEDULED to true))
            .build()
    }

    /** Puts the periodic work in line with [settings]: updated in place, or cancelled when off. */
    fun apply(context: Context, settings: ScheduleSettings) {
        val manager = WorkManager.getInstance(context)
        val request = request(settings)
        if (request == null) manager.cancelUniqueWork(GoogleBackupRuntime.WORK_PERIODIC)
        else manager.enqueueUniquePeriodicWork(GoogleBackupRuntime.WORK_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

/**
 * When the user must be told (ADR-008 section 7): the account needs connecting again (`AUTH`), Google storage is full (`QUOTA`) or the backup
 * was reset on another phone (`KEY_CHANGED`), and either three runs in a row have failed or seven days have passed without a good one while
 * automatic backups were on. Network trouble never notifies: a day in airplane mode is not a reason to bother anyone. One notice per
 * trouble; a good run clears it.
 */
internal object BackupAlert {
    const val FAILED_IN_A_ROW = 3
    const val DAYS_WITHOUT_SUCCESS = 7
    val CODES = setOf("AUTH", "QUOTA", "KEY_CHANGED", "KEY_FILES")

    /** A run that moved the backup along. */
    private fun good(code: String) = code == "OK" || code == "CONTINUE"

    /**
     * The code to tell the user about, or null. [runs] is the log (oldest first), [lastGoodAt] the time of the last committed backup (or when
     * automatic backups were turned on, if none yet), [alerted] the code already shown for the current trouble.
     */
    fun due(runs: List<BackupRun>, automatic: Boolean, now: Long, lastGoodAt: Long?, alerted: String?): String? {
        if (!automatic || runs.isEmpty()) return null
        val latest = runs.last().code
        if (latest !in CODES || latest == alerted) return null
        val failedInARow = runs.reversed().takeWhile { !good(it.code) }.size
        val sevenDays = lastGoodAt != null && now - lastGoodAt >= DAYS_WITHOUT_SUCCESS * 24L * 3_600_000L
        return if (failedInARow >= FAILED_IN_A_ROW || sevenDays) latest else null
    }

    /** The notice text for [code], in the phone's language. */
    fun message(context: Context, code: String): String = context.getString(
        when (code) {
            "AUTH" -> R.string.l10n_bk_result_auth
            "QUOTA" -> R.string.l10n_fin_c_bk_notice_quota
            "KEY_FILES" -> R.string.l10n_fin_c_bk_notice_key_files
            else -> R.string.l10n_fin_c_bk_reset_elsewhere
        },
    )
}

/** The "Backup" notification channel (low importance, no sound) and the one notice. Uses the permission the app already has. */
internal object BackupNotifier {
    const val CHANNEL = "backup"
    const val ID = 4401

    fun post(context: Context, code: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.l10n_fin_c_bk_notice_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        manager.notify(ID, NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(context.getString(R.string.l10n_fin_c_bk_notice_title)).setContentText(BackupAlert.message(context, code)).setContentIntent(open).setAutoCancel(true).build())
        return true
    }

    fun clear(context: Context) { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
}
