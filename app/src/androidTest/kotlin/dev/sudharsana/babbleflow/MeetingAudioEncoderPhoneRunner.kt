package dev.sudharsana.babbleflow

import android.app.Activity
import android.app.Instrumentation
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Real device run of [MeetingAudioEncoder] (ADR-011 D6): the JVM tests use a stand in codec, this one drives the platform AAC encoder.
 * Checks, for a 16 kHz meeting and for 44.1 and 48 kHz meetings that [MeetingPcm.stream] resamples: every ADTS header (same [Adts.inspect] the
 * app runs), the audio length, the size against the ADR's 22 MB an hour, no file written to the app's directories, and a decode back through
 * MediaExtractor and MediaCodec. It also reports the encode time and the peak memory.
 *
 * Run it on the `spike` build (application id `.spike`, so it never touches the installed app). That variant has no androidTest component and the
 * manifest names another runner, so edit `app/build.gradle.kts` locally and do not commit the edit: in the spike `beforeVariants` block add
 * `variant.deviceTests[com.android.build.api.variant.DeviceTestBuilder.ANDROID_TEST_TYPE]?.enable = true`, and set `testInstrumentationRunner` to
 * `dev.sudharsana.babbleflow.MeetingAudioEncoderPhoneRunner`. Then `./gradlew :app:assembleOssSpike :app:assembleOssSpikeAndroidTest`, install both
 * APKs, and `adb shell am instrument -w -r dev.sudharsana.babblescribe.spike.test/dev.sudharsana.babbleflow.MeetingAudioEncoderPhoneRunner`.
 * Read the INSTRUMENTATION_RESULT stream (CASE, DECODE and RESULT lines).
 */
class MeetingAudioEncoderPhoneRunner : Instrumentation() {
    private val failures = mutableListOf<String>()
    private val report = StringBuilder()

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        try {
            for (rate in listOf(16_000, 44_100, 48_000)) runCase(rate, seconds = 180)
        } catch (t: Throwable) {
            failures += "crash: $t\n${t.stackTraceToString()}"
        }
        val verdict = if (failures.isEmpty()) "PASS" else "FAIL"
        report.append("RESULT $verdict\n"); failures.forEach { report.append("FAILURE $it\n") }
        android.util.Log.i(TAG, report.toString())
        finish(if (failures.isEmpty()) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, report.toString()) })
    }

    private fun check(ok: Boolean, what: String) { if (!ok) failures += what }

    /** A speech like signal: a gliding voiced pitch with formant like harmonics, a syllable rhythm, pauses and a little noise. Deterministic. */
    private fun signal(rate: Int, seconds: Int): ShortArray {
        val out = ShortArray(rate * seconds); var phase = 0.0; var seed = 12345L
        for (i in out.indices) {
            val t = i.toDouble() / rate
            val f0 = 110.0 + 40.0 * sin(2 * PI * 0.3 * t) + 15.0 * sin(2 * PI * 2.1 * t)
            phase += 2 * PI * f0 / rate
            var v = 0.0
            for (h in 1..12) v += sin(h * phase) / h * (if (h in 3..5 || h in 8..9) 2.0 else 1.0)
            val syllable = 0.5 + 0.5 * sin(2 * PI * 4.0 * t)
            val pause = if ((t % 7.0) > 5.6) 0.0 else 1.0
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = ((seed shr 33).toInt() and 0xFFFF) / 65536.0 - 0.5
            out[i] = ((v * 1800.0 * syllable * pause + noise * 300.0).coerceIn(-32000.0, 32000.0)).toInt().toShort()
        }
        return out
    }

    private fun rms(s: ShortArray, from: Int = 0, to: Int = s.size): Double {
        var sum = 0.0; for (i in from until to) sum += s[i].toDouble() * s[i]
        return sqrt(sum / (to - from).coerceAtLeast(1))
    }

    private fun dirSnapshot(): Map<String, Long> {
        val c = targetContext
        val roots = listOfNotNull(c.filesDir, c.cacheDir, c.codeCacheDir, c.noBackupFilesDir, c.getExternalFilesDir(null), c.externalCacheDir)
        return roots.flatMap { r -> r.walkTopDown().filter(File::isFile).map { it.path to it.length() }.toList() }.toMap()
    }

    private fun runCase(rate: Int, seconds: Int) {
        val tag = "${rate}Hz"
        val pcm = signal(rate, seconds)
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> pcm.forEach { b.putShort(it) } }.array()
        val segmentBytes = rate * 2 * 10          // ten second stored segments
        val audio = MeetingAudio(seconds * 1000L) { out ->
            MeetingPcm.stream(rate, sequence { var at = 0; while (at < bytes.size) { val n = minOf(segmentBytes, bytes.size - at); yield(bytes.copyOfRange(at, at + n)); at += n } }, out)
        }
        val before = dirSnapshot()
        System.gc(); val baseHeap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }; val baseNative = Debug.getNativeHeapAllocatedSize()
        var peakHeap = 0L; var peakNative = 0L; var peakPss = 0
        val sampler = Thread {
            val mi = Debug.MemoryInfo()
            while (!Thread.currentThread().isInterrupted) {
                peakHeap = maxOf(peakHeap, Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() })
                peakNative = maxOf(peakNative, Debug.getNativeHeapAllocatedSize())
                Debug.getMemoryInfo(mi); peakPss = maxOf(peakPss, mi.totalPss)
                try { Thread.sleep(20) } catch (_: InterruptedException) { return@Thread }
            }
        }.also { it.start() }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val result = MeetingAudioEncoder().encode(audio)
        val encodeMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000
        sampler.interrupt(); sampler.join()

        val after = dirSnapshot()
        check(after == before, "$tag: files changed on disk: ${(after.keys - before.keys)} ")
        if (result !is MeetingAudioEncoder.Result.Done) { failures += "$tag: encode returned $result"; return }
        val data = result.bytes.copyOf(result.size) // the encoder hands over its buffer, which can be longer than the stream
        val info = Adts.inspect(data)
        check(info != null, "$tag: Adts.inspect rejected the stream")
        val frames = info?.frames ?: 0
        val expectedFrames = seconds * MeetingPcm.RATE / Adts.SAMPLES_PER_FRAME
        check(abs(frames - expectedFrames) <= 4, "$tag: $frames frames, expected about $expectedFrames")
        check(abs(result.audioMs - seconds * 1000L) <= 300, "$tag: audioMs ${result.audioMs}, expected about ${seconds * 1000L}")
        val perHour = data.size.toDouble() / seconds * 3600
        check(perHour in 18e6..26e6, "$tag: ${"%.1f".format(perHour / 1e6)} MB an hour, ADR expects about 22")

        report.append("CASE $tag frames=$frames expected=$expectedFrames audioMs=${result.audioMs} bytes=${data.size} mbPerHour=${"%.2f".format(perHour / 1e6)} " +
            "encodeMs=$encodeMs realtimeX=${"%.1f".format(seconds * 1000.0 / encodeMs)} " +
            "peakJavaHeapMb=${"%.1f".format(peakHeap / 1e6)} (base ${"%.1f".format(baseHeap / 1e6)}) peakNativeMb=${"%.1f".format(peakNative / 1e6)} (base ${"%.1f".format(baseNative / 1e6)}) peakPssMb=${peakPss / 1024}\n")
        decodeAndCompare(tag, data, pcm, rate, seconds)
    }

    /** Plays the ADTS bytes back through the platform extractor and decoder (from memory), and compares length and loudness with the input. */
    private fun decodeAndCompare(tag: String, data: ByteArray, original: ShortArray, rate: Int, seconds: Int) {
        val source = object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position >= data.size) return -1
                val n = minOf(size, data.size - position.toInt()); System.arraycopy(data, position.toInt(), buffer, offset, n); return n
            }
            override fun getSize() = data.size.toLong()
            override fun close() {}
        }
        val extractor = MediaExtractor().apply { setDataSource(source) }
        try {
            check(extractor.trackCount == 1, "$tag: extractor found ${extractor.trackCount} tracks")
            val format = extractor.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME)
            check(mime == MediaFormat.MIMETYPE_AUDIO_AAC, "$tag: extractor mime $mime")
            check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 16_000 && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1, "$tag: extractor format $format")
            extractor.selectTrack(0)
            val decoder = MediaCodec.createDecoderByType(mime!!)
            val decoded = ArrayList<Short>(16_000 * seconds)
            try {
                decoder.configure(format, null, null, 0); decoder.start()
                val info = MediaCodec.BufferInfo(); var inputDone = false; var outputDone = false; var spins = 0
                while (!outputDone && spins < 200_000) {
                    if (!inputDone) {
                        val i = decoder.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val buf = decoder.getInputBuffer(i)!!
                            val n = extractor.readSampleData(buf, 0)
                            if (n < 0) { decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                            else { decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
                        }
                    }
                    val o = decoder.dequeueOutputBuffer(info, 5_000)
                    if (o >= 0) {
                        val out = decoder.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                        out.position(info.offset); out.limit(info.offset + info.size)
                        while (out.remaining() >= 2) decoded.add(out.short)
                        decoder.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    } else spins++
                }
                check(outputDone, "$tag: decoder never reached the end of the stream")
            } finally { runCatching { decoder.stop() }; decoder.release() }
            val dec = decoded.toShortArray()
            val decodedMs = dec.size * 1000L / 16_000
            check(abs(decodedMs - seconds * 1000L) <= 300, "$tag: decoded ${decodedMs} ms, expected about ${seconds * 1000L}")
            // Loudness over the whole run: AAC at 48 kbps keeps the level within a few dB. Original is at its own rate, so compare RMS only.
            val inRms = rms(original); val outRms = rms(dec)
            check(outRms > 0.5 * inRms && outRms < 1.5 * inRms, "$tag: decoded RMS ${"%.0f".format(outRms)} vs input ${"%.0f".format(inRms)}")
            report.append("DECODE $tag samples=${dec.size} ms=$decodedMs rmsIn=${"%.0f".format(inRms)} rmsOut=${"%.0f".format(outRms)}\n")
        } finally { extractor.release() }
    }

    private companion object { const val TAG = "MeetingEncoderPhone" }
}
