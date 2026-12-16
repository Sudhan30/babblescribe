package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.os.Build
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The downloads of the on phone polishing models (design onphone-polishing section 3). One download runs at a time, on a thread the process owns; a
 * second tap on the same model joins the running one, and a tap on the other model queues behind it. The transfer itself is [LocalModelDownloader]:
 * pinned size and SHA-256, resume, a free space check. The process is kept alive by a host that serves the whole queue: on Android 14 and newer a
 * user initiated data transfer job ([LocalPolishDownloadJobService], as for speech), on older versions a foreground service of type dataSync
 * ([LocalPolishDownloadService]). Progress is a [StateFlow] the Polishing flow screen shows; nothing about a download is stored except the partial
 * file, so a download the system stopped continues from it when the user taps Download again. No URL or text appears in a notification or in this state.
 */
internal object LocalPolishDownloads {
    private val jobs = ConcurrentHashMap<String, DownloadJob>()
    private val flow = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = flow.asStateFlow()

    private val queueLock = Any()
    private val queue = java.util.ArrayDeque<LocalPolishModel>()
    private var draining = false
    /** The model the host is downloading right now, for the notification. */
    @Volatile var current: LocalPolishModel? = null; private set

    /** What the notification and the screen read: the state of the download of [id], or null when none ran in this process. */
    fun state(id: String): DownloadState? = flow.value[id]
    fun isBusy(id: String) = jobs.containsKey(id) || isQueued(id)
    fun busyIds(): List<String> = (jobs.keys.toList() + queued().map { it.id }).distinct()
    fun isQueued(id: String) = synchronized(queueLock) { queue.any { it.id == id } }
    fun queued(): List<LocalPolishModel> = synchronized(queueLock) { queue.toList() }
    fun hasQueued() = synchronized(queueLock) { queue.isNotEmpty() }
    fun isDraining() = synchronized(queueLock) { draining }

    /**
     * Queues [model] and makes sure a host is running. A model that is already running or waiting is joined: true, nothing doubled. False when the
     * host cannot be started (the model leaves the queue and the screen offers Download again).
     */
    fun start(context: Context, model: LocalPolishModel): Boolean {
        val app = context.applicationContext
        val added = synchronized(queueLock) {
            if (jobs.containsKey(model.id) || queue.any { it.id == model.id }) false else { queue.addLast(model); true }
        }
        if (added) flow.update { it + (model.id to DownloadState.Downloading(0f)) }
        return runCatching { ensureHost(app); true }.getOrElse {
            if (added) { synchronized(queueLock) { queue.removeAll { q -> q.id == model.id } }; flow.update { m -> m - model.id } }
            false
        }
    }

    internal fun hostPathFor(sdk: Int) = ModelDownloadHost.pathFor(sdk)

    /** Android 14 and newer: a user initiated job (kept when one is already waiting or running, it serves the queue). Older: a foreground service. */
    private fun ensureHost(app: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) scheduleJob(app)
        else ContextCompat.startForegroundService(app, Intent(app, LocalPolishDownloadService::class.java))
    }

    @android.annotation.SuppressLint("NewApi")
    private fun scheduleJob(app: Context) {
        val scheduler = ModelDownloadHost.namespaced(app)
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val bytes = queued().sumOf { it.bytes }.coerceAtLeast(1L)
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, LocalPolishDownloadJobService::class.java))
            .setUserInitiated(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setEstimatedNetworkBytes(bytes, 0L).build()
        check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) { "Job was not scheduled" }
    }

    /** Ends the download of [id]: a running one is stopped, a waiting one leaves the queue. The partial file stays for a later resume. */
    fun cancel(id: String, context: Context? = null) {
        jobs[id]?.let { it.cancelled = true; it.call?.cancel(); return }
        val removed = synchronized(queueLock) { queue.removeAll { it.id == id } }
        if (removed) flow.update { it + (id to DownloadState.Error(DownloadMessages.CANCELLED, DownloadFailure.CANCELLED)) }
        // Nothing is left to download: the scheduled job would only start, post a "starting" notice and end. A job already draining is left alone.
        if (removed && context != null && jobs.isEmpty() && !hasQueued() && !isDraining()) cancelScheduledJob(context.applicationContext)
    }

    @android.annotation.SuppressLint("NewApi")
    private fun cancelScheduledJob(app: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching { ModelDownloadHost.namespaced(app).cancel(JOB_ID) }
    }

    /** The host lost its time or its network (the system stopped it): the running download stops with its partial file kept. The queue stays for a rescheduled job. */
    internal fun pauseAll() { jobs.values.forEach { it.paused = true; it.call?.cancel() } }

    /** The host cannot continue and will not be rescheduled: waiting models leave the queue and show Download again. */
    internal fun abandonQueued() {
        val gone = synchronized(queueLock) { queue.toList().also { queue.clear() } }
        flow.update { m -> m + gone.associate { it.id to DownloadState.Error(DownloadMessages.CANCELLED, DownloadFailure.CANCELLED) } }
    }

    /** Claims the right to drain the queue. False when a host thread already does: the caller only keeps its foreground status. */
    internal fun beginDrain(): Boolean = synchronized(queueLock) { if (draining) false else { draining = true; true } }

    private fun next(): LocalPolishModel? = synchronized(queueLock) { queue.pollFirst().also { if (it == null) { draining = false; current = null } else current = it } }

    /**
     * Downloads every queued model, one after the other, on the calling thread, until the queue is empty (or [pauseAll]). [onState] sees each state of
     * the current model. A model the pause interrupted goes back to the front of the queue, so a rescheduled job continues with it.
     */
    internal fun drain(context: Context, downloader: LocalModelDownloader = LocalModelDownloader(context.filesDir, File(context.cacheDir, "litertlm")), onState: (LocalPolishModel, DownloadState) -> Unit = { _, _ -> }) {
        try {
            while (true) {
                val model = next() ?: return
                val result = run(context, model, downloader) { onState(model, it) }
                if (result is DownloadState.Paused) {
                    synchronized(queueLock) { queue.addFirst(model); draining = false; current = null }
                    return
                }
                onState(model, result)
            }
        } catch (t: Throwable) {
            synchronized(queueLock) { draining = false; current = null }
            throw t
        }
    }

    /** Runs the download of [model] on the calling thread and publishes its states. A test passes its own [downloader]. */
    internal fun run(context: Context, model: LocalPolishModel, downloader: LocalModelDownloader = LocalModelDownloader(context.filesDir, File(context.cacheDir, "litertlm")), onState: (DownloadState) -> Unit = {}): DownloadState {
        val job = DownloadJob()
        if (jobs.putIfAbsent(model.id, job) != null) return DownloadState.Error(DownloadMessages.ALREADY_RUNNING, DownloadFailure.OTHER)
        try {
            val result = downloader.download(model, job) { st -> flow.update { it + (model.id to st) }; onState(st) }
            // A pause is shown as a pause (not as 0%): the model is back at the front of the queue and continues when the system reschedules the job.
            flow.update { it + (model.id to result) }
            return result
        } finally { jobs.remove(model.id) }
    }

    internal fun forget(id: String) { flow.update { it - id } }
    /** Sets the state of [id] as the downloader would (the screen reads only this flow, so a test can drive every state of it). */
    internal fun publish(id: String, state: DownloadState) { flow.update { it + (id to state) } }
    /** Test only: an empty queue and no host. */
    internal fun resetForTest() { synchronized(queueLock) { queue.clear(); draining = false; current = null }; jobs.clear(); flow.value = emptyMap() }

    const val JOB_ID = 7411
    const val EXTRA_ID = "model"
    const val ACTION_CANCEL = "dev.sudharsana.babbleflow.CANCEL_POLISH_MODEL_DOWNLOAD"
}

/** The notifications of the polishing model download: one ongoing notice for the host (the model now downloading, how many wait) and one result notice per model. */
internal object LocalPolishNotices {
    const val ONGOING_ID = 7410
    private fun resultId(model: LocalPolishModel) = 7500 + (model.id.hashCode() and 0x3f)

    private fun cancelIntent(c: Context, model: LocalPolishModel) = PendingIntent.getBroadcast(c, model.id.hashCode(),
        Intent(c, LocalPolishDownloadCancelReceiver::class.java).setAction(LocalPolishDownloads.ACTION_CANCEL).putExtra(LocalPolishDownloads.EXTRA_ID, model.id),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun ongoing(c: Context): Notification {
        val model = LocalPolishDownloads.current ?: LocalPolishDownloads.queued().firstOrNull()
        val b = NotificationCompat.Builder(c, ModelDownloadHost.CHANNEL).setSmallIcon(R.drawable.ic_mic).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS).setContentIntent(ModelDownloadHost.openApp(c))
        if (model == null) return b.setContentTitle(c.getString(R.string.phone_this_phone)).setContentText(c.getString(R.string.phone_model_notice_starting)).setProgress(0, 0, true).build()
        b.setContentTitle(model.displayName).addAction(0, c.getString(R.string.phone_model_cancel), cancelIntent(c, model))
        val state = LocalPolishDownloads.state(model.id)
        val waiting = LocalPolishDownloads.queued().count { it.id != model.id }
        val pct = ((state as? DownloadState.Downloading)?.progress?.times(100))?.toInt()
        val more = if (waiting > 0) " · " + c.getString(R.string.phone_model_more_waiting, waiting) else ""
        return when {
            pct == null || (pct == 0 && state !is DownloadState.Downloading) -> b.setContentText(c.getString(R.string.phone_model_notice_starting) + more).setProgress(0, 0, true)
            pct >= 100 -> b.setContentText(c.getString(R.string.phone_model_checking) + more).setProgress(0, 0, true)
            else -> b.setContentText(c.getString(R.string.phone_model_downloading, pct) + more).setProgress(100, pct, false)
        }.build()
    }

    /** The result of one model: its own notice, so a model that finishes first is not hidden by the one still running. */
    fun finished(c: Context, model: LocalPolishModel, state: DownloadState) {
        val text = when {
            state is DownloadState.Done -> c.getString(R.string.phone_model_ready)
            state is DownloadState.Error && state.kind == DownloadFailure.CANCELLED -> return
            state is DownloadState.Error && state.kind == DownloadFailure.STORAGE -> c.getString(R.string.phone_model_notice_storage)
            state is DownloadState.Error && state.kind == DownloadFailure.CHECKSUM -> c.getString(R.string.phone_model_notice_checksum)
            state is DownloadState.Error -> c.getString(R.string.phone_model_notice_stopped)
            else -> return
        }
        val n = NotificationCompat.Builder(c, ModelDownloadHost.CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentTitle(model.displayName).setContentText(text)
            .setContentIntent(ModelDownloadHost.openApp(c)).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true).build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(resultId(model), n) }
    }

    const val PAUSED_ID = 7700

    /** Said when Android's time limit paused the polishing model download. Progress is kept; the Models screen continues it. */
    fun paused(c: Context, title: String) {
        runCatching {
            ModelDownloadHost.channel(c)
            val n = NotificationCompat.Builder(c, ModelDownloadHost.CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentTitle(title)
                .setContentText(c.getString(R.string.model_download_paused_text)).setContentIntent(ModelDownloadHost.openApp(c))
                .setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true).build()
            c.getSystemService(NotificationManager::class.java).notify(PAUSED_ID, n)
        }
    }
}

/** Keeps the polishing model downloads alive with the screen off on Android 13 and older. Started only by [LocalPolishDownloads.start], from a tap. */
class LocalPolishDownloadService : Service() {
    private val lock = Any()
    @Volatile private var timedOut = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) {
            ModelDownloadHost.channel(this)
            try {
                startForeground(LocalPolishNotices.ONGOING_ID, LocalPolishNotices.ongoing(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } catch (e: RuntimeException) {
                // Not allowed to start now (a background start): nothing is running. The partial files stay.
                LocalPolishDownloads.abandonQueued(); stopSelf(startId); return START_NOT_STICKY
            }
            // A second tap, or the other model, only joins the queue the running thread serves; the foreground status stays.
            if (!LocalPolishDownloads.beginDrain()) return START_NOT_STICKY
        }
        Thread({
            var last = -1
            try {
                LocalPolishDownloads.drain(applicationContext, onState = { model, st ->
                    val pct = ((st as? DownloadState.Downloading)?.progress?.times(100))?.toInt() ?: -1
                    if (st is DownloadState.Done || st is DownloadState.Error) LocalPolishNotices.finished(this, model, st)
                    if (pct != last || pct == -1) { last = pct; runCatching { getSystemService(NotificationManager::class.java).notify(LocalPolishNotices.ONGOING_ID, LocalPolishNotices.ongoing(this)) } }
                })
            } finally {
                synchronized(lock) { if (!LocalPolishDownloads.isDraining()) { if (timedOut) LocalPolishDownloads.abandonQueued(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
            }
        }, "polish-model-download").start()
        // Not sticky: a download the system killed continues only when the user taps Download again (the partial file is resumed).
        return START_NOT_STICKY
    }

    /** Android 15 stops a dataSync service after its time budget: keep the partial files, and the waiting models show Download again. */
    override fun onTimeout(startId: Int, fgsType: Int) { timedOut = true
        try {
            val title = LocalPolishDownloads.current?.displayName ?: getString(R.string.phone_this_phone)
            LocalPolishDownloads.pauseAll(); LocalPolishNotices.paused(this, title)
            LocalPolishDownloads.abandonQueued()
        } finally { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }
}

/** Android 14 and newer: the polishing model downloads as a user initiated data transfer job, which the system keeps running with the screen off. */
// Only ever scheduled on Android 14 and newer (see LocalPolishDownloads.start), so the 34 only calls below are safe.
@android.annotation.SuppressLint("NewApi")
class LocalPolishDownloadJobService : JobService() {
    @Volatile private var params: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        this.params = params
        ModelDownloadHost.channel(this)
        runCatching { setNotification(params, LocalPolishNotices.ONGOING_ID, LocalPolishNotices.ongoing(this), JOB_END_NOTIFICATION_POLICY_REMOVE) }
        if (!LocalPolishDownloads.beginDrain()) { this.params = null; return false } // another run of the job already serves the queue
        Thread({
            var last = -1
            try {
                LocalPolishDownloads.drain(applicationContext, onState = { model, st ->
                    val pct = ((st as? DownloadState.Downloading)?.progress?.times(100))?.toInt() ?: -1
                    if (st is DownloadState.Done || st is DownloadState.Error) LocalPolishNotices.finished(this, model, st)
                    if (pct != last || pct == -1) { last = pct; publish() }
                })
            } finally {
                // A tap that came while the job was finishing finds the job still pending and queues only: ask for one more run.
                val again = LocalPolishDownloads.hasQueued() && LocalPolishDownloads.isDraining().not() && this.params != null
                params?.let { runCatching { jobFinished(it, again) } }
                this.params = null
            }
        }, "polish-model-download").start()
        return true
    }

    private fun publish() {
        val p = params ?: return
        runCatching { setNotification(p, LocalPolishNotices.ONGOING_ID, LocalPolishNotices.ongoing(this), JOB_END_NOTIFICATION_POLICY_REMOVE) }
    }

    /** Network lost, time budget used or the system needs the resources: pause, keep the partial files and the queue, and ask to be rescheduled. */
    override fun onStopJob(params: JobParameters): Boolean {
        val title = (LocalPolishDownloads.current ?: LocalPolishDownloads.queued().firstOrNull())?.displayName
        LocalPolishDownloads.pauseAll()
        // Android 14 and newer reaches the time limit here, not in onTimeout. A cancel by the app or the user says nothing.
        // Pausing is not an Error state, so the drain posts no "stopped" notice of its own: this is the only one.
        if (title != null && ModelDownloadHost.systemStopped(params.stopReason)) LocalPolishNotices.paused(this, title)
        this.params = null
        return true
    }
}

/** The Cancel button of the notification. A broadcast, so cancelling never starts or restarts the host. */
class LocalPolishDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LocalPolishDownloads.ACTION_CANCEL) return
        LocalPolishModels.find(intent.getStringExtra(LocalPolishDownloads.EXTRA_ID))?.let { LocalPolishDownloads.cancel(it.id, context) }
    }
}
