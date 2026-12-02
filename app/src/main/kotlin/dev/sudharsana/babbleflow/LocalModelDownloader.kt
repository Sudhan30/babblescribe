package dev.sudharsana.babbleflow

import android.os.StatFs
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Downloads one pinned single file model (design onphone-polishing section 3) over the transfer engine in [ModelDownloader]: Range resume,
 * If-Range with a strong ETag, a partial file, the pinned size and SHA-256. On top of that it adds what these models need: files larger than
 * the 2 GiB speech cap, several hosts tried in order against one pin, a free space check before and during the write, a stall check, and a
 * marker file that says the file was verified.
 *
 * Layout under `filesDir/models/polish` (never cache): the bytes arrive in `<id>.<ext>.stage.part`, move to `<id>.<ext>.stage` when complete,
 * and only a file whose SHA-256 matched is renamed to `<id>.<ext>`, so the final path never holds unverified bytes. The marker `<id>.ok.json`
 * is written after that, and the file is never loaded before the marker exists and matches ([isReady]). One download per model runs at a time.
 * A [DownloadJob] cancels or pauses it; the caller picks the thread. No URL is persisted anywhere: the catalog holds them, and a partial file
 * remembers only the host and port it came from.
 */
internal class LocalModelDownloader internal constructor(
    private val root: File,
    private val http: OkHttpClient,
    private val freeBytes: (File) -> Long,
    private val sleep: (Long, DownloadJob) -> Unit,
    private val now: () -> Long,
    private val appVersion: String,
    private val checkEvery: Long = CHECK_EVERY,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val stallWindowMs: Long = STALL_WINDOW_MS,
    private val stallMinBytes: Long = STALL_MIN_BYTES,
    /** The runtime's compiled kernel cache (`cacheDir/litertlm`). It is cleared whenever the model file is verified anew or removed, so it never outlives the bytes it was made from. */
    private val engineCache: File? = null,
) {
    /** Production: the shared download client, which is the one documented exception to the On this phone only gate (see PhoneOnly). */
    constructor(filesDir: File, engineCache: File? = null) : this(filesDir, ModelDownloader.sharedHttpClient(), ::statFsFree, ::sleepChecked, System::currentTimeMillis, BuildConfig.VERSION_NAME, engineCache = engineCache)

    fun dir() = File(root, "models/polish")
    fun file(model: LocalPolishModel) = File(dir(), model.fileName)
    private fun stage(model: LocalPolishModel) = File(dir(), model.fileName + ".stage")
    private fun part(model: LocalPolishModel) = File(dir(), model.fileName + ".stage.part")
    private fun marker(model: LocalPolishModel) = File(dir(), "${model.id}.ok.json")

    /**
     * One holder of a model at a time across processes: the in process lock does nothing for the `:polish` process or a second app process, so
     * a lock file in the folder (a [FileLock], released by the system when the holder dies) goes with it. [wait] polls until [job] ends the wait.
     */
    private inner class Hold(private val reentrant: ReentrantLock, private val channel: FileChannel, private val fileLock: FileLock) : AutoCloseable {
        override fun close() { runCatching { fileLock.release() }; runCatching { channel.close() }; reentrant.unlock() }
    }
    private fun acquire(model: LocalPolishModel, job: DownloadJob?, wait: Boolean): Hold? {
        val reentrant = lockFor(model.id)
        while (!reentrant.tryLock(100, TimeUnit.MILLISECONDS)) { if (!wait) return null; job?.check() }
        var channel: FileChannel? = null
        try {
            dir().mkdirs()
            channel = FileChannel.open(File(dir(), ".${model.id}.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            while (true) {
                val fileLock = try { channel.tryLock() } catch (e: OverlappingFileLockException) { null } // held by another thread of this process
                if (fileLock != null) return Hold(reentrant, channel, fileLock)
                if (!wait) { channel.close(); reentrant.unlock(); return null }
                job?.check(); Thread.sleep(100)
            }
        } catch (e: Throwable) { runCatching { channel?.close() }; reentrant.unlock(); throw e }
    }

    /** Every file name this model may leave in the folder. */
    private fun names(model: LocalPolishModel) = listOf(
        model.fileName, model.fileName + ".stage", model.fileName + ".stage.part", model.fileName + ".stage.part.etag",
        model.fileName + ".stage.part.host", "${model.id}.ok.json", "${model.id}.ok.json.tmp", ".${model.id}.lock",
    )

    /**
     * The load time check, with no hashing: the file's size equals the pin, and the marker written after the last full hash still describes
     * this exact file: the same pin and size, the same modification time, and the app version that wrote it. Anything else is "not ready", and
     * [verifyForLoad] re hashes. A file replaced by hand with the same size and the same modification time passes: that needs the app's own
     * user id, which could also rewrite the marker, so this is a tripwire for damage and stale files, not a defence against that user.
     */
    fun isReady(model: LocalPolishModel): Boolean {
        val f = file(model)
        if (!f.isFile || f.length() != model.bytes) return false
        val m = marker(model)
        if (!m.isFile || m.length() > 4096) return false
        return runCatching {
            val json = JsonGuard.objectValue(m.readText())
            json.getString("sha256") == model.sha256 && json.getLong("bytes") == model.bytes &&
                json.getLong("mtime") == f.lastModified() && json.getString("appVersion") == appVersion
        }.getOrDefault(false)
    }

    /**
     * Makes the installed file loadable: when the marker is current this is free; when the size, modification time or app version changed,
     * the whole file is hashed again (15 to 30 seconds on a phone) and the marker rewritten. A mismatch deletes the file. False when there is
     * no file of the pinned size, the hash differs, or a download holds the model.
     */
    fun verifyForLoad(model: LocalPolishModel, job: DownloadJob = DownloadJob()): Boolean {
        if (isReady(model)) return true
        return check(model, job)
    }

    /** Bytes of the partial file a resume would continue from. */
    fun partialBytes(model: LocalPolishModel): Long = part(model).takeIf { it.isFile }?.length() ?: 0L

    /**
     * Downloads and verifies [model] on the calling thread (a worker). Returns [DownloadState.Done] or an [DownloadState.Error] whose kind says
     * what to do next. A cancel or a pause leaves the partial file for a resume and is reported as the matching error kind or [DownloadState.Paused].
     * A second call for the same model waits for the first and then finds it ready; a cancel ends the wait.
     */
    fun download(model: LocalPolishModel, job: DownloadJob = DownloadJob(), onState: (DownloadState) -> Unit = {}): DownloadState {
        val result = try {
            acquire(model, job, wait = true)!!.use { run(model, job, onState) }
        } catch (e: Throwable) { fail(e, job) }
        onState(result)
        return result
    }

    private fun fail(e: Throwable, job: DownloadJob): DownloadState = when {
        job.paused && !job.cancelled -> DownloadState.Paused
        else -> {
            val kind = ModelDownloader.classify(e, downloading = true, cancelled = job.cancelled)
            DownloadState.Error(when (kind) {
                DownloadFailure.CANCELLED -> "Download cancelled"
                DownloadFailure.STORAGE -> "Not enough free storage to download the polishing model."
                DownloadFailure.CHECKSUM -> "The downloaded model failed its integrity check and was deleted."
                DownloadFailure.NETWORK -> "Could not download the polishing model. Check your connection and try again."
                DownloadFailure.OTHER -> "Could not download the polishing model."
            }, kind)
        }
    }

    /** The host and port a partial file came from. It is never continued on another host: other hosts have other ETags and other bytes. */
    private fun hostKey(url: String) = url.toHttpUrl().let { "${it.host}:${it.port}" }
    private fun hostFile(model: LocalPolishModel) = File(dir(), model.fileName + ".stage.part.host")

    private fun dropPartial(model: LocalPolishModel) {
        part(model).delete(); File(dir(), model.fileName + ".stage.part.etag").delete(); hostFile(model).delete()
    }

    private class Stalled : IOException("The download stalled")

    private fun run(model: LocalPolishModel, job: DownloadJob, onState: (DownloadState) -> Unit): DownloadState {
        if (isReady(model)) return DownloadState.Done
        val dir = dir().apply { mkdirs() }
        val final = file(model); val stage = stage(model)
        // A full size file without a marker (the app died between the rename and the marker): it was verified before it got this name, but
        // the marker is the proof, so hash it again and mark it.
        if (final.isFile && final.length() == model.bytes) {
            if (hashAndMark(model, final, job)) return DownloadState.Done
        } else final.delete()
        marker(model).delete()
        // A complete staged file (the app died before the hash check): verify it, then promote it.
        if (stage.isFile) {
            if (stage.length() == model.bytes && verifyAndPromote(model, job)) return DownloadState.Done
            stage.delete()
        }
        if (freeBytes(dir) < (model.bytes - partialBytes(model)).coerceAtLeast(0) + LocalPolishGate.SPARE_STORAGE_BYTES) throw NotEnoughSpace("Not enough free storage")
        onState(DownloadState.Downloading(0f))
        var lastFailure: Throwable? = null
        for (url in model.urls) {
            val host = hostKey(url)
            if (part(model).isFile && runCatching { hostFile(model).readText() }.getOrNull() != host) dropPartial(model)
            hostFile(model).writeText(host)
            var attempt = 0
            while (true) {
                job.check()
                try {
                    var nextCheck = checkEvery
                    var windowStart = monotonicMs(); var windowBytes = partialBytes(model)
                    ModelDownloader.downloadFile(url, stage, job, { st ->
                        if (st is DownloadState.Downloading) {
                            onState(st)
                            val written = (st.progress * model.bytes).toLong()
                            // A full disk mid write is a storage failure, not a network failure: look every 64 MiB.
                            if (written >= nextCheck) {
                                nextCheck = written + checkEvery
                                if (freeBytes(dir) < LOW_WATER_BYTES) throw NotEnoughSpace("Not enough free storage")
                            }
                            // A host that trickles bytes keeps the connection alive for ever: too few bytes in a window fails over.
                            val t = monotonicMs()
                            // The count went down: a resume restarted from zero (the host sent the whole file), so a new window starts here.
                            if (written < windowBytes) { windowStart = t; windowBytes = written }
                            if (t - windowStart >= stallWindowMs) {
                                if (written - windowBytes < stallMinBytes) throw Stalled()
                                windowStart = t; windowBytes = written
                            }
                        }
                    }, model.bytes, maxBytes = model.bytes, http = http)
                    if (verifyAndPromote(model, job)) return DownloadState.Done
                    lastFailure = ChecksumMismatch("Hash mismatch")
                    dropPartial(model)
                    break // wrong bytes from this host: the file is gone, try the next host
                } catch (e: IOException) {
                    if (job.cancelled || job.paused || e is NotEnoughSpace || e is DownloadPaused || ModelDownloader.isOutOfSpace(e)) throw e
                    lastFailure = e
                    if (e is Stalled) break // too slow: the next host, not another try here
                    if (e is HttpFailure && !e.retryable) break // a missing or forbidden file: another host, not another try
                    if (++attempt >= NETWORK_ATTEMPTS) break
                    sleep(BACKOFF_MS * attempt, job) // a cut connection continues the partial file on the same host
                } catch (e: IllegalArgumentException) {
                    lastFailure = e // the host sent more than the pinned size
                    dropPartial(model)
                    break
                }
            }
        }
        // Every host failed. The partial file of the last host stays for a resume on that host; a hash failure already deleted its file.
        throw lastFailure as? IOException ?: IOException("All hosts failed", lastFailure)
    }

    /** Hashes the staged file; only a match is flushed, renamed to the final name and marked. A mismatch deletes the staged file. */
    private fun verifyAndPromote(model: LocalPolishModel, job: DownloadJob): Boolean {
        val stage = stage(model)
        try { ModelDownloader.verifySha256(stage, model.sha256, job::check) } catch (e: ChecksumMismatch) { return false }
        RandomAccessFile(stage, "rw").use { it.fd.sync() }
        if (!stage.renameTo(file(model))) throw IOException("Could not store the verified model")
        dropPartial(model) // the host note and ETag of a finished download have no use left
        writeMarker(model)
        return true
    }

    /** Hashes an already named file and marks it; a mismatch deletes it. */
    private fun hashAndMark(model: LocalPolishModel, f: File, job: DownloadJob): Boolean {
        try { ModelDownloader.verifySha256(f, model.sha256, job::check) } catch (e: ChecksumMismatch) { marker(model).delete(); return false }
        writeMarker(model)
        return true
    }

    /** A cache made from other bytes (a replaced file, or one that had to be hashed again) is not trusted: the runtime builds it anew. */
    private fun clearEngineCache() { engineCache?.let { runCatching { it.deleteRecursively() } } }

    private fun writeMarker(model: LocalPolishModel) {
        clearEngineCache()
        val tmp = File(dir(), "${model.id}.ok.json.tmp")
        tmp.writeText(JSONObject().put("sha256", model.sha256).put("bytes", model.bytes).put("mtime", file(model).lastModified()).put("verifiedAt", now()).put("appVersion", appVersion).toString())
        if (!tmp.renameTo(marker(model))) throw IOException("Could not store the verified marker")
    }

    /** "Check model": a full re hash against the pin. Deletes the file and the marker on a mismatch. False when busy downloading or not installed. */
    fun check(model: LocalPolishModel, job: DownloadJob = DownloadJob()): Boolean = checkResult(model, job) == CheckResult.OK

    /** [check] with the reason: BUSY (a download or another check holds the model; nothing was touched) is not a failed check. */
    fun checkResult(model: LocalPolishModel, job: DownloadJob = DownloadJob()): CheckResult {
        if (!dir().isDirectory) return CheckResult.NOT_INSTALLED // nothing installed: do not create the folder and a lock file just to look
        val hold = acquire(model, job, wait = false) ?: return CheckResult.BUSY
        hold.use {
            val f = file(model)
            if (!f.isFile || f.length() != model.bytes) { marker(model).delete(); return CheckResult.NOT_INSTALLED }
            return if (hashAndMark(model, f, job)) CheckResult.OK else CheckResult.FAILED
        }
    }

    /** "Remove model": the file, the marker and every partial file. False when something could not be deleted or a download is running. */
    fun remove(model: LocalPolishModel): Boolean = removeResult(model) == RemoveResult.REMOVED

    /** [remove] with the reason: BUSY (a download or a check holds the model) deleted nothing; INCOMPLETE means some file could not be deleted. */
    fun removeResult(model: LocalPolishModel): RemoveResult {
        if (!dir().isDirectory) return RemoveResult.REMOVED
        val hold = acquire(model, null, wait = false) ?: return RemoveResult.BUSY
        hold.use {
            clearEngineCache()
            val all = names(model).filter { it != ".${model.id}.lock" }.map { File(dir(), it) }.map { !it.exists() || it.delete() }.all { it }
            return if (all) RemoveResult.REMOVED else RemoveResult.INCOMPLETE
        }
    }

    /** Deletes every file in the folder that no model in [known] owns (a retired model id leaves 2 GiB or more behind). Run at startup. */
    fun deleteRetired(known: List<LocalPolishModel>): Int {
        if (!dir().isDirectory) return 0 // runs at every app start: it must leave a phone that never used polishing exactly as it was
        val keep = known.flatMap { names(it) }.toSet()
        // A download in any process is running: leave everything alone. The holds stay for the whole sweep.
        val holds = mutableListOf<Hold>()
        try {
            for (m in known) holds += acquire(m, null, wait = false) ?: return 0
            return dir().listFiles().orEmpty().filter { it.isFile && it.name !in keep }.count { it.delete() }
        } finally { holds.reversed().forEach { it.close() } }
    }

    companion object {
        internal const val CHECK_EVERY = 64L * 1024 * 1024
        /** What must stay free while writing; below it the write stops as a storage failure. */
        internal const val LOW_WATER_BYTES = 256L * 1024 * 1024
        internal const val NETWORK_ATTEMPTS = 3
        internal const val BACKOFF_MS = 10_000L
        /** Fewer than 64 KiB in a minute (about 1 KB per second) is a stalled host. */
        internal const val STALL_WINDOW_MS = 60_000L
        internal const val STALL_MIN_BYTES = 64L * 1024
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
        private fun lockFor(id: String) = locks.computeIfAbsent(id) { ReentrantLock() }
        private fun statFsFree(dir: File): Long {
            var d: File? = dir
            while (d != null && !d.exists()) d = d.parentFile
            return runCatching { StatFs((d ?: dir).path).availableBytes }.getOrElse { (d ?: dir).usableSpace }
        }
        private fun sleepChecked(ms: Long, job: DownloadJob) {
            var left = ms
            while (left > 0) { job.check(); val step = minOf(left, 100L); Thread.sleep(step); left -= step }
            job.check()
        }
    }
}

internal enum class CheckResult { OK, FAILED, NOT_INSTALLED, BUSY }
internal enum class RemoveResult { REMOVED, BUSY, INCOMPLETE }
