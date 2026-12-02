package dev.sudharsana.babbleflow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.io.RandomAccessFile

/**
 * Debug only: runs the real speaker pass (the `:speaker` process, the downloaded pack) over a fixture WAV and reports the turns and the time, for
 * device check DM7 and for the phone lab. Fixture audio only: it reads `files/bench/<name>.wav` (16 kHz, 16 bit, mono) and nothing else.
 *
 *     adb shell am broadcast -n <package>/dev.sudharsana.babbleflow.SpeakerBenchmarkReceiver --es wav two-speaker --ei speakers 2
 *
 * The answer goes to logcat (tag `SpeakerBench`) and to `files/bench/<name>.result.txt`. The receiver only queues a WorkManager job and returns, so a
 * long fixture is not held inside a broadcast (which Android ends after about a minute); a job may run for about 10 minutes, which is far more than
 * the fixtures need. The manifest entry exists only in the debug source set, is guarded by the DUMP permission (the adb shell holds it, ordinary apps
 * cannot get it), and the receiver also checks [ApplicationInfo.FLAG_DEBUGGABLE].
 */
class SpeakerBenchmarkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val name = intent.getStringExtra("wav")?.takeIf { Regex("[A-Za-z0-9_-]{1,40}").matches(it) } ?: run { Log.i("SpeakerBench", "refused: wav must be a plain name"); return }
        val speakers = intent.getIntExtra("speakers", 0).takeIf { it in 1..SpeakerSegments.MAX_SPEAKERS } ?: 0
        val work = OneTimeWorkRequestBuilder<SpeakerBenchmarkWorker>().setInputData(Data.Builder().putString("wav", name).putInt("speakers", speakers).build()).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork("speaker-bench-$name", ExistingWorkPolicy.REPLACE, work)
    }
}

/** Runs one benchmark. Debug only, like [SpeakerBenchmarkReceiver], which queues it. */
class SpeakerBenchmarkWorker(private val app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    override suspend fun doWork(): Result {
        val name = inputData.getString("wav")?.takeIf { Regex("[A-Za-z0-9_-]{1,40}").matches(it) } ?: return Result.failure()
        val speakers = inputData.getInt("speakers", 0).takeIf { it in 1..SpeakerSegments.MAX_SPEAKERS }
        val report = try { run(app, name, speakers) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { "FAILED ${e.javaClass.simpleName}" }
        log(report)
        runCatching { File(File(app.filesDir, "bench"), "$name.result.txt").writeText(report + "\n") }
        return Result.success()
    }

    private suspend fun run(app: Context, name: String, speakers: Int?): String {
        if (!SpeakerPack.isInstalled(app)) return "FAILED the speaker pack is not installed"
        val wav = File(File(app.filesDir, "bench"), "$name.wav")
        val (offset, length) = dataChunk(wav) ?: return "FAILED not a 16 bit PCM WAV"
        val totalMs = length / SpeakerRun.BYTES_PER_MS
        val audio = MeetingAudio(totalMs) { out ->
            RandomAccessFile(wav, "r").use { f ->
                f.seek(offset); val buf = ByteArray(64 * 1024); var left = length
                while (left > 0) { val n = f.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; out.write(buf, 0, n); left -= n }
            }
        }
        val started = System.nanoTime()
        val outcome = PhoneSpeakerEngine.create(app).label(audio, speakers, StepDeadline.SINGLE_STEP)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        return when (outcome) {
            is SpeakerOutcome.Turns -> "OK audio=${totalMs}ms took=${tookMs}ms rtf=${"%.3f".format(tookMs.toDouble() / totalMs)} speakers=${outcome.speakers} turns=${outcome.turns.size}\n" +
                outcome.turns.joinToString("\n") { "${it.speaker} ${it.startMs} ${it.endMs}" }
            is SpeakerOutcome.Failed -> "FAILED ${outcome.kind} took=${tookMs}ms ${outcome.note}"
            is SpeakerOutcome.Words -> "FAILED unexpected words"
        }
    }

    /** Offset and length of the `data` chunk of a 16 kHz, 16 bit, mono PCM WAV, or null for anything else. */
    private fun dataChunk(f: File): Pair<Long, Long>? = runCatching {
        RandomAccessFile(f, "r").use { r ->
            val head = ByteArray(12); r.readFully(head)
            if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return null
            var ok = false
            while (r.filePointer + 8 <= r.length()) {
                val h = ByteArray(8); r.readFully(h); val id = String(h, 0, 4)
                val size = (h[4].toLong() and 255) or ((h[5].toLong() and 255) shl 8) or ((h[6].toLong() and 255) shl 16) or ((h[7].toLong() and 255) shl 24)
                if (id == "fmt ") {
                    val fmt = ByteArray(16); r.readFully(fmt)
                    val format = (fmt[0].toInt() and 255) or (fmt[1].toInt() shl 8); val channels = fmt[2].toInt(); val rate = (fmt[4].toInt() and 255) or ((fmt[5].toInt() and 255) shl 8) or ((fmt[6].toInt() and 255) shl 16)
                    val bits = fmt[14].toInt()
                    ok = format == 1 && channels == 1 && rate == 16_000 && bits == 16
                    r.seek(r.filePointer + size - 16 + (size and 1))
                } else if (id == "data") return if (ok) r.filePointer to minOf(size, r.length() - r.filePointer) else null
                else r.seek(r.filePointer + size + (size and 1))
            }
            null
        }
    }.getOrNull()

    private fun log(s: String) { Log.i("SpeakerBench", s) }
}
