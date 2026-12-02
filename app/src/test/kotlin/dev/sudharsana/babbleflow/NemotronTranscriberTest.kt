package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The Nemotron pieces that need no native library: the block feeder, the language option and the config. */
class NemotronTranscriberTest {
    private val nemotron = MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMOTRON_STREAMING }

    /** Records every call; the text it returns only becomes final after [finish] and a [decodeReady] that follows. */
    private class FakeSession : StreamSession {
        val log = mutableListOf<String>()
        val accepted = mutableListOf<FloatArray>()
        val rates = mutableListOf<Int>()
        private var finished = false
        private var decodedAfterFinish = false
        override fun accept(samples: FloatArray, rate: Int) { check(!finished) { "audio after the end of input" }; accepted += samples; rates += rate; log += "accept" }
        override fun finish() { finished = true; log += "finish" }
        override fun decodeReady() { if (finished) decodedAfterFinish = true; log += "decode" }
        override fun text(): String = if (decodedAfterFinish) "  final text  " else "partial"
    }

    private fun audio(seconds: Double, rate: Int = 16_000) = FloatArray((seconds * rate).toInt()) { 0.25f }

    @Test fun `audio goes in blocks of 0_2 s in order, with a decode after each block`() {
        val s = FakeSession(); val input = FloatArray(16_000 * 1 + 1234) { it / 100_000f }
        BlockFeeder.feed(input, 16_000, s)
        val audioBlocks = s.accepted.take(s.accepted.size - 10)       // the last 10 blocks (2 s) are silence
        assertTrue("no block over 0.2 s: ${audioBlocks.map { it.size }.toSet()}", audioBlocks.all { it.size <= 3_200 })
        assertEquals("nothing lost, repeated or reordered", input.toList(), audioBlocks.flatMap { it.toList() })
        assertEquals(16_000 + 1234, audioBlocks.sumOf { it.size })
        for (i in 0 until s.log.size - 3 step 2) { assertEquals("accept", s.log[i]); assertEquals("decode", s.log[i + 1]) }
        assertTrue(s.rates.all { it == 16_000 })
    }

    @Test fun `the recording ends with 2 s of silence, then the end of input, then a last decode, and the text is the final one trimmed`() {
        val s = FakeSession()
        val text = BlockFeeder.feed(audio(1.5), 16_000, s)
        assertEquals("final text", text)
        assertEquals(listOf("finish", "decode"), s.log.takeLast(2))
        val tail = s.accepted.takeLast(10)
        assertEquals("2 s of silence", 2 * 16_000, tail.sumOf { it.size })
        assertTrue("the tail is silence", tail.all { block -> block.all { it == 0f } })
        assertTrue("the audio before it is not", s.accepted.dropLast(10).all { block -> block.all { it == 0.25f } })
        assertEquals("one decode follows every accepted block, and finish is only once", 1, s.log.count { it == "finish" })
    }

    @Test fun `an empty recording still gets the silence and the end of input`() {
        val s = FakeSession()
        val text = BlockFeeder.feed(FloatArray(0), 16_000, s)
        assertEquals("final text", text)
        assertEquals(2 * 16_000, s.accepted.sumOf { it.size })
        assertEquals("finish", s.log[s.log.size - 2])
    }

    @Test fun `another sample rate keeps the same durations`() {
        val s = FakeSession()
        BlockFeeder.feed(audio(1.0, 48_000), 48_000, s)
        assertTrue(s.accepted.all { it.size <= 9_600 })
        assertEquals(48_000 + 2 * 48_000, s.accepted.sumOf { it.size })
        assertTrue(s.rates.all { it == 48_000 })
    }

    @Test fun `cancellation is checked between blocks and stops the take before the end of input`() {
        val s = FakeSession();
        val cancelled = { s.accepted.size >= 3 }
        val failure = runCatching { BlockFeeder.feed(audio(5.0), 16_000, s, cancelled) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException); assertEquals("Model changed. Please dictate again.", failure!!.message)
        assertEquals("no more than the blocks before the cancel were given", 3, s.accepted.size)
        assertFalse("the end of input is never sent for a cancelled take", s.log.contains("finish"))
        // A cancel that comes during the silence tail also stops it.
        val t = FakeSession()
        val late = runCatching { BlockFeeder.feed(audio(0.4), 16_000, t) { t.accepted.size >= 4 } }.exceptionOrNull()
        assertTrue(late is IllegalStateException); assertFalse(t.log.contains("finish"))
        // And a never cancelled take finishes as before.
        assertEquals("final text", BlockFeeder.feed(audio(0.4), 16_000, FakeSession()) { false })
    }

    @Test fun `Norwegian goes to the stream as nb because the model's no prompt is broken`() {
        assertEquals("nb", NemotronTranscriber.languageOption("no", nemotron))
        assertEquals("hi", NemotronTranscriber.languageOption("hi", nemotron))
    }

    @Test fun `a language the model is tuned for is passed as it is and anything else lets the model choose`() {
        assertEquals("hi", NemotronTranscriber.languageOption("hi", nemotron))
        assertEquals("ar", NemotronTranscriber.languageOption(" AR ", nemotron))
        assertEquals("auto", NemotronTranscriber.languageOption("", nemotron))
        assertEquals("a forced Tamil would write nothing", "auto", NemotronTranscriber.languageOption("ta", nemotron))
        assertEquals("auto", NemotronTranscriber.languageOption("el", nemotron))
        assertEquals("auto", NemotronTranscriber.languageOption("hi", null))
    }

    private fun withModelDir(block: (File) -> Unit) {
        val root = Files.createTempDirectory("nemotron-test").toFile()
        try { block(File(root, nemotron.archive).apply { mkdirs() }) } finally { root.deleteRecursively() }
    }

    private fun write(dir: File, vararg names: String) = names.forEach { File(dir, it).writeBytes(byteArrayOf(1)) }

    @Test fun `the online config is built from the four files and runs no endpoint rule`() = withModelDir { dir ->
        write(dir, "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt", "encoder.onnx")
        val c = NemotronTranscriber.config(dir, 3)!!
        val t = c.modelConfig.transducer
        assertEquals(File(dir, "encoder.int8.onnx").absolutePath, t.encoder)
        assertEquals(File(dir, "decoder.int8.onnx").absolutePath, t.decoder)
        assertEquals(File(dir, "joiner.int8.onnx").absolutePath, t.joiner)
        assertEquals(File(dir, "tokens.txt").absolutePath, c.modelConfig.tokens)
        assertEquals(3, c.modelConfig.numThreads)
        assertFalse(c.enableEndpoint)
        assertEquals("greedy_search", c.decodingMethod)
        assertEquals("", c.hotwordsFile)
    }

    @Test fun `a folder missing any file, or with an empty one, is not a complete Nemotron model`() {
        for (missing in listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) withModelDir { dir ->
            write(dir, "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
            assertTrue(LocalTranscriber.modelFilesComplete(dir))
            File(dir, missing).delete()
            assertFalse(missing, LocalTranscriber.modelFilesComplete(dir)); assertNull(NemotronTranscriber.config(dir, 2))
            File(dir, missing).createNewFile()
            assertFalse("$missing empty", LocalTranscriber.modelFilesComplete(dir))
        }
    }

    @Test fun `the same files under another folder name stay a Parakeet style offline transducer`() {
        val root = Files.createTempDirectory("nemotron-other").toFile()
        try {
            val dir = File(root, "other").apply { mkdirs() }
            write(dir, "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
            val c = LocalTranscriber.buildRecognizerConfig(dir, emptyList(), File(root, "h.txt"))!!
            assertEquals("nemo_transducer", c.modelConfig.modelType)
            assertNotNull(c.modelConfig.transducer.joiner)
        } finally { root.deleteRecursively() }
    }

    @Test fun `no offline config exists for Nemotron, so a hotword or whisper cap never applies to it`() = withModelDir { dir ->
        write(dir, "encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
        assertEquals(WhisperCap.Use.NONE, WhisperCap.use(ModelArchitecture.NEMOTRON_STREAMING, nemotron))
        assertNull("hotwords are for the Parakeet 0.6B catalog entry only", nemotron.hotwordModelingUnit)
    }
}
