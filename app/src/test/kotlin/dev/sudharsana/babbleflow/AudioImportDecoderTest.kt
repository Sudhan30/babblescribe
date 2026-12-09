package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The decoder's own logic (track choice, refusals, downmix, resampling, the 40 minute cut, the stall clock, failure handling) runs against a scripted
 * stand in for the platform's extractor and codec. Robolectric has no real codecs, so the codecs themselves are exercised only in the device gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioImportDecoderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val dir = File(context.cacheDir, "decoder-test-${UUID.randomUUID()}")
    @After fun cleanUp() { dir.deleteRecursively() }

    // ---- scripted platform ---------------------------------------------------------------------------------------------------------------------

    private class Script(
        val tracks: List<TrackInfo>,
        /** Each entry is one decoded buffer the codec returns, in order. */
        val outputs: List<ByteArray> = emptyList(),
        val formatFirst: CodecOutput.Format? = null,
        /** Fake milliseconds that pass on every dequeueOutput call. */
        val tickMs: Long = 0,
        /** Outputs only start after this many fake milliseconds of silence. */
        val silentFirstMs: Long = 0,
        val openFails: Boolean = false, val codecFails: Boolean = false, val readFails: Boolean = false,
        /** Output buffers that carry their own end flag after the last one. */
        val endFlagged: Boolean = true,
        /** Empty polls the codec answers between two outputs. */
        val gapPolls: Int = 0,
    ) {
        var now = 0L
        var selected = -1
        var codecCreated = false
        var extractorClosed = false
        var codecClosed = false
        var readSamples = 0
        var dequeues = 0
        val media = MediaPorts { _ ->
            if (openFails) throw IOException("bad file")
            object : ExtractorPort {
                override val trackCount get() = tracks.size
                override fun track(index: Int) = tracks[index]
                override fun select(index: Int) { selected = index }
                override fun readSample(buffer: ByteBuffer): Int { if (readFails) throw IllegalStateException("boom"); return if (readSamples++ < maxOf(1, outputs.size)) 10 else -1 }
                override val sampleTimeUs get() = readSamples * 1000L
                override fun advance() = true
                override fun createCodec(index: Int): CodecPort {
                    if (codecFails) throw IOException("no decoder")
                    codecCreated = true
                    return object : CodecPort {
                        private var gap = 0
                        private var next = 0; private var formatSent = formatFirst == null; private var inputEnded = false
                        override fun dequeueInput(timeoutUs: Long) = 0
                        override fun inputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(64)
                        override fun queueInput(index: Int, size: Int, presentationUs: Long, end: Boolean) { if (end) inputEnded = true }
                        override fun dequeueOutput(timeoutUs: Long): CodecOutput {
                            now += tickMs
                            if (++dequeues > 100_000) throw AssertionError("the decode loop never ended")
                            if (!formatSent) { formatSent = true; return formatFirst!! }
                            if (now < silentFirstMs) return CodecOutput.Again
                            if (next < outputs.size && gap < gapPolls) { gap++; return CodecOutput.Again }
                            if (next < outputs.size) { gap = 0; val out = outputs[next++]; return CodecOutput.Data(out, endFlagged && next == outputs.size) }
                            return if (outputs.isEmpty() && inputEnded || !endFlagged && inputEnded) CodecOutput.Data(ByteArray(0), true) else CodecOutput.Again
                        }
                        override fun close() { codecClosed = true }
                    }
                }
                override fun close() { extractorClosed = true }
            }
        }
    }

    private class Sink : PcmSink {
        val bytes = ByteArrayOutputStream()
        override fun write(pcm: ByteArray, length: Int) { bytes.write(pcm, 0, length) }
        val samples get() = bytes.size() / 2
        fun short(i: Int) = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).getShort(i * 2).toInt()
    }

    private fun audio(rate: Int = 16000, channels: Int = 1, mime: String = "audio/mp4a-latm") = TrackInfo(mime, rate, channels)
    private fun video() = TrackInfo("video/avc", 0, 0)
    private fun pcm16(vararg samples: Int): ByteArray = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> samples.forEach { b.putShort(it.toShort()) } }.array()
    private fun tone(frames: Int, channels: Int = 1, value: Int = 1000) = ByteArray(frames * channels * 2).also { b -> ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).let { v -> repeat(frames * channels) { v.putShort(value.toShort()) } } }
    private val staged = object : StagedSource { override val size = 0L; override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) = -1; override fun close() {} }
    private fun run(script: Script, sink: PcmSink = Sink(), limits: DecodeLimits = DecodeLimits(now = { script.now })) = MediaAudioImportDecoder(script.media).decode(staged, sink, limits)
    private fun ms(r: DecodeResult) = (r as DecodeResult.Ok).durationMs

    // ---- track choice and refusals -------------------------------------------------------------------------------------------------------------

    @Test fun `only the first audio track is decoded`() {
        val s = Script(listOf(TrackInfo("text/plain", 0, 0), audio(), audio(mime = "audio/opus")), listOf(tone(16000)))
        val r = run(s)
        assertEquals(1000L, ms(r)); assertEquals("the first audio track, index 1", 1, s.selected)
    }

    @Test fun `a file with any video track is refused before a codec is made`() {
        for (tracks in listOf(listOf(video(), audio()), listOf(audio(), video()), listOf(video()))) {
            val s = Script(tracks, listOf(tone(16000))); val sink = Sink()
            assertSame(DecodeResult.HasVideo, run(s, sink))
            assertFalse("no codec", s.codecCreated); assertEquals("nothing written", 0, sink.samples); assertTrue(s.extractorClosed)
        }
    }

    @Test fun `no audio track, no track at all, or a track that decodes to nothing is no audio`() {
        assertSame(DecodeResult.NoAudio, run(Script(listOf(TrackInfo("text/plain", 0, 0)))))
        assertSame(DecodeResult.NoAudio, run(Script(emptyList())))
        assertSame(DecodeResult.NoAudio, run(Script(listOf(TrackInfo(null, 0, 0)))))
        assertSame("decodes to nothing", DecodeResult.NoAudio, run(Script(listOf(audio()), emptyList())))
    }

    // ---- conversion ----------------------------------------------------------------------------------------------------------------------------

    @Test fun `stereo is mixed down to mono by averaging`() {
        val sink = Sink()
        val stereo = pcm16(1000, 3000, -500, 500, 20000, 20000)
        assertEquals(0L, ms(run(Script(listOf(audio(16000, 2)), listOf(stereo)), sink)))
        assertEquals(3, sink.samples)
        assertEquals(2000, sink.short(0)); assertEquals(0, sink.short(1)); assertEquals(20000, sink.short(2))
    }

    @Test fun `audio already at 16 kHz mono goes through untouched`() {
        val sink = Sink(); val data = pcm16(1, -2, 300, -400, 32767, -32768)
        run(Script(listOf(audio()), listOf(data)), sink)
        assertArrayEquals(data, sink.bytes.toByteArray())
    }

    @Test fun `other rates come out at 16 kHz`() {
        for ((rate, channels) in listOf(48000 to 2, 44100 to 2, 8000 to 1, 24000 to 1, 22050 to 1)) {
            val sink = Sink()
            val r = run(Script(listOf(audio(rate, channels)), List(10) { tone(rate / 10, channels, 8000) }), sink)
            assertTrue("rate $rate: ${sink.samples}", kotlin.math.abs(sink.samples - 16000) <= 1)
            assertTrue("rate $rate duration ${ms(r)}", ms(r) in 999L..1000L)
            assertTrue("rate $rate keeps the level", kotlin.math.abs(sink.short(8000) - 8000) < 400)
        }
    }

    @Test fun `float output is converted and a split sample is carried over`() {
        val floats = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-0.5f).putFloat(2f).putFloat(0f).array()
        val sink = Sink()
        run(Script(listOf(audio(16000, 1)), listOf(floats.copyOfRange(0, 6), floats.copyOfRange(6, 16)), formatFirst = CodecOutput.Format(16000, 1, true)), sink)
        assertEquals(4, sink.samples)
        assertEquals(16383, sink.short(0)); assertEquals(-16383, sink.short(1)); assertEquals("clamped", 32767, sink.short(2)); assertEquals(0, sink.short(3))
    }

    @Test fun `a format change mid stream keeps every sample and the new rate`() {
        val sink = Sink()
        val s = Script(listOf(audio(48000, 1)), listOf(tone(48000, 1)), formatFirst = CodecOutput.Format(48000, 1, false))
        run(s, sink)
        assertTrue(kotlin.math.abs(sink.samples - 16000) <= 1)
    }

    @Test fun `the streaming resampler gives exactly what resamplePcm gives for the whole input`() {
        val rnd = java.util.Random(5)
        for (rate in listOf(48000, 44100, 8000, 22050, 11025, 96000)) {
            val input = ShortArray(rate / 2 + 37) { (rnd.nextInt(60000) - 30000).toShort() }
            val whole = ByteBuffer.allocate(input.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> input.forEach { b.putShort(it) } }.array()
            val expected = resamplePcm(whole, rate, 16000)
            val out = ByteArrayOutputStream(); val r = StreamingResampler(rate, 16000)
            val emit = { s: ShortArray, n: Int -> for (i in 0 until n) { out.write(s[i].toInt() and 255); out.write((s[i].toInt() shr 8) and 255) }; true }
            var at = 0; var step = 1
            while (at < input.size) { val n = minOf(step, input.size - at); r.push(input.copyOfRange(at, at + n), n, emit); at += n; step = step * 3 % 977 + 1 }
            r.finish(emit)
            assertArrayEquals("rate $rate", expected, out.toByteArray())
        }
    }

    // ---- the 40 minute limit -------------------------------------------------------------------------------------------------------------------

    @Test fun `the default limits are 40 minutes of decoded audio and a 10 second stall`() {
        assertEquals(40L * 60 * 1000, DecodeLimits.MAX_DECODED_MS); assertEquals(10_000L, DecodeLimits.STALL_MS)
        assertEquals(DecodeLimits.MAX_DECODED_MS, DecodeLimits().maxDecodedMs); assertEquals(DecodeLimits.STALL_MS, DecodeLimits().stallMs)
    }

    @Test fun `decoding stops at the limit, writes exactly that much, and says it was cut`() {
        val sink = Sink()
        val s = Script(listOf(audio()), List(30) { tone(16000) })   // 30 s on offer
        val r = run(s, sink, DecodeLimits(maxDecodedMs = 10_000, now = { s.now }))
        assertEquals(10_000L, ms(r)); assertTrue((r as DecodeResult.Ok).cutAt40)
        assertEquals("exactly 10 s of 16 kHz samples", 160_000, sink.samples)
    }

    @Test fun `audio that ends exactly at the limit is not cut`() {
        val sink = Sink()
        val s = Script(listOf(audio()), List(10) { tone(16000) })
        val r = run(s, sink, DecodeLimits(maxDecodedMs = 10_000, now = { s.now })) as DecodeResult.Ok
        assertEquals(10_000L, r.durationMs); assertFalse(r.cutAt40); assertEquals(160_000, sink.samples)
        val shorter = run(Script(listOf(audio()), listOf(tone(16000))), Sink()) as DecodeResult.Ok
        assertFalse(shorter.cutAt40)
    }

    @Test fun `the limit counts decoded samples after resampling, whatever the file claims`() {
        // 44.1 kHz stereo: 30 s decoded, cut at 5 s of 16 kHz output.
        val sink = Sink()
        val s = Script(listOf(audio(44100, 2)), List(30) { tone(44100, 2) })
        val r = run(s, sink, DecodeLimits(maxDecodedMs = 5_000, now = { s.now })) as DecodeResult.Ok
        assertTrue(r.cutAt40); assertEquals(80_000, sink.samples); assertEquals(5_000L, r.durationMs)
    }

    // ---- the stall clock -----------------------------------------------------------------------------------------------------------------------

    @Test fun `a decoder that gives nothing for 10 seconds is stopped`() {
        val never = Script(listOf(audio()), listOf(tone(16000)), tickMs = 1000, silentFirstMs = Long.MAX_VALUE)
        assertSame(DecodeResult.Stalled, run(never))
        assertTrue("it stopped soon after 10 s, not much later", never.now in 10_000L..12_000L)
    }

    @Test fun `progress resets the stall clock, and a silent start shorter than the limit is fine`() {
        val late = Script(listOf(audio()), listOf(tone(16000)), tickMs = 1000, silentFirstMs = 9_000)
        assertEquals(1000L, ms(run(late)))
        val tooLate = Script(listOf(audio()), listOf(tone(16000)), tickMs = 1000, silentFirstMs = 12_000)
        assertSame(DecodeResult.Stalled, run(tooLate))
    }

    @Test fun `a long run with short gaps is never a stall, however long it takes in all`() {
        // Six empty polls (6 s) between outputs, ten outputs: about a minute in all, but never 10 s without output.
        val s = Script(listOf(audio()), List(10) { tone(1600) }, tickMs = 1000, gapPolls = 6)
        val r = run(s)
        assertEquals(1000L, ms(r)); assertTrue("it really took over a minute: ${s.now}", s.now > 60_000)
    }

    @Test fun `a stall of any length with a custom limit is honoured`() {
        val s = Script(listOf(audio()), listOf(tone(16000)), tickMs = 1000, silentFirstMs = Long.MAX_VALUE)
        assertSame(DecodeResult.Stalled, run(s, Sink(), DecodeLimits(stallMs = 3_000, now = { s.now })))
        assertTrue(s.now in 3_000L..5_000L)
    }

    // ---- failures ------------------------------------------------------------------------------------------------------------------------------

    @Test fun `any trouble is a failure and everything opened is closed`() {
        val cases = listOf(
            Script(listOf(audio()), listOf(tone(100)), openFails = true),
            Script(listOf(audio()), listOf(tone(100)), codecFails = true),
            Script(listOf(audio()), listOf(tone(100)), readFails = true),
            Script(listOf(audio(0, 1)), listOf(tone(100))),          // no sample rate
            Script(listOf(audio(16000, 0)), listOf(tone(100))),      // no channels
            Script(listOf(audio(16000, 99)), listOf(tone(100))),     // too many channels
            Script(listOf(audio(100, 1)), listOf(tone(100))),        // absurd rate
            Script(listOf(audio(16000, 1)), listOf(tone(100)), formatFirst = CodecOutput.Format(0, 2, false)),
        )
        for ((i, s) in cases.withIndex()) {
            assertSame("case $i", DecodeResult.Failed, run(s))
            if (!s.openFails) assertTrue("case $i closes the extractor", s.extractorClosed)
            if (s.codecCreated) assertTrue("case $i closes the codec", s.codecClosed)
        }
    }

    @Test fun `a sink that fails ends the decode as failed`() {
        val failing = PcmSink { _, _ -> throw IOException("reader went away") }
        assertSame(DecodeResult.Failed, run(Script(listOf(audio()), listOf(tone(16000))), failing))
    }

    @Test fun `a cancel request stops the decode`() {
        val s = Script(listOf(audio()), List(10) { tone(16000) })
        assertSame(DecodeResult.Failed, run(s, Sink(), DecodeLimits(cancelled = { true }, now = { s.now })))
        assertTrue(s.codecClosed && s.extractorClosed)
    }

    @Test fun `the decoder takes no path and writes no file`() {
        awaitStartupStamp(context) // the application's startup sweeps also add and remove files; count after they finish
        val before = context.filesDir.walkTopDown().count() + context.cacheDir.walkTopDown().count()
        run(Script(listOf(audio()), listOf(tone(16000))))
        assertEquals(before, context.filesDir.walkTopDown().count() + context.cacheDir.walkTopDown().count())
    }

    // ---- fixtures: real container bytes, through the encrypted staging, into the decoder -------------------------------------------------------

    private fun fixture(name: String): ByteArray = checkNotNull(javaClass.classLoader!!.getResourceAsStream("import-fixtures/$name")) { "missing fixture $name" }.use { it.readBytes() }
    private fun sniff(b: ByteArray): List<TrackInfo> {
        fun ascii(from: Int, n: Int) = if (from + n <= b.size) String(b, from, n, Charsets.ISO_8859_1) else ""
        val text = String(b, Charsets.ISO_8859_1)
        return when {
            ascii(0, 4) == "OggS" -> if (text.contains("OpusHead")) listOf(audio(48000, 1, "audio/opus")) else emptyList()
            ascii(4, 4) == "ftyp" -> Regex("hdlr").findAll(text).map { m -> ascii(m.range.first + 12, 4) }.mapNotNull {
                when (it) { "vide" -> video(); "soun" -> audio(16000, 1, "audio/mp4a-latm"); else -> null }
            }.toList()
            ascii(0, 5) == "#!AMR" -> listOf(audio(8000, 1, "audio/3gpp"))
            ascii(0, 3) == "ID3" || (b[0].toInt() and 255) == 0xFF -> listOf(audio(16000, 1, "audio/mpeg"))
            else -> emptyList()
        }
    }

    /** The scripted platform, but built from the file: the tracks come from the container bytes, which are read through the staged source in 1 KiB steps, and every 1 KiB read yields 0.2 s of audio. */
    private fun decodeFixture(name: String): Pair<DecodeResult, Sink> {
        val bytes = fixture(name)
        val key = KeyGenerator.getInstance("AES").generateKey(); val mac = KeyGenerator.getInstance("HmacSHA256").generateKey()
        val staging = ImportStaging(dir, AesHistoryCipher { key }, { mac }, { Long.MAX_VALUE / 2 })
        val id = "fx-${UUID.randomUUID()}"
        check(staging.write(id, ByteArrayInputStream(bytes)) is StageResult.Staged)
        val sink = Sink()
        val result = staging.open(id).use { source ->
            val media = MediaPorts { src ->
                val head = ByteArray(minOf(src.size, 1_000_000L).toInt()).also { src.readAt(0, it, 0, it.size) }
                object : ExtractorPort {
                    val tracks = sniff(head); var at = 0L
                    override val trackCount get() = tracks.size
                    override fun track(index: Int) = tracks[index]
                    override fun select(index: Int) {}
                    override fun readSample(buffer: ByteBuffer): Int { val n = src.readAt(at, ByteArray(1024), 0, 1024); return if (n <= 0) -1 else { at += n; n } }
                    override val sampleTimeUs get() = at
                    override fun advance() = true
                    override fun createCodec(index: Int) = object : CodecPort {
                        private var pending = 0; private var ended = false
                        override fun dequeueInput(timeoutUs: Long) = 0
                        override fun inputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(1024)
                        override fun queueInput(index: Int, size: Int, presentationUs: Long, end: Boolean) { if (end) ended = true else pending++ }
                        override fun dequeueOutput(timeoutUs: Long): CodecOutput = when {
                            pending > 0 -> { pending--; CodecOutput.Data(tone(3200), false) }
                            ended -> CodecOutput.Data(ByteArray(0), true)
                            else -> CodecOutput.Again
                        }
                        override fun close() {}
                    }
                    override fun close() {}
                }
            }
            MediaAudioImportDecoder(media).decode(source, sink)
        }
        staging.delete(id)
        return result to sink
    }

    @Test fun `fixtures are small and each one is the container it is named for`() {
        for (name in listOf("opus.ogg", "aac.m4a", "tone.mp3", "silence.amr", "video.mp4", "truncated-opus.ogg", "truncated-tone.mp3", "lies-about-length.ogg"))
            assertTrue("$name is under 50 KB", fixture(name).size < 50_000)
        assertEquals("OggS", String(fixture("opus.ogg"), 0, 4)); assertTrue(String(fixture("opus.ogg"), Charsets.ISO_8859_1).contains("OpusHead"))
        assertEquals("ftyp", String(fixture("aac.m4a"), 4, 4)); assertEquals("ftyp", String(fixture("video.mp4"), 4, 4))
        assertEquals("#!AMR\n", String(fixture("silence.amr"), 0, 6))
        assertEquals(listOf("audio/mpeg"), sniff(fixture("tone.mp3")).map { it.mime })
        assertEquals(listOf("audio/mp4a-latm"), sniff(fixture("aac.m4a")).map { it.mime })
        assertEquals(setOf("video/avc", "audio/mp4a-latm"), sniff(fixture("video.mp4")).map { it.mime }.toSet())
    }

    @Test fun `the truncated fixtures are prefixes of the whole files, and the lying one claims ten hours`() {
        assertTrue(fixture("truncated-opus.ogg").size < fixture("opus.ogg").size)
        assertArrayEquals(fixture("truncated-opus.ogg"), fixture("opus.ogg").copyOf(fixture("truncated-opus.ogg").size))
        assertArrayEquals(fixture("truncated-tone.mp3"), fixture("tone.mp3").copyOf(fixture("truncated-tone.mp3").size))
        val lie = fixture("lies-about-length.ogg"); val honest = fixture("opus.ogg")
        assertEquals(honest.size, lie.size)
        val last = String(lie, Charsets.ISO_8859_1).lastIndexOf("OggS")
        val granule = ByteBuffer.wrap(lie, last + 6, 8).order(ByteOrder.LITTLE_ENDIAN).long
        assertEquals("the last page claims 10 hours at 48 kHz", 48000L * 3600 * 10, granule)
    }

    @Test fun `each audio fixture decodes through encrypted staging`() {
        for (name in listOf("opus.ogg", "aac.m4a", "tone.mp3", "silence.amr", "truncated-opus.ogg", "truncated-tone.mp3", "lies-about-length.ogg")) {
            val (result, sink) = decodeFixture(name)
            assertTrue("$name: $result", result is DecodeResult.Ok)
            assertTrue("$name wrote audio", sink.samples > 0)
            assertEquals("$name duration matches what was written", sink.samples * 1000L / 16000, (result as DecodeResult.Ok).durationMs)
        }
    }

    @Test fun `a file that claims ten hours is measured by what decodes, and a truncated one is shorter`() {
        val lie = decodeFixture("lies-about-length.ogg").first as DecodeResult.Ok
        val honest = decodeFixture("opus.ogg").first as DecodeResult.Ok
        assertEquals("the lie changes nothing", honest.durationMs, lie.durationMs); assertFalse(lie.cutAt40)
        assertTrue(lie.durationMs < 60_000)
        assertTrue((decodeFixture("truncated-opus.ogg").first as DecodeResult.Ok).durationMs < honest.durationMs)
        assertTrue((decodeFixture("truncated-tone.mp3").first as DecodeResult.Ok).durationMs < (decodeFixture("tone.mp3").first as DecodeResult.Ok).durationMs)
    }

    @Test fun `a video file is refused whatever its audio`() {
        val (result, sink) = decodeFixture("video.mp4")
        assertSame(DecodeResult.HasVideo, result); assertEquals(0, sink.samples)
    }
}
