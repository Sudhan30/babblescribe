package dev.sudharsana.babbleflow

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.Locale
import java.util.UUID

/**
 * Why a share is refused before anything is read. Each has one fixed sentence and a short code (design share-audio-in, section 8). The code and the
 * sentence never carry a file name, a link or any text of the share.
 */
internal enum class ShareRefusal(val code: String, val message: Int) {
    /** Not a `content://` link, or nothing was shared. */
    NOT_CONTENT("SHARE_NOT_CONTENT", R.string.share_refused_link),
    /** The link points at BabbleScribe's own files: another app could otherwise make BabbleScribe read and transcribe its private files. */
    OWN_AUTHORITY("SHARE_OWN_AUTHORITY", R.string.share_refused_link),
    HISTORY_OFF("SHARE_HISTORY_OFF", R.string.share_refused_history),
    QUEUE_FULL("SHARE_QUEUE_FULL", R.string.share_refused_queue),
}

/**
 * The checks of the share entry that run before any byte or any detail of a file is read. The entry is reachable by every app on the phone, so each
 * input is treated as hostile: a wrong type in the extras, a link of another scheme, a link that names BabbleScribe's own provider.
 */
internal object ShareEntry {
    /** Most links read from one share. The queue takes [ShareJobs.MAX_OPEN]; the rest is only counted, so a hostile list cannot cost memory. */
    const val MAX_READ = 100

    sealed interface Checked {
        /** [accepted] are the links that fit the queue, in order; [notFitting] is how many more were shared than there was room for. */
        class Ok(val accepted: List<Uri>, val notFitting: Int) : Checked
        class Refused(val reason: ShareRefusal) : Checked
    }

    /**
     * The links of a share, or null when the extras are not what a share carries (wrong action, wrong types). Never throws: a malformed bundle is a refusal,
     * not a crash.
     */
    fun streams(intent: Intent): List<Uri>? = try {
        when (intent.action) {
            Intent.ACTION_SEND -> listOf(single(intent) ?: return null)
            Intent.ACTION_SEND_MULTIPLE -> {
                val raw = multiple(intent) ?: return null
                if (raw.any { it !is Uri }) return null
                raw.take(MAX_READ).map { it as Uri }
            }
            else -> null
        }
    } catch (e: Exception) { null }

    private fun single(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") (intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri)

    private fun multiple(intent: Intent): List<*>? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)

    /**
     * True when [uri] reaches a provider of this app. The authority is read three ways (with and without user info, lower cased) because
     * `content://0@authority/...` opens the same provider as `content://authority/...`.
     */
    fun isOwnProvider(uri: Uri, packageName: String): Boolean {
        val pkg = packageName.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val authority = uri.authority?.lowercase(Locale.ROOT).orEmpty()
        return host == pkg || host.startsWith("$pkg.") || authority.contains(pkg)
    }

    /**
     * The refusal order of the design: not content, own authority, history off, queue full. A share with one bad link is refused whole.
     * [callerCanRead] says whether the sending app itself may read a link (Android 15 and later tell us who sent the share): an app that names a
     * file it cannot read itself is trying to borrow this app's access. Where Android does not say, it answers true.
     */
    fun check(uris: List<Uri>?, packageName: String, historyOn: Boolean, openJobs: Int, callerCanRead: (Uri) -> Boolean = { true }): Checked {
        if (uris.isNullOrEmpty() || uris.any { it.scheme != ContentResolver.SCHEME_CONTENT }) return Checked.Refused(ShareRefusal.NOT_CONTENT)
        if (uris.any { !callerCanRead(it) }) return Checked.Refused(ShareRefusal.NOT_CONTENT)
        if (uris.any { isOwnProvider(it, packageName) }) return Checked.Refused(ShareRefusal.OWN_AUTHORITY)
        if (!historyOn) return Checked.Refused(ShareRefusal.HISTORY_OFF)
        val room = ShareJobs.MAX_OPEN - openJobs
        if (room <= 0) return Checked.Refused(ShareRefusal.QUEUE_FULL)
        val accepted = uris.take(room)
        return Checked.Ok(accepted, uris.size - accepted.size)
    }
}

/** What the sending app says about a file without the file being opened: its size, and its length when the app reports one. */
internal class ShareMeta(val sizeBytes: Long, val durationMs: Long?)

internal object ContentMeta {
    /**
     * Asks the provider for the size and the duration column. Nothing is opened and no byte of the file is read, so the privacy promise that shared
     * audio is read only after Start holds. A provider that does not answer gives -1 and null.
     */
    fun read(resolver: ContentResolver, uri: Uri, signal: android.os.CancellationSignal? = null): ShareMeta = ShareMeta(
        long(resolver, uri, OpenableColumns.SIZE, signal) ?: -1L,
        long(resolver, uri, DURATION, signal)?.takeIf { it > 0 },
    )

    private fun long(resolver: ContentResolver, uri: Uri, column: String, signal: android.os.CancellationSignal?): Long? = runCatching {
        resolver.query(uri, arrayOf(column), null, null, null, signal)?.use { cursor ->
            val index = cursor.getColumnIndex(column)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
        }
    }.getOrNull()

    /** `MediaStore.MediaColumns.DURATION`. */
    const val DURATION = "duration"
}

/** How copying one shared file ended. */
internal sealed interface IntakeResult {
    class Added(val id: String) : IntakeResult
    /** The same bytes were shared before and the note (or the job) still exists. [noteId] is null when there is none to open. */
    class Duplicate(val noteId: String?) : IntakeResult
    object TooLarge : IntakeResult
    object NoSpace : IntakeResult
    object Video : IntakeResult
    object QueueFull : IntakeResult
    object Failed : IntakeResult
}

/** The Diagnostics code of a refused file ([ShareTrouble.CODES]), or an empty string for one that was added. */
internal fun IntakeResult.troubleCode(): String = when (this) {
    is IntakeResult.Added -> ""
    is IntakeResult.Duplicate -> "SHARE_DUPLICATE"
    IntakeResult.TooLarge -> "SHARE_TOO_LARGE"
    IntakeResult.NoSpace -> "SHARE_NO_SPACE"
    IntakeResult.Video -> "DECODE_HAS_VIDEO"
    IntakeResult.QueueFull -> "SHARE_QUEUE_FULL"
    IntakeResult.Failed -> "DECODE_FAILED"
}

/**
 * Stage one shared file (design share-audio-in, section 3): copy its bytes, encrypted, into import staging while the read permission is valid, check for
 * a repeat by the keyed hash, and add the job. Nothing here reads a name, and a failure at any step leaves no staged file behind.
 */
internal class ShareIntake(
    private val staging: ImportStaging,
    private val jobs: ShareJobs,
    private val duplicates: ImportDuplicates,
    private val open: (Uri) -> InputStream?,
    private val typeOf: (Uri) -> String?,
    private val noteExists: suspend (String) -> Boolean,
    private val epoch: () -> Long,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** [declaredBytes] is the size the sender reported, or -1. Runs on the IO dispatcher: every call into the sending app's provider can block, so none may run on the main thread. */
    suspend fun stage(uri: Uri, declaredBytes: Long, destination: ShareDestination, language: String): IntakeResult = withContext(Dispatchers.IO) { coroutineScope {
        // A type that says video is refused before a byte is read; a file whose type lies is caught by the decoder.
        if (runCatching { typeOf(uri) }.getOrNull()?.startsWith("video/", ignoreCase = true) == true) return@coroutineScope IntakeResult.Video
        if (jobs.openCount() >= ShareJobs.MAX_OPEN) return@coroutineScope IntakeResult.QueueFull
        val id = newId()
        ShareStaging.begin(id)
        try {
            val input = try { open(uri) } catch (e: Exception) { null } ?: return@coroutineScope IntakeResult.Failed
            // Cancelling this call closes the stream, so a provider that never answers cannot hold the copy open after the screen is gone.
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { runCatching { input.close() } } }
            val staged = try {
                staging.write(id, input, declaredBytes)
            } catch (e: Exception) {
                runCatching { staging.delete(id) }
                return@coroutineScope IntakeResult.Failed
            } finally { watcher.cancel() }
            when (staged) {
                StageResult.TooLarge -> return@coroutineScope IntakeResult.TooLarge
                StageResult.NoSpace -> return@coroutineScope IntakeResult.NoSpace
                is StageResult.Staged -> Unit
            }
            val earlier = duplicates.find(staged.hash)?.takeIf { it.isNotBlank() }
            val noteThere = earlier != null && noteExists(earlier)
            if (earlier != null && (noteThere || jobs.get(earlier)?.state?.finished == false)) {
                // A repeat of a note that is still there, or of a job still running: nothing starts. A note that was deleted, or a job that failed with no note, can be shared again.
                runCatching { staging.delete(id) }
                return@coroutineScope IntakeResult.Duplicate(earlier.takeIf { noteThere })
            }
            if (!jobs.add(ShareJob(id, destination, language, now(), historyEpoch = epoch()))) {
                runCatching { staging.delete(id) }
                return@coroutineScope IntakeResult.QueueFull
            }
            runCatching { duplicates.add(staged.hash, id) }
            IntakeResult.Added(id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The screen went away part way: a staged file with no job is never left behind.
            if (jobs.get(id) == null) runCatching { staging.delete(id) }
            throw e
        } catch (e: Exception) {
            // Anything else after the copy (the note check, the epoch, the job list on a full disk): no job means no staged file, and one failed file, not a crash.
            if (jobs.get(id) == null) runCatching { staging.delete(id) }
            IntakeResult.Failed
        } finally { ShareStaging.end(id) }
    } }
}

/**
 * Staged files in flight, and the sweep of files no job refers to. A copy that was cut short (the app was killed part way, the screen closed) leaves
 * a staged file with no job; the sweep, run at each app start in the main process, deletes every staged file that no job still open refers to. A file
 * being copied right now is in flight and is left alone, so the sweep never deletes a share's bytes before its job exists.
 */
internal object ShareStaging {
    private val lock = Any()
    private val inFlight = HashSet<String>()

    fun begin(id: String) { synchronized(lock) { inFlight += id } }
    fun end(id: String) { synchronized(lock) { inFlight -= id } }

    /** Deletes the staged files (and half written ones) of no open job. Returns how many were deleted. */
    fun sweep(staging: ImportStaging, jobs: ShareJobs): Int {
        var deleted = 0
        for (id in staging.stagedIds()) {
            synchronized(lock) {
                // Checked together under the lock: [begin] and [end] take it too, and a job is added before its copy leaves flight.
                if (id in inFlight) return@synchronized
                if (jobs.get(id)?.state?.finished == false) return@synchronized
                runCatching { staging.delete(id) }
                deleted++
            }
        }
        return deleted
    }
}
