package dev.sudharsana.babbleflow

import java.io.InputStream
import java.io.OutputStream

/**
 * What the app can offer of one saved recording to a Google backup (ADR-008 sections 3 and 5). The audio and the details are two
 * streams of named frames ([RecordingFrames]); each [audio] and [details] call opens a fresh stream that gives the same bytes every
 * time, because a resumed upload regenerates the sealed stream and a plan compares every chunk with what it saw first.
 */
internal interface BackupRecording {
    val id: String
    val createdAt: Long
    val sampleRate: Int
    val chunks: Int
    val frames: Long

    /** True while history does not let this recording leave the phone yet ([DiscardedTakes.held]): nothing of it is read. */
    val held: Boolean get() = false

    /** Frames `audio-0` to `audio-<chunks - 1>`, in order. */
    fun audio(): InputStream

    /** Frames `manifest`, `text-N` and `clean-<revision>-N`. */
    fun details(): InputStream
}

/**
 * The plaintext of a recording blob: frames, each `[name length: 2 bytes][name][data length: 4 bytes][data]`, big endian. Frames carry
 * the same member names the voice archive uses, so a restore hands each one to [RecordingStaging] and its checks (member name pattern,
 * 3 MB limit, [VoiceManifest.validate], [VoiceManifest.verifyStaged]) apply unchanged.
 */
internal object RecordingFrames {
    const val MAX_FRAME_BYTES = 3_000_000
    private const val MAX_NAME_BYTES = 128

    /** The details of one recording are small (a manifest and text); anything beyond this is not backed up. */
    const val MAX_DETAILS_BYTES = 64L shl 20
    const val MAX_DETAILS_FRAMES = 100_000

    val AUDIO_NAME = Regex("audio-[0-9]{1,5}")
    val DETAILS_NAME = Regex("(?:manifest|text-[0-9]{1,5}|clean-[a-f0-9]{64}-[0-9]{1,8})")

    /** The bytes of one frame in a stream. */
    fun frameSize(name: String, dataSize: Int): Long = 2L + name.length + 4 + dataSize

    /** The plaintext size of the audio blob of a recording of [chunks] segments and [frames] samples: exactly what a restore expects. */
    fun audioSize(chunks: Int, frames: Long): Long {
        var total = frames * 2
        for (i in 0 until chunks) total += frameSize("audio-$i", 0)
        return total
    }

    /** Turns lazily produced `(name, data)` pairs into a stream. Each data array is wiped once it has been read. */
    fun encode(frames: Iterator<Pair<String, ByteArray>>): InputStream = object : InputStream() {
        private var head = ByteArray(0)
        private var data = ByteArray(0)
        private var at = 0
        private var closed = false

        private fun advance(): Boolean {
            while (at >= head.size + data.size) {
                data.fill(0)
                if (!frames.hasNext()) { head = ByteArray(0); data = ByteArray(0); at = 0; return false }
                val (name, bytes) = frames.next()
                require(name.length in 1..MAX_NAME_BYTES && bytes.size <= MAX_FRAME_BYTES) { "Frame outside the limits" }
                val nameBytes = name.toByteArray(Charsets.US_ASCII)
                head = ByteArray(2 + nameBytes.size + 4)
                head[0] = (nameBytes.size shr 8).toByte(); head[1] = nameBytes.size.toByte()
                nameBytes.copyInto(head, 2)
                for (k in 0..3) head[2 + nameBytes.size + k] = (bytes.size shr (24 - 8 * k)).toByte()
                data = bytes
                at = 0
            }
            return true
        }

        override fun read(): Int {
            check(!closed) { "Stream is closed" }
            if (!advance()) return -1
            val value = if (at < head.size) head[at] else data[at - head.size]
            at++
            return value.toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            check(!closed) { "Stream is closed" }
            if (len == 0) return 0
            if (!advance()) return -1
            var copied = 0
            while (copied < len && at < head.size + data.size) {
                val count = if (at < head.size) minOf(len - copied, head.size - at) else minOf(len - copied, head.size + data.size - at)
                if (at < head.size) head.copyInto(b, off + copied, at, at + count) else data.copyInto(b, off + copied, at - head.size, at - head.size + count)
                at += count
                copied += count
            }
            return copied
        }

        override fun close() {
            closed = true
            data.fill(0)
        }
    }

    /**
     * Parses the frames written to it, one complete frame at a time, so a recording of many gigabytes is never in memory. A name that
     * does not match [allowed], a repeated name, a frame over [MAX_FRAME_BYTES] or more than [maxFrames] frames throws
     * [IllegalArgumentException]. Call [finish] at the end: a stream that stops inside a frame is refused.
     */
    class Reader(private val allowed: Regex, private val maxFrames: Int, private val onFrame: (name: String, data: ByteArray) -> Unit) : OutputStream() {
        private var state = NAME_LENGTH
        private val number = ByteArray(4)
        private var numberAt = 0
        private var name = ByteArray(0)
        private var nameAt = 0
        private var data = ByteArray(0)
        private var dataAt = 0
        private var current = ""
        private val seen = HashSet<String>()
        var frames = 0
            private set

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            val end = off + len
            while (at < end) {
                when (state) {
                    NAME_LENGTH, DATA_LENGTH -> {
                        val need = if (state == NAME_LENGTH) 2 else 4
                        while (numberAt < need && at < end) number[numberAt++] = b[at++]
                        if (numberAt == need) {
                            var value = 0
                            for (k in 0 until need) value = (value shl 8) or (number[k].toInt() and 0xff)
                            numberAt = 0
                            if (state == NAME_LENGTH) {
                                require(value in 1..MAX_NAME_BYTES) { "Invalid frame name" }
                                name = ByteArray(value); nameAt = 0; state = NAME
                            } else {
                                require(value in 0..MAX_FRAME_BYTES) { "Frame is too large" }
                                data = ByteArray(value); dataAt = 0; state = DATA
                                if (value == 0) complete()
                            }
                        }
                    }
                    NAME -> {
                        val count = minOf(end - at, name.size - nameAt)
                        b.copyInto(name, nameAt, at, at + count)
                        nameAt += count; at += count
                        if (nameAt == name.size) {
                            current = String(name, Charsets.US_ASCII)
                            require(allowed.matches(current)) { "Unexpected frame name" }
                            require(seen.add(current)) { "Repeated frame" }
                            require(seen.size <= maxFrames) { "Too many frames" }
                            state = DATA_LENGTH
                        }
                    }
                    else -> {
                        val count = minOf(end - at, data.size - dataAt)
                        b.copyInto(data, dataAt, at, at + count)
                        dataAt += count; at += count
                        if (dataAt == data.size) complete()
                    }
                }
            }
        }

        private fun complete() {
            val finished = data
            data = ByteArray(0)
            frames++
            try { onFrame(current, finished) } finally { finished.fill(0) }
            state = NAME_LENGTH
        }

        /** Throws unless the stream ended exactly between two frames. */
        fun finish() {
            require(state == NAME_LENGTH && numberAt == 0) { "The data stops inside a frame" }
        }

        override fun close() { data.fill(0) }

        private companion object {
            const val NAME_LENGTH = 0
            const val NAME = 1
            const val DATA_LENGTH = 2
            const val DATA = 3
        }
    }
}
