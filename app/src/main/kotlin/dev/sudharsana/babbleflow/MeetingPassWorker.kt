package dev.sudharsana.babbleflow

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * "When charging" (ADR-011 section 3, D2): a WorkManager job with a charging constraint, unique per meeting, that only posts the notification
 * "Charging · tap to find who spoke". It never starts [MeetingPassService], never reads audio or keys and never changes a meeting: a worker is a
 * background start, and Android 12 and later refuse a foreground service from one. The tap opens the Meeting screen, which opens the meeting view
 * for [PENDING_PREF]'s id, and the pass starts from there with the user looking at it.
 */
class MeetingPassWorker(private val app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(ID)?.takeIf { NoteLabels.ID.matches(it) } ?: return Result.failure()
        MeetingChargingNotice.post(app, id)
        return Result.success()
    }

    companion object {
        const val ID = "meeting_id"
        const val NOTIFICATION_ID = 52
        /** The meeting the charging notification is about. Read and cleared by the Meeting screen, so the tap never trusts an intent extra. */
        const val PENDING_PREF = "meeting_charging_open"
        fun uniqueName(noteId: String) = "meeting-pass-$noteId"

        /** Queues the notification for when the phone is charging. One job per meeting: asking twice keeps the first. */
        fun enqueue(c: Context, noteId: String) {
            if (!NoteLabels.ID.matches(noteId)) return
            val request = OneTimeWorkRequestBuilder<MeetingPassWorker>().setInputData(Data.Builder().putString(ID, noteId).build())
                .setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()
            WorkManager.getInstance(c.applicationContext).enqueueUniqueWork(uniqueName(noteId), ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * Posts "Charging · tap to find who spoke" for a meeting that is still waiting. It reads the meeting record (status only) and writes one app setting
 * naming the meeting; it never touches audio or keys and starts no service. True when a notification was posted.
 */
internal object MeetingChargingNotice {
    fun post(c: Context, noteId: String): Boolean {
        val app = c.applicationContext
        // Only a meeting that is still waiting gets a notification: gone, running or already found means nothing to say.
        val waiting = runCatching { MeetingRuntime.get(app).getMeeting(noteId, TranscriptRepository.get(app).policy().epoch) }.getOrNull()
            ?.takeIf { it.status == MeetingStatus.RECORDED || it.status == MeetingStatus.FAILED } ?: return false
        return runCatching {
            app.appPrefs().edit().putString(MeetingPassWorker.PENDING_PREF, waiting.noteId).apply()
            val manager = app.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(MeetingPassService.CHANNEL, app.getString(R.string.meeting_pass_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            val open = PendingIntent.getActivity(app, 51, Intent(app, MainActivity::class.java).putExtra("screen", Routes.MEETING)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(MeetingPassWorker.NOTIFICATION_ID, NotificationCompat.Builder(app, MeetingPassService.CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(app.getString(R.string.meeting_charging_title)).setContentText(app.getString(R.string.meeting_charging_text))
                .setContentIntent(open).setAutoCancel(true).setSilent(true).build())
            true
        }.getOrDefault(false)
    }
}
