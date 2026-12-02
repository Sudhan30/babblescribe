package dev.sudharsana.babbleflow

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** How decoding a shared file ended. No case carries a file name or any text of the file. */
internal sealed interface DecodeResult {
    /** [durationMs] counts the decoded samples that were written, not what the container claims. [cutAt40] is true when audio was left over. */
    class Ok(val durationMs: Long, val cutAt40: Boolean) : DecodeResult
    object NoAudio : DecodeResult
    object HasVideo : DecodeResult
    object Failed : DecodeResult
    object Stalled : DecodeResult
}

/** Receives 16 kHz, 16 bit, mono, little endian PCM in order. [length] bytes of [pcm] are valid, and the array is reused after the call returns. */
internal fun interface PcmSink { fun write(pcm: ByteArray, length: Int) }

/** The two limits that bound a decode, and a way to stop it. [now] and the clock it reads are replaceable so a test needs no real waiting. */
internal class DecodeLimits(
    val maxDecodedMs: Long = MAX_DECODED_MS,
    val stallMs: Long = STALL_MS,
    val cancelled: () -> Boolean = { false },
    val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    companion object {
        /** Decoding stops after this much decoded audio, whatever the container claims. */
        const val MAX_DECODED_MS = 40L * 60 * 1000
        /** A decoder that gives no output for this long is stopped. */
        const val STALL_MS = 10_000L
    }
}

internal interface AudioImportDecoder {
    fun decode(staged: StagedSource, sink: PcmSink, limits: DecodeLimits = DecodeLimits()): DecodeResult
}

// ---- The seam over MediaExtractor and MediaCodec -------------------------------------------------------------------------------------------------

internal class TrackInfo(val mime: String?, val sampleRate: Int, val channels: Int)

internal sealed interface CodecOutput {
    object Again : CodecOutput
    class Format(val sampleRate: Int, val channels: Int, val pcmFloat: Boolean) : CodecOutput
    /** [bytes] is a copy: the codec's buffer was already given back. */
    class Data(val bytes: ByteArray, val end: Boolean) : CodecOutput
}

internal interface CodecPort : AutoCloseable {
    /** The index of a free input buffer, or -1 when there is none yet. */
    fun dequeueInput(timeoutUs: Long): Int
    fun inputBuffer(index: Int): ByteBuffer
    fun queueInput(index: Int, size: Int, presentationUs: Long, end: Boolean)
    fun dequeueOutput(timeoutUs: Long): CodecOutput
}

internal interface ExtractorPort : AutoCloseable {
    val trackCount: Int
    fun track(index: Int): TrackInfo
    fun select(index: Int)
    /** Copies the next sample into [buffer] and returns its size, or -1 at the end. */
    fun readSample(buffer: ByteBuffer): Int
    val sampleTimeUs: Long
    fun advance(): Boolean
    fun createCodec(index: Int): CodecPort
}

internal fun interface MediaPorts { fun openExtractor(source: StagedSource): ExtractorPort }

// ---- The decoder ---------------------------------------------------------------------------------------------------------------------------------

/**
 * The decoder: Android's own [MediaExtractor] and [MediaCodec] through [MediaPorts]. What it does, in order: refuse a file with any video track,
 * take the first audio track only, decode, mix to mono, resample to 16 kHz, and write that to the sink. It stops at [DecodeLimits.maxDecodedMs] of
 * decoded samples (counted here, never taken from the container) and after [DecodeLimits.stallMs] without output. Every other trouble, including an
 * exception from the platform, is [DecodeResult.Failed]. It never logs and never builds a path.
 */
internal class MediaAudioImportDecoder(private val media: MediaPorts) : AudioImportDecoder {
    override fun decode(staged: StagedSource, sink: PcmSink, limits: DecodeLimits): DecodeResult {
        var extractor: ExtractorPort? = null
        var codec: CodecPort? = null
        try {
            extractor = media.openExtractor(staged)
            val count = extractor.trackCount
            if (count < 0) return DecodeResult.Failed
            val tracks = (0 until count).map { extractor.track(it) }
            if (tracks.any { it.mime.orEmpty().startsWith("video/") }) return DecodeResult.HasVideo
            val index = tracks.indexOfFirst { it.mime.orEmpty().startsWith("audio/") }
            if (index < 0) return DecodeResult.NoAudio
            extractor.select(index)
            codec = extractor.createCodec(index)
            return pump(extractor, codec, tracks[index], sink, limits)
        } catch (_: Exception) {
            return DecodeResult.Failed
        } finally {
            runCatching { codec?.close() }
            runCatching { extractor?.close() }
        }
    }

    private fun pump(extractor: ExtractorPort, codec: CodecPort, track: TrackInfo, sink: PcmSink, limits: DecodeLimits): DecodeResult {
        val out = Converter(sink, limits.maxDecodedMs * TARGET_RATE / 1000, track.sampleRate, track.channels, false)
        var inputDone = false
        var lastOutputAt = limits.now()
        while (true) {
            if (limits.cancelled()) return DecodeResult.Failed
            if (!inputDone) {
                val slot = codec.dequeueInput(WAIT_US)
                if (slot >= 0) {
                    val buffer = codec.inputBuffer(slot).apply { clear() }
                    val size = extractor.readSample(buffer)
                    if (size < 0) { codec.queueInput(slot, 0, 0, true); inputDone = true }
                    else { codec.queueInput(slot, size, extractor.sampleTimeUs.coerceAtLeast(0), false); extractor.advance() }
                }
            }
            when (val o = codec.dequeueOutput(WAIT_US)) {
                CodecOutput.Again -> {}
                is CodecOutput.Format -> out.setFormat(o.sampleRate, o.channels, o.pcmFloat)
                is CodecOutput.Data -> {
                    if (o.bytes.isNotEmpty() || o.end) lastOutputAt = limits.now()
                    if (!out.accept(o.bytes)) return DecodeResult.Ok(out.durationMs, out.cut)
                    if (o.end) {
                        out.finish()
                        return if (out.emitted == 0L) DecodeResult.NoAudio else DecodeResult.Ok(out.durationMs, out.cut)
                    }
                }
            }
            if (limits.now() - lastOutputAt > limits.stallMs) return DecodeResult.Stalled
        }
    }

    /** Turns codec output into the sink's format and counts what it wrote. Stops writing at [maxSamples], and says so. */
    private class Converter(private val sink: PcmSink, private val maxSamples: Long, rate: Int, channels: Int, pcmFloat: Boolean) {
        private var rate = rate
        private var channels = channels
        private var pcmFloat = pcmFloat
        private var resampler: StreamingResampler? = null
        private var carry = ByteArray(0)
        private val block = ByteArray(OUT_BLOCK)
        var emitted = 0L
            private set
        var cut = false
            private set
        val durationMs get() = emitted * 1000 / TARGET_RATE

        fun setFormat(newRate: Int, newChannels: Int, newFloat: Boolean) {
            flushResampler()
            rate = newRate; channels = newChannels; pcmFloat = newFloat; carry = ByteArray(0)
        }

        /** False once the limit is reached and audio was left over: the caller stops. */
        fun accept(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return true
            check(rate in MIN_RATE..MAX_RATE && channels in 1..MAX_CHANNELS) { "Unsupported audio" }
            val width = if (pcmFloat) 4 else 2
            val frame = width * channels
            val data = if (carry.isEmpty()) bytes else carry + bytes
            val frames = data.size / frame
            carry = data.copyOfRange(frames * frame, data.size)
            val mono = ShortArray(frames)
            val view = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until frames) {
                var sum = 0
                for (c in 0 until channels) {
                    val at = f * frame + c * width
                    sum += if (pcmFloat) (view.getFloat(at).coerceIn(-1f, 1f) * 32767f).toInt() else view.getShort(at).toInt()
                }
                mono[f] = (sum / channels).toShort()
            }
            val r = resampler ?: StreamingResampler(rate, TARGET_RATE).also { resampler = it }
            return r.push(mono, frames) { chunk, n -> write(chunk, n) }
        }

        private fun flushResampler() {
            val r = resampler ?: return
            resampler = null
            if (!cut) r.finish { chunk, n -> write(chunk, n) }
        }

        fun finish() = flushResampler()

        /** Writes [n] samples, but never past the limit. Sets [cut] when it had to drop some. */
        private fun write(samples: ShortArray, n: Int): Boolean {
            if (cut) return false
            val room = maxSamples - emitted
            val take = minOf(n.toLong(), room).toInt()
            var done = 0
            while (done < take) {
                val part = minOf(take - done, OUT_BLOCK / 2)
                for (i in 0 until part) {
                    val s = samples[done + i].toInt()
                    block[2 * i] = s.toByte(); block[2 * i + 1] = (s shr 8).toByte()
                }
                sink.write(block, part * 2)
                done += part
            }
            emitted += take
            if (take < n) { cut = true; return false }
            return true
        }
    }

    private companion object {
        const val WAIT_US = 10_000L
        const val TARGET_RATE = 16_000
        const val OUT_BLOCK = 32_768
        const val MIN_RATE = 8_000
        const val MAX_RATE = 192_000
        const val MAX_CHANNELS = 8
    }
}

/**
 * Streaming form of [resamplePcm]: the same windowed sinc filter, fed block by block, so the 40 minutes never sit in memory. Output samples are the
 * same as [resamplePcm] gives for the whole input. [push] calls [emit] with finished samples and returns false as soon as [emit] does.
 */
internal class StreamingResampler(private val sourceRate: Int, private val targetRate: Int) {
    private val phases = targetRate / gcd(sourceRate, targetRate)
    private val filters: Array<DoubleArray>
    private var window = FloatArray(0)
    private var windowStart = 0L   // the global index of window[0]
    private var total = 0L         // input samples received
    private var nextOut = 0L
    private val out = ShortArray(BLOCK)

    init {
        val cutoff = minOf(1.0, targetRate.toDouble() / sourceRate) * .92
        filters = Array(phases) { phase ->
            val fraction = phase.toDouble() / phases
            DoubleArray(33) { tap ->
                val x = fraction - (tap - 16); val z = Math.PI * x * cutoff
                (if (kotlin.math.abs(z) < 1e-9) 1.0 else kotlin.math.sin(z) / z) * (.5 + .5 * kotlin.math.cos(Math.PI * x / 17))
            }
        }
    }

    fun push(samples: ShortArray, count: Int, emit: (ShortArray, Int) -> Boolean): Boolean {
        // Same rate: the samples go through untouched, as [resamplePcm] returns its input then.
        if (sourceRate == targetRate) return count == 0 || emit(samples, count)
        val keep = window.size
        window = window.copyOf(keep + count)
        for (i in 0 until count) window[keep + i] = samples[i] / 32768f
        total += count
        return produce(final = false, emit = emit)
    }

    fun finish(emit: (ShortArray, Int) -> Boolean) { if (sourceRate != targetRate) produce(final = true, emit = emit) }

    private fun produce(final: Boolean, emit: (ShortArray, Int) -> Boolean): Boolean {
        val limit = if (final) total * targetRate / sourceRate else Long.MAX_VALUE
        var n = 0
        var ok = true
        while (nextOut < limit) {
            val numerator = nextOut * sourceRate
            val center = numerator / targetRate
            if (!final && center + 16 >= total) break
            val phase = ((numerator % targetRate) * phases / targetRate).toInt()
            val filter = filters[phase]
            var sum = 0.0; var weights = 0.0
            for (tap in 0..32) {
                val at = center + tap - 16
                if (at < 0 || at >= total) continue
                val weight = filter[tap]; sum += window[(at - windowStart).toInt()] * weight; weights += weight
            }
            out[n++] = ((if (weights == 0.0) 0.0 else sum / weights) * 32767).toInt().coerceIn(-32768, 32767).toShort()
            nextOut++
            if (n == BLOCK) { ok = emit(out, n); n = 0; if (!ok) break }
        }
        if (ok && n > 0) ok = emit(out, n)
        // Drop what no later output can read.
        val needFrom = maxOf(0L, nextOut * sourceRate / targetRate - 16)
        val drop = (needFrom - windowStart).coerceIn(0, window.size.toLong()).toInt()
        if (drop > 0) { window = window.copyOfRange(drop, window.size); windowStart += drop }
        return ok
    }

    private companion object {
        const val BLOCK = 8_192
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}

// ---- The real ports ------------------------------------------------------------------------------------------------------------------------------

/** [MediaExtractor] over a [StagedSource]: the platform reads the encrypted file through [StagedSource.readAt], so no plain copy is made. */
internal object AndroidMediaPorts : MediaPorts {
    override fun openExtractor(source: StagedSource): ExtractorPort {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(object : MediaDataSource() {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = source.readAt(position, buffer, offset, size)
                override fun getSize(): Long = source.size
                override fun close() {}
            })
        } catch (e: Throwable) { runCatching { extractor.release() }; throw e }
        return object : ExtractorPort {
            override val trackCount get() = extractor.trackCount
            override fun track(index: Int): TrackInfo {
                val f = extractor.getTrackFormat(index)
                return TrackInfo(
                    f.getString(MediaFormat.KEY_MIME),
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0,
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0,
                )
            }
            override fun select(index: Int) = extractor.selectTrack(index)
            override fun readSample(buffer: ByteBuffer): Int = extractor.readSampleData(buffer, 0)
            override val sampleTimeUs get() = extractor.sampleTime
            override fun advance() = extractor.advance()
            override fun createCodec(index: Int): CodecPort {
                val format = extractor.getTrackFormat(index)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: throw IOException("No type"))
                try { codec.configure(format, null, null, 0); codec.start() } catch (e: Throwable) { runCatching { codec.release() }; throw e }
                return object : CodecPort {
                    private val info = MediaCodec.BufferInfo()
                    override fun dequeueInput(timeoutUs: Long) = codec.dequeueInputBuffer(timeoutUs)
                    override fun inputBuffer(index: Int): ByteBuffer = codec.getInputBuffer(index) ?: throw IOException("No input buffer")
                    override fun queueInput(index: Int, size: Int, presentationUs: Long, end: Boolean) =
                        codec.queueInputBuffer(index, 0, size, presentationUs, if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    override fun dequeueOutput(timeoutUs: Long): CodecOutput {
                        val i = codec.dequeueOutputBuffer(info, timeoutUs)
                        return when {
                            i == MediaCodec.INFO_TRY_AGAIN_LATER -> CodecOutput.Again
                            i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val f = codec.outputFormat
                                CodecOutput.Format(
                                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0,
                                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0,
                                    f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT,
                                )
                            }
                            i >= 0 -> {
                                val bytes = ByteArray(info.size.coerceAtLeast(0))
                                codec.getOutputBuffer(i)?.let { b -> b.position(info.offset); b.limit(info.offset + bytes.size); b.get(bytes) }
                                codec.releaseOutputBuffer(i, false)
                                CodecOutput.Data(bytes, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                            }
                            else -> CodecOutput.Again
                        }
                    }
                    override fun close() { runCatching { codec.stop() }; codec.release() }
                }
            }
            override fun close() { extractor.release() }
        }
    }
}

/** The real decoder, on the platform's codecs. */
internal fun platformAudioImportDecoder(): AudioImportDecoder = MediaAudioImportDecoder(AndroidMediaPorts)
