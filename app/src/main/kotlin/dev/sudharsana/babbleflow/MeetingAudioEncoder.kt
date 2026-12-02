package dev.sudharsana.babbleflow

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * ADTS framing for AAC LC, 16 kHz, mono (ADR-011 section 3, Path A). A frame is a 7 byte header (no CRC) and one raw AAC frame, so a stream of them
 * is a file Scribe can read without a container.
 */
internal object Adts {
    const val HEADER_BYTES = 7
    /** Sampling frequency index 8 is 16,000 Hz. */
    private const val RATE_INDEX = 8
    private const val MAX_FRAME = 0x1FFF
    /** One AAC frame holds 1,024 samples per channel. */
    const val SAMPLES_PER_FRAME = 1024

    /** The header for a frame whose raw AAC data is [rawBytes] long, or null when the whole frame would not fit the 13 bit length field. */
    fun header(rawBytes: Int): ByteArray? {
        val length = rawBytes + HEADER_BYTES
        if (rawBytes < 0 || length > MAX_FRAME) return null
        return byteArrayOf(
            0xFF.toByte(),                                    // sync, all ones
            0xF1.toByte(),                                    // sync, MPEG 4, layer 0, no CRC
            ((1 shl 6) or (RATE_INDEX shl 2)).toByte(),       // profile 1 is AAC LC, rate index, channel config high bit 0
            ((1 shl 6) or ((length shr 11) and 0x3)).toByte(), // channel config 1 (mono), length high bits
            ((length shr 3) and 0xFF).toByte(),
            (((length and 0x7) shl 5) or 0x1F).toByte(),      // length low bits, buffer fullness all ones
            0xFC.toByte(),                                    // fullness low bits, one raw data block
        )
    }

    /** What [inspect] found: the number of frames and the audio length they hold. */
    class Info(val frames: Int, val audioMs: Long)

    /**
     * Walks [data] frame by frame and returns its [Info], or null when it is not a clean ADTS stream of AAC LC, 16 kHz, mono: a bad sync word, a
     * layer or rate or channel count that is not ours, a frame shorter than its header or longer than the data, or bytes left over after the last
     * frame. Cheap enough to run on a whole meeting (about 31 frames a second).
     */
    fun inspect(data: ByteArray, size: Int = data.size): Info? {
        var at = 0; var frames = 0
        while (at < size) {
            if (size - at < HEADER_BYTES) return null
            val b1 = data[at + 1].toInt() and 0xFF; val b2 = data[at + 2].toInt() and 0xFF
            val b3 = data[at + 3].toInt() and 0xFF; val b4 = data[at + 4].toInt() and 0xFF; val b5 = data[at + 5].toInt() and 0xFF
            if ((data[at].toInt() and 0xFF) != 0xFF || (b1 and 0xF6) != 0xF0) return null    // sync, layer 0
            if (b1 and 1 != 1) return null                                                     // we write no CRC
            if ((b2 shr 6) != 1 || ((b2 shr 2) and 0xF) != RATE_INDEX) return null
            if ((((b2 and 1) shl 2) or (b3 shr 6)) != 1) return null
            val length = ((b3 and 0x3) shl 11) or (b4 shl 3) or (b5 shr 5)
            if (length <= HEADER_BYTES || length > size - at) return null
            at += length; frames++
        }
        return if (frames == 0) null else Info(frames, frames * SAMPLES_PER_FRAME * 1000L / MeetingPcm.RATE)
    }
}

/** Turns PCM into raw AAC frames. One instance per encode; [release] always runs. */
internal interface AacCodec {
    /** Encodes [length] bytes of 16 kHz, 16 bit, little endian, mono PCM from [pcm] at [offset]; each finished raw frame goes to [onFrame]. */
    fun write(pcm: ByteArray, offset: Int, length: Int, onFrame: (ByteArray) -> Unit)
    /** Ends the stream: every frame still inside the codec goes to [onFrame]. */
    fun finish(onFrame: (ByteArray) -> Unit)
    fun release()
}

/** The platform encoder: AAC LC, mono, 16 kHz, 48 kbps. */
internal class MediaCodecAac : AacCodec {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var ptsUs = 0L
    private var ended = false

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MeetingPcm.RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, MeetingAudioEncoder.BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_BYTES)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    override fun write(pcm: ByteArray, offset: Int, length: Int, onFrame: (ByteArray) -> Unit) {
        // A 16 bit sample is two bytes. The caller ([MeetingAudioEncoder]) always hands over whole samples; an odd length would otherwise never finish.
        require(length and 1 == 0) { "The encoder takes whole samples" }
        var at = offset; val end = offset + length
        var idle = 0
        while (at < end) {
            val index = codec.dequeueInputBuffer(WAIT_US)
            if (index < 0) { drain(onFrame); if (++idle > MAX_IDLE) throw IOException("The encoder stopped taking audio"); continue }
            idle = 0
            val buffer = codec.getInputBuffer(index) ?: throw IOException("The encoder gave no input buffer")
            buffer.clear()
            val n = minOf(end - at, buffer.remaining()) and 1.inv()
            if (n <= 0) throw IOException("The encoder gave no usable input buffer")
            buffer.put(pcm, at, n)
            codec.queueInputBuffer(index, 0, n, ptsUs, 0)
            ptsUs += n / 2L * 1_000_000L / MeetingPcm.RATE
            at += n
            drain(onFrame)
        }
    }

    override fun finish(onFrame: (ByteArray) -> Unit) {
        var idle = 0
        while (true) {
            val index = codec.dequeueInputBuffer(WAIT_US)
            if (index >= 0) { codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
            drain(onFrame)
            if (++idle > MAX_IDLE) throw IOException("The encoder stopped taking audio")
        }
        idle = 0
        while (!ended) {
            if (!drain(onFrame) && ++idle > MAX_IDLE) throw IOException("The encoder did not finish")
        }
    }

    /** Moves every finished frame out. True when anything came out. */
    private fun drain(onFrame: (ByteArray) -> Unit): Boolean {
        var any = false
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index >= 0 -> {
                    any = true
                    try {
                        // The codec config packet is not audio and does not go in an ADTS stream: the header carries it.
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val buffer = codec.getOutputBuffer(index) ?: throw IOException("The encoder gave no output buffer")
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            onFrame(ByteArray(info.size).also { buffer.get(it) })
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                    } finally { codec.releaseOutputBuffer(index, false) }
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return any
                else -> any = true       // format or buffers changed: look again
            }
        }
    }

    override fun release() { runCatching { codec.stop() }; runCatching { codec.release() } }

    private companion object {
        const val INPUT_BYTES = 16_384
        const val WAIT_US = 10_000L
        /** About 10 s with no progress at all. A real encoder runs far faster than the audio. */
        const val MAX_IDLE = 1_000
    }
}

/**
 * The one upload format of the all in one step (ADR-011 D6): AAC LC, mono, 16 kHz, 48 kbps, in ADTS frames, encoded in memory while the meeting
 * streams out of the store (about 22 MB an hour). Nothing plaintext reaches disk, and each stored segment is wiped by [MeetingPcm.stream] after use.
 * There is no second format and no runtime fallback: an encoder that is missing or fails is a failed step ([Result.Failed]).
 *
 * DM6 (one real Scribe call by the owner) settles AAC against WAV. If it picks WAV, this file is replaced by a WAV writer under [WAV_MAX_MS].
 */
internal class MeetingAudioEncoder(private val newCodec: () -> AacCodec = { MediaCodecAac() }) {
    sealed interface Result {
        /**
         * [bytes] holds the ADTS stream in its first [size] bytes (the array may be longer: it is handed over without a copy, so a long meeting never
         * exists twice in memory) and [audioMs] is the length of audio the frames hold. The caller wipes [bytes] after the upload.
         */
        class Done(val bytes: ByteArray, val size: Int, val audioMs: Long, val grows: Int = 0) : Result
        /** The stream would pass the byte limit. */
        object TooBig : Result
        object Failed : Result
    }

    private class OverLimit : IOException()

    /** A byte buffer that grows only as needed, never past [limit], and wipes what it leaves behind. */
    private class Buffer(initial: Int, private val limit: Int) {
        var bytes = ByteArray(initial.coerceIn(1, limit)); private set
        var size = 0; private set
        /** How many times the buffer had to be replaced by a bigger one: zero when the first estimate was enough. */
        var grows = 0; private set
        fun add(part: ByteArray) {
            if (size + part.size > bytes.size) {
                val grown = ByteArray(minOf(limit.toLong(), maxOf(size + part.size.toLong(), bytes.size + bytes.size / 2L + 1_024)).toInt())
                bytes.copyInto(grown, 0, 0, size); bytes.fill(0); bytes = grown; grows++
            }
            part.copyInto(bytes, size); size += part.size
        }
        fun wipe() = bytes.fill(0)
    }

    /**
     * Encodes [audio], stopping with [Result.TooBig] once the stream would pass [maxBytes]. [stillWanted] runs once per stored segment and may throw a
     * `CancellationException`, so a stopped pass does not encode the rest of a long meeting.
     */
    fun encode(audio: MeetingAudio, maxBytes: Long = MAX_BYTES, stillWanted: () -> Unit = {}): Result {
        val limit = minOf(maxBytes, Int.MAX_VALUE.toLong() - 8).toInt()
        // Sized from the frame count: every frame costs its raw bytes (about BIT_RATE / 8 a second) plus a 7 byte header.
        val frames = audio.totalMs * MeetingPcm.RATE / 1000 / Adts.SAMPLES_PER_FRAME + 2
        // Five percent of headroom: an encoder runs a little over its bit rate now and then, and a regrow of a long meeting holds two buffers at once.
        val estimate = (audio.totalMs / 1000 * BIT_RATE / 8 + frames * Adts.HEADER_BYTES) / 100 * 105 + 65_536
        val out = Buffer(minOf(estimate, limit.toLong()).toInt(), limit)
        val codec = try { newCodec() } catch (_: Exception) { out.wipe(); return Result.Failed }
        var done = false
        try {
            fun frame(raw: ByteArray) {
                val header = Adts.header(raw.size) ?: throw IOException("A frame was too long")
                if (out.size.toLong() + header.size + raw.size > maxBytes) throw OverLimit()
                out.add(header); out.add(raw)
            }
            val sink = object : OutputStream() {
                // The codec takes whole 16 bit samples: an odd last byte waits for the next write.
                private var odd = -1
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    stillWanted()
                    var at = off; var end = off + len
                    if (odd >= 0 && at < end) { codec.write(byteArrayOf(odd.toByte(), b[at]), 0, 2, ::frame); at++; odd = -1 }
                    if ((end - at) and 1 == 1) { odd = b[end - 1].toInt() and 0xFF; end-- }
                    if (end > at) codec.write(b, at, end - at, ::frame)
                }
            }
            audio.feed(sink)
            codec.finish(::frame)
            val info = Adts.inspect(out.bytes, out.size) ?: return Result.Failed
            done = true
            return Result.Done(out.bytes, out.size, info.audioMs, out.grows)
        } catch (_: OverLimit) {
            return Result.TooBig
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.Failed
        } finally {
            codec.release()
            if (!done) out.wipe()
        }
    }

    companion object {
        const val BIT_RATE = 48_000
        /**
         * The most the app will upload in one request (ADR-011 section 3): a 4 hour meeting at 48 kbps is 86 MB of audio and about 90 MB with the
         * frame headers. Held at 95 MB until DM6 settles the format, so memory use stays bounded.
         */
        const val MAX_BYTES = 95_000_000L

        /**
         * Documented for DM6 and not used: if the real call shows Scribe refusing AAC, the one format becomes 16 kHz, 16 bit, mono WAV at 32,000 bytes
         * a second with a 44 byte header. Under [MAX_BYTES] that is 6,249,998 ms, about 104 minutes, so the step would skip a longer meeting.
         */
        const val WAV_MAX_MS = (MAX_BYTES - 44) / MeetingPcm.BYTES_PER_MS
    }
}
