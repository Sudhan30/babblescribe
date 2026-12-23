package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/** The cache folder for shared recap pictures; `res/xml/file_paths.xml` names it too. */
internal const val RECAP_PICTURE_DIR = "recap-pictures"

/** A shared picture stays readable this long, so the app it was shared to can still open it when the person shares another. */
internal const val RECAP_PICTURE_KEEP_MS = 10 * 60_000L

/** Held by every write and by [clearRecapPictures], so a picture is never left behind by a write that runs while the notes are deleted. */
private val recapFiles = Any()

/** Changes when history is cleared, so a picture drawn from notes that are gone is not written afterwards. */
internal fun recapEpoch(c: Context): Long = c.appPrefs().getLong("history_epoch", 0)

/**
 * Writes [picture] under a new random name, so the read permission an earlier share gave never opens a later picture, and removes pictures
 * older than [RECAP_PICTURE_KEEP_MS]. Null, with nothing written, when history was cleared after [epoch].
 */
internal fun writeRecapPicture(c: Context, picture: Bitmap, epoch: Long = recapEpoch(c), now: Long = System.currentTimeMillis()): File? =
    synchronized(recapFiles) {
        val folder = File(c.cacheDir, RECAP_PICTURE_DIR).apply { mkdirs() }
        folder.listFiles().orEmpty().filter { now - it.lastModified() > RECAP_PICTURE_KEEP_MS }.forEach { it.delete() }
        if (recapEpoch(c) != epoch) return null
        File(folder, "BabbleScribe-recap-${UUID.randomUUID()}.png").also { file ->
            file.outputStream().use { if (!picture.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("picture not written") }
        }
    }

/** Removes every recap picture. Runs off the main thread. */
internal fun clearRecapPictures(c: Context) = synchronized(recapFiles) {
    File(c.cacheDir, RECAP_PICTURE_DIR).listFiles().orEmpty().forEach { it.delete() }
}

internal fun recapPictureUri(c: Context, file: File): Uri = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", file)

/** Sends one picture, with permission to read that one file. The clip data is what lets the share sheet pass the permission on and draw a preview. */
internal fun recapShareIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
    type = "image/png"
    putExtra(Intent.EXTRA_STREAM, uri)
    clipData = ClipData.newRawUri(null, uri)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}

/** Writes [picture] and opens the system share sheet on it. False when either step failed, so the page can say so. */
internal suspend fun shareRecapPicture(c: Context, picture: Bitmap, chooserTitle: String, epoch: Long = recapEpoch(c)): Boolean = try {
    val file = withContext(Dispatchers.IO) { writeRecapPicture(c, picture, epoch) }
    if (file != null) c.startActivity(Intent.createChooser(recapShareIntent(recapPictureUri(c, file)), chooserTitle))
    file != null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
