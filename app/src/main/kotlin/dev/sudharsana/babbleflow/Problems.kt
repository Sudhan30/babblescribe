package dev.sudharsana.babbleflow

import android.os.StatFs
import java.io.File

/** The on-phone model is not chosen, was deleted, or its files are incomplete. Still an [IllegalStateException] so older catch sites keep working. */
class ModelUnavailable(message: String) : IllegalStateException(message)

/** Not enough free storage to start or finish a saved recording. */
class LowStorage(message: String) : IllegalStateException(message)

/**
 * Plain words for the problems a user can fix: what happened, then what to do. Pure strings and small checks, so each message
 * has one home and one test. Nothing here names an address, a host or a key.
 */
object Problems {
    /** Below this much free space a saved recording is not started, and one in progress stops and keeps what it has. */
    const val MIN_FREE_BYTES = 256L * 1024 * 1024

    const val MODEL_MISSING = "Speech model missing or deleted. Download it in Models, or pick another connection."
    const val MODEL_NOT_CHOSEN = "No speech model chosen. Download one in Models, or pick another connection."
    const val LOW_STORAGE_START = "Not enough storage to record. Free up space and try again. Nothing was deleted."
    const val LOW_STORAGE_DURING = "Storage ran out. Your audio so far is kept. Free up space, then open Notes."
    const val LOW_STORAGE_EMPTY = "Storage ran out before anything was captured. Free up space and try again."
    const val LOW_STORAGE_DURING_PRIVATE = "Storage ran out. This private take is not kept. Free up space and record again."
    const val LOW_STORAGE_SAVE = "Storage ran out while saving. Saved parts are in Notes. Free up space first."
    const val LOW_STORAGE_SAVE_PRIVATE = "Storage ran out while saving. This private take is not kept. Free up space."
    private val LOW_STORAGE_MESSAGES = setOf(LOW_STORAGE_START, LOW_STORAGE_DURING, LOW_STORAGE_EMPTY, LOW_STORAGE_DURING_PRIVATE, LOW_STORAGE_SAVE, LOW_STORAGE_SAVE_PRIVATE)

    /** A take, a meeting or a shared file that stopped because the server it was using was forgotten. */
    const val SERVER_FORGOTTEN = "Stopped because you forgot your server. The audio is still on this phone."

    /** What running out of space mid take says. Only a saved take with audio in it is "kept"; a private take never is. */
    fun lowStorageDuring(frames: Long, saved: Boolean) = when {
        frames <= 0L -> LOW_STORAGE_EMPTY
        !saved -> LOW_STORAGE_DURING_PRIVATE
        else -> LOW_STORAGE_DURING
    }

    fun lowStorageSave(saved: Boolean) = if (saved) LOW_STORAGE_SAVE else LOW_STORAGE_SAVE_PRIVATE

    /** A private take's throwaway cache folder goes with a failed take, so nothing of it outlives the failure. Never touches a saved library. */
    internal fun discardPrivateCache(root: File, saved: Boolean) {
        if (!saved && root.name.startsWith("private-voice-")) runCatching { root.deleteRecursively() }
    }

    fun hasRoom(freeBytes: Long) = freeBytes >= MIN_FREE_BYTES

    /** Free bytes for the volume holding [dir], read from the nearest folder that exists (a new library folder is created later). */
    fun freeBytes(dir: File): Long {
        var at: File? = dir
        while (at != null && !at.exists()) at = at.parentFile
        val existing = at ?: return Long.MAX_VALUE
        return runCatching { StatFs(existing.path).availableBytes }.getOrElse { existing.usableSpace }
    }

    fun isOutOfSpace(e: Throwable): Boolean = ModelDownloader.isOutOfSpace(e)

    /** The capture thread reports through plain strings; this tells a low storage report from other microphone trouble. */
    fun isLowStorageMessage(message: String) = message in LOW_STORAGE_MESSAGES

    /**
     * What a failed speech call says in the Recorder, on the keyboard and in the floating mic pill (which shows the first 90
     * characters). Every kind has fixed text. The provider's own note is never shown: it can carry an address or a body.
     * [vetted] is a sentence the app itself wrote ([UserFacing]); only that may stand in for the generic text.
     */
    fun speech(kind: FailureKind?, vetted: String? = null): String = when (kind) {
        FailureKind.OFFLINE -> "Could not reach the speech service. Check your connection, then tap Retry."
        FailureKind.KEY_REJECTED -> "Your key or token was not accepted. Update it in Connections."
        FailureKind.QUOTA_EXHAUSTED -> "Your speech allowance is used up. Add credit or switch connection."
        FailureKind.RATE_LIMITED -> "The speech service is busy. Wait a moment, then tap Retry."
        FailureKind.TOO_LONG -> "This recording is too long for the chosen service. Pick another connection."
        FailureKind.BAD_REQUEST -> "Speech settings need attention. Check the connection, model and language."
        FailureKind.SERVER_ERROR -> "The speech service had a problem. Wait a moment, then tap Retry."
        FailureKind.DEADLINE_OR_BAD_RESPONSE -> "The speech service timed out or sent an unreadable answer. Tap Retry."
        FailureKind.EMPTY -> "No speech was recognized. Try again closer to the mic."
        FailureKind.CANCELLED -> "The request was cancelled. Tap Retry to send it again."
        FailureKind.REJECTED -> "The result was rejected as unsafe to use. Try again."
        FailureKind.NO_LANGUAGE_MODEL -> "No speech model for this language is downloaded."
        null -> vetted?.takeIf { it.isNotBlank() } ?: "Transcription failed. Retry or record again."
    }
}

/** An error whose message the app wrote for the user, so it is safe to show as is. */
open class UserFacing(message: String) : IllegalStateException(message)
