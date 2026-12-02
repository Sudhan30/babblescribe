package dev.sudharsana.babbleflow

import java.io.OutputStream

/**
 * A recording's audio as 16 kHz, 16 bit, little endian, mono PCM, one stored segment at a time (ADR-011 section 3, [MeetingAudio]). Nothing here holds
 * the whole meeting or writes a plaintext copy anywhere: each segment is decrypted, converted, handed on and wiped.
 */
internal object MeetingPcm {
    const val RATE = 16_000
    const val BYTES_PER_MS = 32

    /** The meeting's length in milliseconds at its own sample rate: what [MeetingAudio.totalMs] promises the engine. */
    fun totalMs(record: VoiceRecording): Long = record.frames * 1000 / record.sampleRate

    /** The recording as an audio object an engine can read once per attempt. [segments] gives the stored segments in order (decrypted on demand). */
    fun audio(record: VoiceRecording, segments: () -> Sequence<ByteArray>): MeetingAudio {
        val ms = totalMs(record)
        return MeetingAudio(ms) { out -> stream(record.sampleRate, segments(), out) }
    }

    /** Writes every segment, converted to 16 kHz, to [out], and wipes each one after use. */
    fun stream(sourceRate: Int, segments: Sequence<ByteArray>, out: OutputStream) {
        for (segment in segments) {
            val converted = if (sourceRate == RATE) segment else resamplePcm(segment, sourceRate, RATE)
            try { out.write(converted) } finally { converted.fill(0); if (converted !== segment) segment.fill(0) }
        }
    }

    /**
     * Reads ranges of the meeting's 16 kHz audio in time order with one rolling buffer, so cutting thousands of turn chunks decrypts each stored
     * segment about once instead of once per chunk. Ranges must come with non decreasing starts; a range that starts earlier than the buffer
     * (it should not happen) starts the read again from the beginning, correct but slow. Bytes before a range's start are dropped and wiped.
     */
    class Cursor(private val sourceRate: Int, private val segments: () -> Sequence<ByteArray>) {
        private var iterator: Iterator<ByteArray> = segments().iterator()
        private var buffer = ByteArray(0)
        /** Byte offset (16 kHz) of the first byte of [buffer] within the meeting. */
        private var base = 0L
        private var finished = false

        /** The audio between [startMs] and [endMs] (clamped to the meeting), or an empty array when the range holds nothing. */
        fun read(startMs: Long, endMs: Long): ByteArray {
            val from = (startMs.coerceAtLeast(0) * BYTES_PER_MS) and 1L.inv()
            val to = (endMs.coerceAtLeast(startMs.coerceAtLeast(0)) * BYTES_PER_MS) and 1L.inv()
            if (from < base) restart()
            // Drop what is behind the range.
            if (from > base) {
                val drop = minOf(from - base, buffer.size.toLong()).toInt()
                if (drop > 0) { val old = buffer; buffer = old.copyOfRange(drop, old.size); old.fill(0); base += drop }
            }
            while (!finished && base + buffer.size < to) {
                if (!iterator.hasNext()) { finished = true; break }
                val segment = iterator.next()
                val converted = if (sourceRate == RATE) segment else resamplePcm(segment, sourceRate, RATE)
                if (from >= base + buffer.size + converted.size) {
                    // The whole segment is before the range: skip it without keeping it.
                    base += buffer.size + converted.size.toLong(); buffer.fill(0); buffer = ByteArray(0)
                } else { val old = buffer; buffer = old + converted; old.fill(0) }
                converted.fill(0); if (converted !== segment) segment.fill(0)
            }
            val lo = (from - base).coerceAtLeast(0).toInt().coerceAtMost(buffer.size)
            val hi = (to - base).coerceAtLeast(0).toInt().coerceAtMost(buffer.size)
            return if (hi > lo) buffer.copyOfRange(lo, hi) else ByteArray(0)
        }

        private fun restart() {
            buffer.fill(0); buffer = ByteArray(0); base = 0; finished = false; iterator = segments().iterator()
        }

        fun close() { buffer.fill(0); buffer = ByteArray(0) }
    }
}
