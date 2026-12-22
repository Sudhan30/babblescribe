package dev.sudharsana.babbleflow

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalTranscriberTest {
    private val transducerModel = MODEL_CATALOG.first { it.archive == "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" }

    @Test
    fun `empty dictionary leaves compatible transducer in greedy mode without hotword file`() {
        withTempDir { dir ->
            val file = File(dir, "hotwords.txt").apply { writeText("stale") }
            val config = LocalTranscriber.configureHotwords(
                transducerConfig(), ModelArchitecture.NEMO_TRANSDUCER, transducerModel, emptyList(), file,
            )

            LocalTranscriber.writeHotwordsIfConfigured(config, file, emptyList())

            assertEquals("greedy_search", config.decodingMethod)
            assertEquals("", config.hotwordsFile)
            assertEquals("", config.modelConfig.modelingUnit)
            assertFalse(file.exists())
        }
    }

    @Test
    fun `compatible catalog transducer gets modified beam search and the terms as hotwords and never the sounds-like spellings`() {
        withTempDir { dir ->
            val file = File(dir, "dictionary/hotwords.txt")
            val vocabulary = listOf("BabbleScribe | babble flow, bubble flow")
            val config = LocalTranscriber.configureHotwords(
                transducerConfig(), ModelArchitecture.NEMO_TRANSDUCER, transducerModel, vocabulary, file,
            )

            LocalTranscriber.writeHotwordsIfConfigured(config, file, vocabulary)

            assertEquals("modified_beam_search", config.decodingMethod)
            assertEquals(file.absolutePath, config.hotwordsFile)
            assertEquals(2.0f, config.hotwordsScore, 0.001f)
            assertEquals(4, config.maxActivePaths)
            assertEquals("nemo_transducer", config.modelConfig.modelType)
            assertEquals("cjkchar", config.modelConfig.modelingUnit)
            assertEquals("", config.modelConfig.bpeVocab)
            assertEquals("BabbleScribe", file.readText())
        }
    }

    @Test
    fun `incompatible catalog architectures do not receive hotword configuration`() {
        val models = listOf(
            MODEL_CATALOG.first { it.architecture == ModelArchitecture.NEMO_CTC },
            MODEL_CATALOG.first { it.architecture == ModelArchitecture.WHISPER },
            MODEL_CATALOG.first { it.architecture == ModelArchitecture.MOONSHINE },
        )
        val architectures = listOf(ModelArchitecture.NEMO_CTC, ModelArchitecture.WHISPER, ModelArchitecture.MOONSHINE)

        models.zip(architectures).forEach { (model, architecture) ->
            withTempDir { dir ->
                val file = File(dir, "hotwords.txt")
                val config = LocalTranscriber.configureHotwords(
                    OfflineRecognizerConfig(), architecture, model, listOf("NASA"), file,
                )
                LocalTranscriber.writeHotwordsIfConfigured(config, file, listOf("NASA"))

                assertEquals("greedy_search", config.decodingMethod)
                assertEquals("", config.hotwordsFile)
                assertFalse(file.exists())
            }
        }
    }

    @Test
    fun `catalog and detected architecture mismatch raises controlled configuration error`() {
        assertThrows(HotwordConfigurationException::class.java) {
            LocalTranscriber.configureHotwords(
                transducerConfig(), ModelArchitecture.NEMO_CTC, transducerModel, listOf("NASA"), File("unused"),
            )
        }
    }

    @Test
    fun `invalid configured hotword path raises instead of silently falling back`() {
        val config = transducerConfig().apply {
            decodingMethod = "modified_beam_search"
            hotwordsFile = "/different/file"
        }
        assertThrows(HotwordConfigurationException::class.java) {
            LocalTranscriber.writeHotwordsIfConfigured(config, File("expected"), listOf("NASA"))
        }
    }

    @Test
    fun `a Parakeet folder missing its joiner is incomplete, not a Whisper model`() {
        val parakeet = MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMO_TRANSDUCER }
        val root = Files.createTempDirectory("parakeet-test").toFile()
        try {
            val named = File(root, parakeet.archive).apply { mkdirs() }
            val other = File(root, "some-other-folder").apply { mkdirs() }
            for (d in listOf(named, other)) for (n in listOf("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt")) File(d, n).writeBytes(byteArrayOf(1))
            assertFalse(LocalTranscriber.modelFilesComplete(named))
            assertNull(LocalTranscriber.buildRecognizerConfig(named, emptyList(), File(root, "hotwords.txt")))
            // The same two files under another folder name are still read as Whisper.
            assertTrue(LocalTranscriber.modelFilesComplete(other))
            File(named, "joiner.int8.onnx").writeBytes(byteArrayOf(1))
            assertTrue(LocalTranscriber.modelFilesComplete(named))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `the Omnilingual folder gets the Omnilingual config, the same files under another name stay a NeMo CTC model`() {
        val omni = MODEL_CATALOG.single { it.architecture == ModelArchitecture.OMNILINGUAL_CTC }
        val root = Files.createTempDirectory("omni-test").toFile()
        try {
            val named = File(root, omni.archive).apply { mkdirs() }
            val other = File(root, "some-other-folder").apply { mkdirs() }
            for (d in listOf(named, other)) { File(d, "model.int8.onnx").writeBytes(byteArrayOf(1)); File(d, "tokens.txt").writeBytes(byteArrayOf(1)) }
            val config = LocalTranscriber.buildRecognizerConfig(named, emptyList(), File(root, "hotwords.txt"), threads = 3)!!.modelConfig
            assertEquals(File(named, "model.int8.onnx").absolutePath, config.omnilingual.model)
            assertEquals("", config.nemo.model)
            assertEquals(File(named, "tokens.txt").absolutePath, config.tokens)
            assertEquals(3, config.numThreads)
            assertEquals("", config.transducer.encoder); assertEquals("", config.whisper.encoder)
            assertTrue(LocalTranscriber.modelFilesComplete(named))
            val plain = LocalTranscriber.buildRecognizerConfig(other, emptyList(), File(root, "hotwords.txt"))!!.modelConfig
            assertEquals("", plain.omnilingual.model)
            assertEquals(File(other, "model.int8.onnx").absolutePath, plain.nemo.model)
            // A missing weights file is not a complete model.
            File(named, "model.int8.onnx").delete()
            assertFalse(LocalTranscriber.modelFilesComplete(named))
            assertNull(LocalTranscriber.buildRecognizerConfig(named, emptyList(), File(root, "hotwords.txt")))
        } finally { root.deleteRecursively() }
    }

    @Test
    fun `Omnilingual gets no hotword configuration`() {
        val omni = MODEL_CATALOG.single { it.architecture == ModelArchitecture.OMNILINGUAL_CTC }
        val config = OfflineRecognizerConfig(modelConfig = OfflineModelConfig(tokens = "t.txt"))
        val out = LocalTranscriber.configureHotwords(config, ModelArchitecture.OMNILINGUAL_CTC, omni, listOf("NASA"), File("unused"))
        assertEquals("", out.hotwordsFile); assertEquals("greedy_search", out.decodingMethod)
    }

    private fun transducerConfig() = OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
            transducer = OfflineTransducerModelConfig("encoder.onnx", "decoder.onnx", "joiner.onnx"),
            tokens = "tokens.txt",
            modelType = "nemo_transducer",
        ),
    )

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("local-transcriber-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
