package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** The upload format (ADR-011 D6): ADTS framing, the in memory encode, and its limits. The platform codec itself is not in the JVM: a stand in is used. */
class MeetingAudioEncoderTest {
    /** One 120 byte frame for every 2,048 bytes of audio (1,024 samples), like a real AAC encoder's rhythm; the rest comes out at [finish]. */
    internal class FakeCodec(val frameBytes: Int = 120, val failAfter: Int = Int.MAX_VALUE) : AacCodec {
        var pending = 0; var written = 0; var released = false
        override fun write(pcm: ByteArray, offset: Int, length: Int, onFrame: (ByteArray) -> Unit) {
            require(length % 2 == 0) { "the codec takes whole 16 bit samples" }
            written += length
            if (written > failAfter) throw IOException("codec broke")
            pending += length
            while (pending >= 2048) { pending -= 2048; onFrame(ByteArray(frameBytes) { 7 }) }
        }
        override fun finish(onFrame: (ByteArray) -> Unit) { if (pending > 0) onFrame(ByteArray(frameBytes) { 7 }); pending = 0 }
        override fun release() { released = true }
    }

    private fun audio(seconds: Int) = MeetingAudio(seconds * 1000L) { out -> fixturePcm(seconds) { 0 }.copyTo(out) }
    private fun encode(seconds: Int, codec: FakeCodec = FakeCodec(), max: Long = MeetingAudioEncoder.MAX_BYTES) =
        MeetingAudioEncoder { codec }.encode(audio(seconds), max)

    @Test fun `a frame header is seven bytes that spell AAC LC at 16 kHz mono and carry the length`() {
        val h = Adts.header(120)!!
        assertEquals(7, h.size)
        assertEquals(0xFF, h[0].toInt() and 0xFF); assertEquals(0xF1, h[1].toInt() and 0xFF)
        assertEquals(0x60, h[2].toInt() and 0xFF)            // profile 1 (LC), rate index 8, channel high bit 0
        assertEquals(127, ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) shr 5))
        // The longest frame the 13 bit field can hold, and one byte more.
        assertNotNull(Adts.header(0x1FFF - 7)); assertNull(Adts.header(0x1FFF - 6)); assertNull(Adts.header(-1))
    }

    @Test fun `a clean stream is valid and says how much audio it holds`() {
        val done = encode(10) as MeetingAudioEncoder.Result.Done
        val info = Adts.inspect(done.bytes, done.size)!!
        assertEquals((10_000 * 32 + 2047) / 2048, info.frames)       // 156 full frames and the tail, which comes out at finish
        assertEquals(info.frames * 1024 * 1000L / 16_000, info.audioMs); assertEquals(info.audioMs, done.audioMs)
        assertEquals(info.frames * 127, done.size)
    }

    @Test fun `every kind of damage is refused by the check`() {
        val good = (encode(2) as MeetingAudioEncoder.Result.Done).let { it.bytes.copyOf(it.size) }
        assertNotNull(Adts.inspect(good))
        assertNull("empty", Adts.inspect(ByteArray(0)))
        assertNull("cut mid frame", Adts.inspect(good.copyOf(good.size - 1)))
        assertNull("cut inside a header", Adts.inspect(good.copyOf(good.size - 120 - 3)))
        fun broken(i: Int, v: Int) = good.copyOf().also { it[i] = v.toByte() }
        assertNull("sync", Adts.inspect(broken(0, 0x00)))
        assertNull("sync second byte", Adts.inspect(broken(1, 0x00)))
        assertNull("layer", Adts.inspect(broken(1, 0xF3)))
        assertNull("has a CRC", Adts.inspect(broken(1, 0xF0)))
        assertNull("profile", Adts.inspect(broken(2, 0x20)))             // profile bits cleared, rate index kept
        assertNull("rate", Adts.inspect(broken(2, 0x40 or (4 shl 2))))
        assertNull("channels", Adts.inspect(broken(3, 0x80 or 0)))       // stereo
        assertNull("a second frame with a bad sync", Adts.inspect(good.copyOf().also { it[127] = 0 }))
        // A frame that claims more bytes than there are.
        val long = Adts.header(5000)!! + ByteArray(100)
        assertNull(Adts.inspect(long))
        // A frame that is only a header.
        assertNull(Adts.inspect(Adts.header(0)!!))
    }

    @Test fun `the stream stops at the byte limit and says too big`() {
        val one = (encode(10) as MeetingAudioEncoder.Result.Done).size
        assertTrue(encode(10, max = one.toLong()) is MeetingAudioEncoder.Result.Done)
        assertTrue(encode(10, max = one - 1L) is MeetingAudioEncoder.Result.TooBig)
    }

    @Test fun `a codec that cannot start or breaks mid stream is a failed encode and is always released`() {
        assertTrue(MeetingAudioEncoder { error("no encoder on this phone") }.encode(audio(5)) is MeetingAudioEncoder.Result.Failed)
        val broken = FakeCodec(failAfter = 10_000)
        assertTrue(encode(10, broken) is MeetingAudioEncoder.Result.Failed); assertTrue(broken.released)
        val fine = FakeCodec(); encode(3, fine); assertTrue(fine.released)
        val over = FakeCodec(); encode(10, over, max = 500); assertTrue(over.released)
    }

    @Test fun `audio with no frames is not a stream`() {
        val silentLess = MeetingAudio(0) { }
        assertTrue(MeetingAudioEncoder { FakeCodec() }.encode(silentLess) is MeetingAudioEncoder.Result.Failed)
    }

    @Test fun `the WAV rule is only a documented number`() {
        assertEquals(2_968_748L, MeetingAudioEncoder.WAV_MAX_MS)
        assertTrue(44 + MeetingAudioEncoder.WAV_MAX_MS * 32 <= MeetingAudioEncoder.MAX_BYTES)
        assertTrue(44 + (MeetingAudioEncoder.WAV_MAX_MS + 1) * 32 > MeetingAudioEncoder.MAX_BYTES)
    }

    // ---- audit fixes ----

    @Test fun `the buffer is sized from the frame count so a long stream is never copied or regrown`() {
        // Real frames of 384 bytes (48 kbps) plus the 7 byte header: an estimate that leaves the header out runs short and regrows.
        val done = encode(600, FakeCodec(frameBytes = 384)) as MeetingAudioEncoder.Result.Done
        assertEquals("the first buffer was enough", 0, done.grows)
        assertEquals(Adts.inspect(done.bytes, done.size)!!.frames * 391, done.size)
        assertTrue("no second copy hidden in a trimmed array", done.bytes.size < done.size * 1.06 + 70_000)
        assertNotNull(Adts.inspect(done.bytes, done.size))
    }

    @Test fun `a stream that outgrows the estimate still works and stays under the limit`() {
        val done = encode(100, FakeCodec(frameBytes = 900)) as MeetingAudioEncoder.Result.Done
        assertTrue(done.grows > 0)
        assertEquals(Adts.inspect(done.bytes, done.size)!!.frames * 907, done.size)
        assertTrue(done.bytes.size <= MeetingAudioEncoder.MAX_BYTES)
    }

    @Test fun `the upload cap is what a 4 hour AAC meeting needs and no more`() {
        assertEquals(95_000_000L, MeetingAudioEncoder.MAX_BYTES)
        val frames = 4L * 3600 * 16_000 / Adts.SAMPLES_PER_FRAME + 1
        val need = 4L * 3600 * MeetingAudioEncoder.BIT_RATE / 8 + frames * Adts.HEADER_BYTES
        assertTrue("a 4 hour meeting fits: $need", need <= MeetingAudioEncoder.MAX_BYTES)
        assertTrue("with no 200 MB of room to fill", MeetingAudioEncoder.MAX_BYTES < 100_000_000L)
    }

    @Test fun `audio written in odd sized pieces reaches the codec as whole samples and loses nothing`() {
        val codec = FakeCodec()
        val odd = MeetingAudio(10_000) { out -> out.write(ByteArray(3)); out.write(ByteArray(5)); out.write(ByteArray(1)); out.write(ByteArray(2051)); out.write(ByteArray(0)); repeat(100) { out.write(ByteArray(1001)) } }
        val result = MeetingAudioEncoder { codec }.encode(odd)
        assertTrue(result is MeetingAudioEncoder.Result.Done)
        val total = 3 + 5 + 1 + 2051 + 100 * 1001
        assertEquals("every whole sample, only a last odd byte waits", total / 2 * 2, codec.written)
    }

    @Test fun `encoding asks once per segment whether to go on, and a stop ends it and frees the codec`() {
        val codec = FakeCodec(); var asked = 0; var fed = 0
        val segments = MeetingAudio(30_000) { out -> repeat(10) { fed++; out.write(ByteArray(4096)) } }
        try {
            MeetingAudioEncoder { codec }.encode(segments) { if (++asked > 3) throw java.util.concurrent.CancellationException("stop") }
            fail("must stop")
        } catch (_: java.util.concurrent.CancellationException) {}
        assertEquals(4, asked); assertEquals("the rest of the meeting was not read", 4, fed); assertTrue(codec.released)
    }
}
