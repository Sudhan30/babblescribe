package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Which Android mechanism keeps a model download alive when the screen turns off or the app leaves the screen. */
internal enum class DownloadHostPath { USER_INITIATED_JOB, FOREGROUND_SERVICE }

/**
 * Keeps [ModelDownloader] running in the background. The engine is shared: this only hosts it.
 * Android 14 and newer: a user initiated data transfer job. Android 11 to 13: a foreground service of type dataSync.
 */
internal object ModelDownloadHost {
    const val JOB_ID = 7301
    internal const val JOB_NAMESPACE = "model_downloads"
    internal const val CHANNEL = "model_downloads"
    internal const val ONGOING_ID = 7302

    internal fun pathFor(sdk: Int) =
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) DownloadHostPath.USER_INITIATED_JOB else DownloadHostPath.FOREGROUND_SERVICE

    /** Starts the host for the downloads already running. Never throws: the engine keeps working in the app process either way. */
    fun ensureRunning(ctx: Context): DownloadHostPath? {
        val app = ctx.applicationContext
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                scheduleJob(app)
                DownloadHostPath.USER_INITIATED_JOB
            } else {
                ContextCompat.startForegroundService(app, Intent(app, ModelDownloadService::class.java))
                DownloadHostPath.FOREGROUND_SERVICE
            }
        }.onFailure { android.util.Log.w("ModelDownloadHost", "Could not start the download host; the download keeps running in the app", it) }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scheduleJob(app: Context) {
        // Our own namespace: WorkManager hands out job ids from the same default space and would one day replace ours.
        val scheduler = namespacedScheduler(app)
        // A job that is already waiting or running picks up new downloads through the engine, and scheduling again would restart it.
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val bytes = ModelDownloader.pending(app).mapNotNull { a -> ModelDownloader.find(a) }
            .sumOf { it.sizeMb * 1024L * 1024L }.coerceAtLeast(1L)
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, ModelDownloadJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setEstimatedNetworkBytes(bytes, 0L)
            .build()
        check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Job was not scheduled" }
    }

    /** Picks the namespace of a scheduler. Robolectric cannot make real namespaced schedulers, so a test replaces this. */
    @Volatile @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    internal var forNamespace: (JobScheduler, String) -> JobScheduler = { scheduler, namespace -> scheduler.forNamespace(namespace) }
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    internal fun namespaced(ctx: Context): JobScheduler = namespacedScheduler(ctx)
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun namespacedScheduler(ctx: Context): JobScheduler = forNamespace(ctx.getSystemService(JobScheduler::class.java), JOB_NAMESPACE)

    /** Drops the scheduled job (a cancel with nothing left to download). Never throws. */
    fun cancelScheduled(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching { namespacedScheduler(ctx).cancel(JOB_ID) }
    }

    fun channel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, ctx.getString(R.string.model_download_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    /** Opens the Models screen. The `screen` extra is needed: MainActivity stays where it is for an intent without one. */
    internal fun openApp(ctx: Context) = PendingIntent.getActivity(ctx, 7303,
        Intent(ctx, MainActivity::class.java).putExtra("screen", Routes.MODELS).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** A broadcast, not a service start: cancelling must not start, restart or change the stickiness of the download host. */
    private fun cancelIntent(ctx: Context, model: Model) = PendingIntent.getBroadcast(ctx, model.archive.hashCode(),
        Intent(ctx, ModelDownloadCancelReceiver::class.java).setAction(ModelDownloadCancelReceiver.ACTION_CANCEL)
            .putExtra(ModelDownloadCancelReceiver.EXTRA_ARCHIVE, model.archive),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** The ongoing notification: model name, percent and a Cancel action. */
    fun ongoing(ctx: Context): Notification {
        val model = ModelDownloader.activeModels().firstOrNull()
        val state = model?.let { ModelDownloader.state(it) }
        val b = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(openApp(ctx)).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (model == null) return b.setContentTitle(ctx.getString(R.string.model_download_generic_title)).setContentText(ctx.getString(R.string.model_download_finishing)).build()
        val more = ModelDownloader.waitingCount(ctx)
        b.setContentTitle(model.name).addAction(0, ctx.getString(R.string.cancel), cancelIntent(ctx, model))
        when (state) {
            is DownloadState.Downloading -> {
                val pct = (state.progress * 100).toInt().coerceIn(0, 100)
                b.setContentText(if (more > 0) ctx.getString(R.string.model_download_progress_more, pct, more) else ctx.getString(R.string.model_download_progress, pct)).setProgress(100, pct, state.progress <= 0f)
            }
            DownloadState.Extracting -> b.setContentText(ctx.getString(R.string.model_download_installing)).setProgress(0, 0, true)
            else -> b.setContentText(ctx.getString(R.string.model_download_starting)).setProgress(0, 0, true)
        }
        return b.build()
    }

    internal const val PAUSED_ID = 7399

    /** Said when Android's time limit paused the downloads. Progress is kept; the Models screen continues it. */
    fun pausedNotice(ctx: Context, title: String) {
        runCatching {
            channel(ctx)
            val text = ctx.getString(R.string.model_download_paused_text)
            val n = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(ctx)).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true).build()
            ctx.getSystemService(NotificationManager::class.java).notify(PAUSED_ID, n)
        }
    }

    /** Job stop reasons that are the user's or the app's own choice (JobParameters.STOP_REASON_CANCELLED_BY_APP, STOP_REASON_USER). Every other stop is the system's. */
    internal fun systemStopped(stopReason: Int) = stopReason != 1 && stopReason != 13

    /** One short notification when a download ends: ready, or stopped with progress kept. A cancel posts nothing. */
    fun finished(ctx: Context, model: Model, state: DownloadState) {
        val text = when {
            state is DownloadState.Done -> ctx.getString(R.string.model_download_ready)
            state is DownloadState.Error && state.kind == DownloadFailure.CANCELLED -> return
            state is DownloadState.Error && state.kind == DownloadFailure.NETWORK -> ctx.getString(R.string.model_download_stopped)
            state is DownloadState.Error -> DownloadMessages.text(ctx, state)
            else -> return
        }
        channel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(model.name).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp(ctx)).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true).build()
        runCatching { ctx.getSystemService(NotificationManager::class.java).notify(7400 + (model.archive.hashCode() and 0xff), n) }
    }
}

/** Foreground service host for Android 11 to 13. Also handles the notification's Cancel action on every version. */
class ModelDownloadService : Service() {
    private val observer = object : DownloadObserver {
        private var lastPercent = -1
        override fun onState(model: Model, state: DownloadState) {
            if (state is DownloadState.Done || state is DownloadState.Error) ModelDownloadHost.finished(this@ModelDownloadService, model, state)
            val pct = ((state as? DownloadState.Downloading)?.progress?.times(100))?.toInt() ?: -1
            if (state is DownloadState.Downloading && pct == lastPercent) return
            lastPercent = pct
            runCatching { getSystemService(NotificationManager::class.java).notify(ModelDownloadHost.ONGOING_ID, ModelDownloadHost.ongoing(this@ModelDownloadService)) }
        }
        override fun onIdle() {
            if (ModelDownloader.activeModels().isNotEmpty()) return // a restart took over between the last exit and this call
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ModelDownloadHost.channel(this)
        val n = ModelDownloadHost.ongoing(this)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ModelDownloadHost.ONGOING_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ModelDownloadHost.ONGOING_ID, n)
        } catch (e: RuntimeException) {
            // A sticky restart in the background may be refused (ForegroundServiceStartNotAllowedException on Android 12 and newer).
            // Do not crash: stop. The pending list stays, and opening the app and tapping Download continues from the partial file.
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ModelDownloader.addObserver(observer)
        ModelDownloader.resumePending(this)
        if (ModelDownloader.activeModels().isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId) }
        // Restarted without an intent after the process died: START_STICKY brings us back here to resume the pending list.
        return START_STICKY
    }

    /** Android 15 stops a dataSync service after its time budget. Keep the partial files; the next start resumes them. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        try {
            val title = ModelDownloader.activeModels().firstOrNull()?.name ?: getString(R.string.model_download_generic_title)
            ModelDownloader.pauseAll()
            ModelDownloadHost.pausedNotice(this, title)
        } finally {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        ModelDownloader.removeObserver(observer)
        super.onDestroy()
    }

}

/** The Cancel button of the download notification. Works with a live transfer and with one the system has paused. */
class ModelDownloadCancelReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) return
        val model = ModelDownloader.find(intent.getStringExtra(EXTRA_ARCHIVE)) ?: return
        ModelDownloader.cancel(model, context)
    }

    companion object {
        const val ACTION_CANCEL = "dev.sudharsana.babbleflow.CANCEL_MODEL_DOWNLOAD"
        const val EXTRA_ARCHIVE = "archive"
    }
}

/** Host for Android 14 and newer: a user initiated data transfer job, which the system keeps running with the screen off. */
// Only ever scheduled on Android 14 and newer (see ModelDownloadHost.ensureRunning), so the 34 only calls below are safe.
@android.annotation.SuppressLint("NewApi")
class ModelDownloadJobService : JobService() {
    private var params: JobParameters? = null
    private val observer = object : DownloadObserver {
        private var lastPercent = -1
        override fun onState(model: Model, state: DownloadState) {
            if (state is DownloadState.Done || state is DownloadState.Error) ModelDownloadHost.finished(this@ModelDownloadJobService, model, state)
            val pct = ((state as? DownloadState.Downloading)?.progress?.times(100))?.toInt() ?: -1
            if (state is DownloadState.Downloading && pct == lastPercent) return
            lastPercent = pct
            publish()
        }
        override fun onIdle() {
            if (ModelDownloader.activeModels().isNotEmpty()) return // a restart took over between the last exit and this call
            ModelDownloader.removeObserver(this)
            params?.let { jobFinished(it, false) }
            params = null
        }
    }

    private fun publish() {
        val p = params ?: return
        runCatching { setNotification(p, ModelDownloadHost.ONGOING_ID, ModelDownloadHost.ongoing(this), JobService.JOB_END_NOTIFICATION_POLICY_REMOVE) }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        this.params = params
        ModelDownloadHost.channel(this)
        setNotification(params, ModelDownloadHost.ONGOING_ID, ModelDownloadHost.ongoing(this), JobService.JOB_END_NOTIFICATION_POLICY_REMOVE)
        ModelDownloader.addObserver(observer)
        ModelDownloader.resumePending(this)
        if (ModelDownloader.activeModels().isEmpty()) {
            ModelDownloader.removeObserver(observer)
            this.params = null
            return false
        }
        return true
    }

    /** Network lost, time budget used or the system needs the resources: pause, keep partial files and ask to be rescheduled. */
    override fun onStopJob(params: JobParameters): Boolean {
        ModelDownloader.removeObserver(observer)
        val title = ModelDownloader.activeModels().firstOrNull()?.name
        ModelDownloader.pauseAll()
        // Android 14 and newer reaches the time limit here, not in onTimeout. A cancel by the app or the user says nothing.
        if (title != null && ModelDownloadHost.systemStopped(params.stopReason)) ModelDownloadHost.pausedNotice(this, title)
        this.params = null
        return true
    }
}
