package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The Whisper token cap workaround, with fake decodes: no native library. */
class WhisperCapTest {
    private val rate = WhisperCap.RATE
    private fun seconds(s: Double) = (s * rate).toInt()
    private fun audio(s: Double, amplitude: Float = 0.3f) = FloatArray(seconds(s)) { amplitude }
    private fun rec(text: String, tokens: List<String> = emptyList(), language: String? = null) =
        LocalTranscriber.Recognition(text, language, tokens, FloatArray(tokens.size), FloatArray(tokens.size))

    /** A fake decode that records the length of every call. [tokens] says how many tokens a decode of that many samples produced. */
    private class Fake(val tokens: (Int) -> Int, val text: (Int) -> String = { "t$it" }, val language: (Int) -> String? = { null }) {
        val sizes = mutableListOf<Int>(); val inputs = mutableListOf<FloatArray>()
        fun pass(a: FloatArray): WhisperCap.Pass {
            sizes += a.size; inputs += a
            return WhisperCap.Pass(text(a.size), tokens(a.size), language(a.size), LocalTranscriber.Recognition(text(a.size), language(a.size), listOf("tok"), floatArrayOf(0f), floatArrayOf(1f)))
        }
    }

    // ---- the formula ----------------------------------------------------------------------------------------------------------------
    @Test fun `the cap follows six tokens per second of 16 kHz audio, up to 224`() {
        assertEquals(0, WhisperCap.cap(0)); assertEquals(0, WhisperCap.cap(159))
        assertEquals(6, WhisperCap.cap(rate)); assertEquals(30, WhisperCap.cap(5 * rate))
        assertEquals(59, WhisperCap.cap(seconds(9.9))); assertEquals(174, WhisperCap.cap(29 * rate)); assertEquals(180, WhisperCap.cap(30 * rate))
        assertEquals(223, WhisperCap.cap(seconds(37.3))); assertEquals(224, WhisperCap.cap(40 * rate)); assertEquals(224, WhisperCap.cap(100 * rate))
    }

    @Test fun `a decode is a hit at the cap and at one token below it, not at two below`() {
        val n = 5 * rate                      // cap 30
        assertTrue(WhisperCap.hit(30, n)); assertTrue(WhisperCap.hit(29, n)); assertFalse(WhisperCap.hit(28, n))
        assertFalse(WhisperCap.hit(0, n))
    }

    @Test fun `padding is four times the length, at most 29 s, never shorter than the audio`() {
        assertEquals(20 * rate, WhisperCap.paddedLength(5 * rate)); assertEquals(29 * rate, WhisperCap.paddedLength(9 * rate))
        assertEquals(29 * rate, WhisperCap.paddedLength(29 * rate)); assertEquals(WhisperCap.WINDOW_SAMPLES, WhisperCap.paddedLength(WhisperCap.WINDOW_SAMPLES))
        assertEquals(4, WhisperCap.paddedLength(1))
        assertEquals(Int.MAX_VALUE.coerceAtMost(900 * rate), WhisperCap.paddedLength(900 * rate))
    }

    // ---- the driver -----------------------------------------------------------------------------------------------------------------
    @Test fun `a decode the cap did not stop is made once, with the original samples and its own times`() {
        val fake = Fake(tokens = { 3 })                      // English like: far below the cap
        val input = audio(8.0)
        val out = WhisperCap.decode(input, WhisperCap.Use.WINDOW_AND_CAP, native = fake::pass)
        assertEquals(1, fake.sizes.size); assertSame("the original samples, no padding", input, fake.inputs.single())
        assertEquals("t${input.size}", out.text); assertEquals(listOf("tok"), out.tokens)
    }

    @Test fun `a hit decodes again padded to min of 29 s and four times the length, and a retry that is free is taken`() {
        val short = Fake(tokens = { n -> if (n <= 5 * rate) WhisperCap.cap(n) else 10 })
        val out = WhisperCap.decode(audio(5.0), WhisperCap.Use.WINDOW_AND_CAP, native = short::pass)
        assertEquals(listOf(5 * rate, 20 * rate), short.sizes)
        assertEquals("the padded decode's text", "t${20 * rate}", out.text)
        assertTrue("padding is silence", short.inputs[1].drop(5 * rate).all { it == 0f })
        val long = Fake(tokens = { n -> if (n <= 9 * rate) WhisperCap.cap(n) else 10 })
        WhisperCap.decode(audio(9.0), WhisperCap.Use.WINDOW_AND_CAP, native = long::pass)
        assertEquals(listOf(9 * rate, 29 * rate), long.sizes)
    }

    @Test fun `no token times survive a retry, and none come from a padded or split decode`() {
        val fake = Fake(tokens = { n -> if (n <= 5 * rate) WhisperCap.cap(n) else 10 })
        val out = WhisperCap.decode(audio(5.0), WhisperCap.Use.WINDOW_AND_CAP, native = fake::pass)
        assertTrue(out.tokens.isEmpty()); assertEquals(0, out.startsSec.size); assertEquals(0, out.durationsSec.size)
    }

    private fun withGapAt47(): FloatArray {
        val a = audio(10.0)
        for (i in seconds(4.5) until seconds(4.9)) a[i] = 0f       // a 400 ms pause centred at 47%
        return a
    }

    @Test fun `a hit on the retry splits at the quietest window and joins the two texts`() {
        // Anything over 6 s is capped; the halves are not.
        val fake = Fake(tokens = { n -> if (n > 6 * rate) WhisperCap.cap(n) else 4 }, text = { n -> if (n < 5 * rate) "left" else if (n == 10 * rate) "whole" else "x" })
        val audioIn = withGapAt47()
        val out = WhisperCap.decode(audioIn, WhisperCap.Use.WINDOW_AND_CAP) { fake.pass(it) }
        assertEquals("first, padded, then the two halves", 4, fake.sizes.size)
        assertEquals(10 * rate, fake.sizes[0]); assertEquals(29 * rate, fake.sizes[1])
        val cut = fake.sizes[2]
        assertEquals("the halves cover the audio", audioIn.size, cut + fake.sizes[3])
        assertTrue("the cut $cut lands in the pause", cut in seconds(4.5)..seconds(4.9))
        assertTrue(cut.toDouble() / audioIn.size in 0.45..0.49)
        assertEquals("left x", out.text)
        assertTrue(out.tokens.isEmpty())
    }

    @Test fun `the cut is only looked for between 40 and 60 percent`() {
        val a = audio(10.0)
        for (i in seconds(1.0) until seconds(1.4)) a[i] = 0f       // a quieter place at 12%, outside the range
        val cut = WhisperCap.quietestCut(a)
        assertTrue(cut.toDouble() / a.size in 0.4..0.6)
        // With nothing quieter anywhere inside the range, the first window wins.
        assertEquals((a.size * 0.4).toInt() + 2400, cut)
    }

    @Test fun `splitting stops under 2 s`() {
        val always = Fake(tokens = { n -> WhisperCap.cap(n) })
        WhisperCap.decode(audio(1.9), WhisperCap.Use.WINDOW_AND_CAP, native = always::pass)
        assertEquals("first and padded only", 2, always.sizes.size)
        val twoSeconds = Fake(tokens = { n -> WhisperCap.cap(n) })
        WhisperCap.decode(audio(2.0), WhisperCap.Use.WINDOW_AND_CAP, native = twoSeconds::pass)
        assertEquals("first, padded, then two 1 s halves with a first and a padded each", 6, twoSeconds.sizes.size)
        assertEquals("the two halves are about 1 s", 2, twoSeconds.sizes.drop(2).count { it in seconds(0.8)..seconds(1.2) })
    }

    /**
     * Speech with a 400 ms pause at every sixteenth of its length. The pause that a split should pick at each level is the quietest in that piece's
     * middle fifth: silent for the first split, a little louder for each deeper level, so no deeper pause is mistaken for the one being looked for.
     */
    private fun withPausesEverySixteenth(s: Double): FloatArray = audio(s).also { a ->
        for (k in 1..15) {
            val level = when { k == 8 -> 0; k % 4 == 0 -> 1; k % 2 == 0 -> 2; else -> 3 }
            val c = a.size * k / 16
            for (i in c - seconds(0.2) until c + seconds(0.2)) a[i] = level * 0.01f
        }
    }

    @Test fun `splits after a capped retry stop at the depth limit`() {
        val a = withPausesEverySixteenth(28.0)
        val limited = Fake(tokens = { n -> WhisperCap.cap(n) })
        WhisperCap.decode(a, WhisperCap.Use.WINDOW_AND_CAP, maxDepth = 1, native = limited::pass)
        assertEquals("28 s: a first and a padded decode, then two halves with a first and a padded each, and no more", 2 + 2 * 2, limited.sizes.size)
        val full = Fake(tokens = { n -> WhisperCap.cap(n) })
        WhisperCap.decode(a, WhisperCap.Use.WINDOW_AND_CAP, native = full::pass)
        assertEquals("the default depth: 28 s, 14 s, 7 s, 3.5 s halves, each decoded twice, then 1.75 s halves that are under 2 s", 2 + 4 + 8 + 16 + 32, full.sizes.size)
        assertTrue("padding never went past 29 s", full.sizes.all { it <= 29 * rate })
    }

    // ---- the 29.5 s window of every Whisper model --------------------------------------------------------------------------------------
    private fun ramp(samples: Int) = FloatArray(samples) { 0.1f + (it % 977) / 1000f }

    @Test fun `the window is 29_5 s, and a piece that fits is decoded once and whole`() {
        assertEquals(472_000, WhisperCap.WINDOW_SAMPLES)
        for (n in listOf(seconds(29.4), WhisperCap.WINDOW_SAMPLES)) {
            val fake = Fake(tokens = { 3 }); val input = ramp(n)
            val out = WhisperCap.decode(input, WhisperCap.Use.WINDOW, native = fake::pass)
            assertEquals(1, fake.sizes.size); assertSame(input, fake.inputs.single()); assertEquals(listOf("tok"), out.tokens)
        }
    }

    @Test fun `a 30 s piece is already too long for Whisper and is split, in two parts that cover every sample once`() {
        // Sherpa keeps only 29.5 s of a Whisper decode: the recorder's 30 s chunks lost their last half second.
        val input = ramp(30 * rate)
        val fake = Fake(tokens = { 3 })
        val out = WhisperCap.decode(input, WhisperCap.Use.WINDOW, native = fake::pass)
        assertEquals(2, fake.sizes.size)
        assertEquals("together they are the whole piece, with no sample dropped and none twice", input.toList(), fake.inputs.flatMap { it.toList() })
        assertTrue(fake.sizes.all { it <= WhisperCap.WINDOW_SAMPLES })
        assertEquals("t${fake.sizes[0]} t${fake.sizes[1]}", out.text)
        assertTrue("a split has no times", out.tokens.isEmpty())
    }

    @Test fun `an English only Whisper piece of 31 s decodes as two parts that cover every sample, and a cap hit does not retry it`() {
        val input = ramp(31 * rate)
        val capped = Fake(tokens = { n -> WhisperCap.cap(n) })          // every decode looks capped, but English only Whisper has no cap retry
        WhisperCap.decode(input, WhisperCap.Use.WINDOW, native = capped::pass)
        assertEquals(2, capped.sizes.size); assertEquals(input.toList(), capped.inputs.flatMap { it.toList() })
        val cut = capped.sizes[0].toDouble() / input.size
        assertTrue("the cut is between 40% and 60%: $cut", cut in 0.4..0.6)
    }

    @Test fun `a very long piece is split until every decode fits, covering every sample once`() {
        val input = ramp(100 * rate)
        val fake = Fake(tokens = { 3 })
        WhisperCap.decode(input, WhisperCap.Use.WINDOW, native = fake::pass)
        assertTrue(fake.sizes.all { it <= WhisperCap.WINDOW_SAMPLES })
        assertEquals(input.toList(), fake.inputs.flatMap { it.toList() })
    }

    @Test fun `a multilingual Whisper piece over the window is split first, then each part gets the cap retry`() {
        val fake = Fake(tokens = { n -> if (n > 6 * rate) WhisperCap.cap(n) else 3 })
        WhisperCap.decode(audio(31.0).also { a -> for (i in seconds(14.4) until seconds(14.8)) a[i] = 0f }, WhisperCap.Use.WINDOW_AND_CAP, native = fake::pass)
        assertTrue("no decode got more than the window", fake.sizes.all { it <= WhisperCap.WINDOW_SAMPLES })
        assertTrue("the first decode is already a part, not the whole 31 s", fake.sizes[0] < 31 * rate)
    }

    @Test fun `a model without that window is decoded once and whole, however long`() {
        for (s in listOf(31.0, 100.0)) {
            val fake = Fake(tokens = { n -> WhisperCap.cap(n) }); val input = audio(s)
            val out = WhisperCap.decode(input, WhisperCap.Use.NONE, native = fake::pass)
            assertEquals(1, fake.sizes.size); assertSame(input, fake.inputs.single()); assertEquals(listOf("tok"), out.tokens)
        }
    }

    @Test fun `texts are joined by one space, trimmed, and an empty side leaves the other`() {
        assertEquals("a b", WhisperCap.join("a", "b")); assertEquals("a b", WhisperCap.join("  a \n", "\t b  "))
        assertEquals("b", WhisperCap.join("", "b")); assertEquals("a", WhisperCap.join("a", "  ")); assertEquals("", WhisperCap.join(" ", ""))
    }

    @Test fun `the language comes from the first part, and from the second only when the first has none`() {
        fun run(left: String?, right: String?): String? {
            var call = 0
            val fake = Fake(tokens = { n -> if (n > 6 * rate) WhisperCap.cap(n) else 4 }, language = { n -> if (n > 6 * rate) "zz" else if (call++ == 0) left else right })
            return WhisperCap.decode(audio(10.0), WhisperCap.Use.WINDOW_AND_CAP, native = fake::pass).language
        }
        assertEquals("ta", run("ta", "hi")); assertEquals("hi", run(null, "hi")); assertNull(run(null, null))
    }

    // ---- which models use it ----------------------------------------------------------------------------------------------------------
    @Test fun `the window is for every Whisper model, the cap retry only for multilingual Whisper, and nothing for the others`() {
        fun use(archive: String) = MODEL_CATALOG.single { it.archive == archive }.let { WhisperCap.use(it.architecture, it) }
        assertEquals(WhisperCap.Use.WINDOW_AND_CAP, use("sherpa-onnx-whisper-small")); assertEquals(WhisperCap.Use.WINDOW_AND_CAP, use("sherpa-onnx-whisper-turbo"))
        assertEquals(WhisperCap.Use.WINDOW, use("sherpa-onnx-whisper-base.en"))
        for (other in listOf("sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8", "sherpa-onnx-moonshine-tiny-en-int8", "sherpa-onnx-indicconformer-ta-int8"))
            assertEquals(other, WhisperCap.Use.NONE, use(other))
        assertEquals("a Whisper folder with no catalog entry still gets the window", WhisperCap.Use.WINDOW, WhisperCap.use(ModelArchitecture.WHISPER, null))
        fun uses(archive: String): Boolean = MODEL_CATALOG.single { it.archive == archive }.let { LocalTranscriber.multilingualWhisper(it.architecture, it) }
        assertTrue(uses("sherpa-onnx-whisper-base")); assertTrue(uses("sherpa-onnx-whisper-small")); assertTrue(uses("sherpa-onnx-whisper-turbo"))
        assertFalse(uses("sherpa-onnx-whisper-base.en")); assertFalse(uses("sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"))
        assertFalse(uses("sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8")); assertFalse(uses("sherpa-onnx-moonshine-tiny-en-int8"))
        assertFalse(uses("sherpa-onnx-indicconformer-ta-int8"))
        assertFalse("a Whisper folder with no catalog entry", LocalTranscriber.multilingualWhisper(ModelArchitecture.WHISPER, null))
        assertEquals(MODEL_CATALOG.filter { it.architecture == ModelArchitecture.WHISPER && it.languages.size > 1 }.size, MODEL_CATALOG.count { LocalTranscriber.multilingualWhisper(it.architecture, it) })
    }

    // ---- Omnilingual: the 30 s chunk limit ------------------------------------------------------------------------------------------
    @Test fun `Omnilingual needs the chunk limit and every other non Whisper model needs nothing`() {
        assertEquals(WhisperCap.Use.CHUNK, WhisperCap.use(ModelArchitecture.OMNILINGUAL_CTC, MODEL_CATALOG.single { it.architecture == ModelArchitecture.OMNILINGUAL_CTC }))
        assertEquals(WhisperCap.Use.NONE, WhisperCap.use(ModelArchitecture.NEMO_CTC, null))
        assertEquals(30 * rate, WhisperCap.CHUNK_SAMPLES)
    }

    @Test fun `a piece of 30 s or less is decoded once and whole in chunk mode, the original samples and times kept`() {
        val fake = Fake(tokens = { 400 })               // a high token count must not trigger the Whisper retry
        val input = audio(30.0)
        val out = WhisperCap.decode(input, WhisperCap.Use.CHUNK, native = fake::pass)
        assertEquals(1, fake.sizes.size); assertSame(input, fake.inputs.single())
        assertEquals(listOf("tok"), out.tokens)
    }

    @Test fun `a longer piece is split at quiet points until every part is at most 30 s, and the texts are joined in order`() {
        val fake = Fake(tokens = { 400 })
        val input = FloatArray(seconds(125.0)) { if (it % 7000 < 600) 0.0f else 0.3f }   // quiet gaps for the cut to find
        val out = WhisperCap.decode(input, WhisperCap.Use.CHUNK, native = fake::pass)
        assertTrue(fake.sizes.size >= 5)
        assertTrue("no part over 30 s: ${fake.sizes}", fake.sizes.all { it <= WhisperCap.CHUNK_SAMPLES })
        assertEquals("no sample lost or repeated", input.size, fake.sizes.sum())
        assertEquals(fake.sizes.joinToString(" ") { "t$it" }, out.text)
        assertTrue("split text carries no token times", out.tokens.isEmpty())
    }

    @Test fun `chunk mode splits at 30 s of whatever rate the audio has`() {
        val fake = Fake(tokens = { 400 })
        val r = 48_000
        val out = WhisperCap.decode(FloatArray(70 * r) { 0.3f }, WhisperCap.Use.CHUNK, rate = r, native = fake::pass)
        assertTrue("no part over 30 s at 48 kHz: ${fake.sizes}", fake.sizes.all { it <= 30 * r })
        assertEquals(70 * r, fake.sizes.sum()); assertTrue(fake.sizes.size >= 3)
        assertTrue(out.text.isNotEmpty())
        val one = Fake(tokens = { 400 })
        WhisperCap.decode(FloatArray(29 * r) { 0.3f }, WhisperCap.Use.CHUNK, rate = r, native = one::pass)
        assertEquals("29 s at 48 kHz is under the limit and stays whole", 1, one.sizes.size)
    }

    @Test fun `Whisper keeps its 29 5 s window, so chunk mode did not change it`() {
        val fake = Fake(tokens = { 3 })
        WhisperCap.decode(audio(29.8), WhisperCap.Use.WINDOW, native = fake::pass)
        assertEquals(2, fake.sizes.size)
    }
}
