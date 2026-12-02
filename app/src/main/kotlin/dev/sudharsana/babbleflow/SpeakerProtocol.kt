package dev.sudharsana.babbleflow

import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * What the app and its `:speaker` process say to each other over a [android.os.Messenger] (ADR-011 section 3, path B). The speaker pass runs in its own
 * process because the models are downloaded native code input: sherpa-onnx ends the whole process when a model is not what it expects, and that
 * must never take down the app or the keyboard. The audio goes over a pipe ([ParcelFileDescriptor]), so no plaintext copy of the meeting is ever
 * written to disk. Everything that crosses is checked on both sides, here.
 */
internal object SpeakerProtocol {
    // app to speaker process
    const val MSG_RUN = 1
    // speaker process to app
    const val MSG_STARTED = 10     // arg1 = the process id, so the app can end it
    const val MSG_PROGRESS = 11    // arg1 = 0 to 100
    // Every reply carries the run's token in its data ([replyData]), so a session acts only on answers to its own run.
    const val MSG_RESULT = 12
    const val MSG_FAILED = 13

    internal const val MODEL_DIR = "model_dir"
    internal const val TOTAL_MS = "total_ms"
    internal const val SPEAKERS = "speakers"
    const val PCM = "pcm"
    internal const val STARTS = "starts"
    internal const val ENDS = "ends"
    internal const val IDS = "ids"
    internal const val COUNT = "count"
    private const val MESSAGE = "message"
    internal const val TOKEN = "token"

    /** A meeting is at most 4 hours, with slack for the 8 hour store bound. */
    const val MAX_TOTAL_MS = MeetingValidator.MAX_MS
    /** A real meeting has a few thousand turns; this bounds the answer to well under the 1 MB a Binder transaction carries. */
    const val MAX_TURNS = 20_000
    const val MAX_MESSAGE = 200

    /** [token] names one run: the app makes it, the speaker process echoes it in every reply. Never 0 for a real run. */
    class Request(val modelDir: File, val totalMs: Long, val speakers: Int?, val token: Int = 0)
    class Answer(val turns: List<SpeakerTurn>, val speakers: Int)

    fun runBundle(request: Request, pcm: ParcelFileDescriptor): Bundle = Bundle().apply {
        putString(MODEL_DIR, request.modelDir.path); putLong(TOTAL_MS, request.totalMs); putInt(SPEAKERS, request.speakers ?: 0); putInt(TOKEN, request.token)
        putParcelable(PCM, pcm)
    }

    /** The data of a reply that carries no other content (started, progress): just the run's token. */
    fun replyData(token: Int): Bundle = Bundle().apply { putInt(TOKEN, token) }

    /** The run a reply belongs to, 0 when it names none. */
    fun tokenOf(data: Bundle?): Int = try { data?.getInt(TOKEN) ?: 0 } catch (_: Exception) { 0 }

    /**
     * The request as the speaker process reads it, or null when it is not acceptable: the model folder must be the speaker pack folder inside the app's
     * `models` folder (no other path is ever opened), complete, and the numbers in range.
     */
    fun readRun(data: Bundle, modelsRoot: File): Request? = try {
        val dir = File(data.getString(MODEL_DIR) ?: return null).canonicalFile
        val total = data.getLong(TOTAL_MS); val speakers = data.getInt(SPEAKERS)
        val ok = dir.parentFile?.canonicalFile == modelsRoot.canonicalFile && dir.name == SpeakerPack.ARCHIVE && SpeakerPack.complete(dir) &&
            total in 1_000..MAX_TOTAL_MS && speakers in 0..SpeakerSegments.MAX_SPEAKERS
        if (ok) Request(dir, total, speakers.takeIf { it > 0 }, data.getInt(TOKEN)) else null
    } catch (_: Exception) { null }

    fun resultBundle(turns: List<SpeakerTurn>, speakers: Int, token: Int = 0): Bundle {
        val kept = turns.take(MAX_TURNS)
        return Bundle().apply {
            putInt(TOKEN, token)
            putLongArray(STARTS, LongArray(kept.size) { kept[it].startMs }); putLongArray(ENDS, LongArray(kept.size) { kept[it].endMs })
            putIntArray(IDS, IntArray(kept.size) { kept[it].speaker.removePrefix("s").toIntOrNull() ?: 0 }); putInt(COUNT, speakers)
        }
    }

    /** The answer, or null when it is malformed: arrays of different sizes, too many turns, a time outside the meeting, a speaker outside 0..31. */
    fun readResult(data: Bundle, totalMs: Long): Answer? = try {
        val starts = data.getLongArray(STARTS); val ends = data.getLongArray(ENDS); val ids = data.getIntArray(IDS); val count = data.getInt(COUNT)
        if (starts == null || ends == null || ids == null || starts.size != ends.size || starts.size != ids.size || starts.size > MAX_TURNS ||
            count !in 0..SpeakerSegments.MAX_SPEAKERS) null
        else {
            val turns = ArrayList<SpeakerTurn>(starts.size); var bad = false
            for (i in starts.indices) {
                if (starts[i] < 0 || ends[i] <= starts[i] || ends[i] > totalMs || ids[i] !in 0 until SpeakerSegments.MAX_SPEAKERS) { bad = true; break }
                turns += SpeakerTurn("s${ids[i]}", starts[i], ends[i])
            }
            if (bad) null else Answer(turns, count)
        }
    } catch (_: Exception) { null }

    fun failedBundle(message: String, token: Int = 0): Bundle = Bundle().apply { putString(MESSAGE, message.take(MAX_MESSAGE)); putInt(TOKEN, token) }

}

/** Why a speaker pass did not give an answer, in words a screen can show as they are. */
internal enum class SpeakerFailure(val text: String) {
    MISSING_PACK("The speaker files are not on this phone. Download them in Models."),
    REFUSED("Could not start the speaker pass. Try again."),
    TIMEOUT("Finding the speakers took too long and was stopped. Try again, or use another speaker step."),
    CRASHED("The speaker pass stopped unexpectedly. Try again, or use another speaker step."),
    BAD_ANSWER("The speaker pass gave an answer that could not be used. Try again."),
    NO_AUDIO("There was no audio to find speakers in."),
    CANCELLED("The speaker pass was cancelled."),
    PROCESS_ERROR("The speaker pass could not finish. Try again, or use another speaker step.");
}
