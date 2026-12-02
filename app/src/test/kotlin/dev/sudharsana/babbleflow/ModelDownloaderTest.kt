package dev.sudharsana.babbleflow

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class ModelDownloaderTest {

    @Test fun `extracts tar bz2 with nested files`() {
        withTempDir { tmp ->
            val archive = File(tmp, "test.tar.bz2")
            val outDir = File(tmp, "out")

            writeTarBz2(archive, mapOf(
                "mymodel/tokens.txt" to "hello\nworld",
                "mymodel/encoder.onnx" to "fake-onnx-data",
            ))

            ModelDownloader.extractTarBz2(archive, outDir)

            assertTrue(File(outDir, "mymodel").isDirectory)
            assertEquals("hello\nworld", File(outDir, "mymodel/tokens.txt").readText())
            assertEquals("fake-onnx-data", File(outDir, "mymodel/encoder.onnx").readText())
        }
    }

    @Test fun `rejects path traversal`() {
        withTempDir { tmp ->
            val archive = File(tmp, "evil.tar.bz2")
            writeTarBz2(archive, mapOf("../evil.txt" to "gotcha"))

            assertThrows(IllegalArgumentException::class.java) {
                ModelDownloader.extractTarBz2(archive, File(tmp, "out"))
            }
        }
    }

    @Test fun `rejects traversal into sibling directory with matching prefix`() {
        withTempDir { tmp ->
            val archive = File(tmp, "evil.tar.bz2")
            writeTarBz2(archive, mapOf("../out-sibling/evil.txt" to "gotcha"))
            assertThrows(IllegalArgumentException::class.java) {
                ModelDownloader.extractTarBz2(archive, File(tmp, "out"))
            }
            assertFalse(File(tmp, "out-sibling/evil.txt").exists())
        }
    }

    @Test fun `rejects archive links`() {
        withTempDir { tmp ->
            val archive = File(tmp, "link.tar.bz2")
            TarArchiveOutputStream(BZip2CompressorOutputStream(FileOutputStream(archive))).use { tar ->
                tar.putArchiveEntry(TarArchiveEntry("link", '2'.code.toByte()).apply { linkName = "../outside" })
                tar.closeArchiveEntry()
            }
            assertThrows(IllegalArgumentException::class.java) {
                ModelDownloader.extractTarBz2(archive, File(tmp, "out"))
            }
        }
    }

    @Test fun `catalog has expected structure and only the Parakeet transducer supports hotwords`() {
        assertEquals(10, MODEL_CATALOG.size)
        assertTrue(MODEL_CATALOG.any { it.recommended })
        assertTrue(MODEL_CATALOG.all { it.archive.startsWith("sherpa-onnx-") })
        assertTrue(MODEL_CATALOG.all { it.sizeMb > 0 })
        assertEquals(
            listOf("sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"),
            MODEL_CATALOG.filter { it.hotwordModelingUnit != null }.map { it.archive },
        )
        assertEquals("cjkchar", MODEL_CATALOG.single { it.hotwordModelingUnit != null }.hotwordModelingUnit)
    }

    @Test fun `Parakeet 0_6B downloads four files pinned to one Hugging Face commit, never an archive or a branch`() {
        val parakeet = MODEL_CATALOG.single { it.archive == "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" }
        val base = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/"
        assertEquals("", parakeet.sha256)
        assertEquals(listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"), parakeet.files.map { it.name })
        assertTrue(parakeet.files.all { f -> f.url.startsWith(base) && f.url.removePrefix(base).substringBefore('/').matches(Regex("[0-9a-f]{40}")) && f.url.endsWith("/" + f.name) })
        assertEquals("one commit for every file", 1, parakeet.files.map { it.url.removePrefix(base).substringBefore('/') }.toSet().size)
        assertTrue(parakeet.files.none { "/main/" in it.url || ".tar.bz2" in it.url })
        assertTrue(parakeet.files.all { it.sha256.matches(Regex("[0-9a-f]{64}")) && it.bytes > 0 && it.bytes <= ModelDownloader.DEFAULT_MAX_BYTES })
        assertEquals(670_478_772L, parakeet.files.sumOf { it.bytes })
        assertEquals(listOf(652_184_281L, 11_845_275L, 6_355_277L, 93_939L), parakeet.files.map { it.bytes })
        assertEquals(
            listOf(
                "acfc2b4456377e15d04f0243af540b7fe7c992f8d898d751cf134c3a55fd2247", "179e50c43d1a9de79c8a24149a2f9bac6eb5981823f2a2ed88d655b24248db4e",
                "3164c13fc2821009440d20fcb5fdc78bff28b4db2f8d0f0b329101719c0948b3", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
            ),
            parakeet.files.map { it.sha256 },
        )
        assertEquals("the shown size follows the files", 671, parakeet.sizeMb)
        assertEquals("cjkchar", parakeet.hotwordModelingUnit); assertEquals(ModelArchitecture.NEMO_TRANSDUCER, parakeet.architecture)
    }

    @Test fun `Omnilingual 300M downloads three files pinned to one Hugging Face commit and lists the app languages it covers`() {
        val m = MODEL_CATALOG.single { it.archive == "sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12" }
        val base = "https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12/resolve/ff094bffac7d92c3f3a9f318e760317e21cb69b8/"
        assertEquals(ModelArchitecture.OMNILINGUAL_CTC, m.architecture)
        assertEquals("", m.sha256)
        assertEquals(listOf("model.int8.onnx", "tokens.txt", "LICENSE"), m.files.map { it.name })
        assertEquals(m.files.map { base + it.name }, m.files.map { it.url })
        assertEquals(listOf(365_352_120L, 86_423L, 581L), m.files.map { it.bytes })
        assertEquals(
            listOf(
                "e7c4e54ee4c4c47829cc6667d5d00ed8ea7bef1dcfeef0fce766f77752a2726c", "a7a044c52cb29cbe8b0dc1953e92cefd4ca16b0ed968177b6beab21f9a7d0b31",
                "a70a523bafbb595c2844104feb313d204904dac91c3d186c05f22a10a71c7a94",
            ),
            m.files.map { it.sha256 },
        )
        assertEquals(366, m.sizeMb)
        assertNull("no hotwords", m.hotwordModelingUnit); assertFalse(m.recommended)
        assertEquals(TranscriptionLanguages.CODES.toSet() - setOf("nn", "sa"), m.languages)
        assertTrue("ta" in m.languages && "hi" in m.languages && "en" in m.languages)
        assertTrue("it is wide, so a language choice is not forced onto it", m.languages.size > 1)
        assertEquals(3_000, m.minTotalMemMb)
        assertEquals("only the two large multilingual models have a memory gate", setOf(m.archive, "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11"), MODEL_CATALOG.filter { it.minTotalMemMb > 0 }.map { it.archive }.toSet())
    }

    @Test fun `Nemotron 3_5 downloads four files pinned to one Hugging Face commit and lists only the languages it is tuned for`() {
        val m = MODEL_CATALOG.single { it.archive == "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11" }
        val base = "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-1120ms-int8-2026-06-11/resolve/d2f58fb3c1ae44829133de74c1b5aa6e3e6dda04/"
        assertEquals(ModelArchitecture.NEMOTRON_STREAMING, m.architecture)
        assertEquals("", m.sha256)
        assertEquals(listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"), m.files.map { it.name })
        assertEquals(m.files.map { base + it.name }, m.files.map { it.url })
        assertEquals(listOf(657_601_521L, 14_978_075L, 9_504_438L, 131_440L), m.files.map { it.bytes })
        assertEquals(
            listOf(
                "2fff2166acaa535bd969fb223c1f0783d71029f143cb298bc54c2afe85abf772", "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0",
                "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce", "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a",
            ),
            m.files.map { it.sha256 },
        )
        assertEquals(682_215_474L, m.files.sumOf { it.bytes })
        assertEquals(683, m.sizeMb)
        assertNull("no hotwords", m.hotwordModelingUnit)
        assertEquals(28, m.languages.size)
        assertTrue(m.languages.containsAll(listOf("en", "hi", "ar", "ja", "zh", "no")))
        assertTrue("Tamil is not in the model", "ta" !in m.languages)
        assertTrue("not tuned for production: " + (m.languages intersect setOf("el", "he", "lt", "sl", "lv", "mt", "th", "nn")), (m.languages intersect setOf("el", "he", "lt", "sl", "lv", "mt", "th", "nn")).isEmpty())
        assertTrue(TranscriptionLanguages.CODES.containsAll(m.languages))
        assertEquals("measured on the S26: peak 1.57 GB, like Omnilingual", 3_000, m.minTotalMemMb)
    }

    @Test fun `the memory gate refuses a phone below the limit and never gates a model without one`() {
        val omni = MODEL_CATALOG.single { it.architecture == ModelArchitecture.OMNILINGUAL_CTC }
        val mib = 1024L * 1024L
        assertFalse(ModelMemory.fits(omni, 2_700 * mib)); assertFalse(ModelMemory.fits(omni, 3_000 * mib - 1))
        assertTrue(ModelMemory.fits(omni, 3_000 * mib)); assertTrue(ModelMemory.fits(omni, 12_000 * mib))
        // The text must not understate: a phone sold as 3 GB reports about 2.7 GB and is refused by a 3000 MB gate, so the text says 4.
        assertEquals(4, ModelMemory.gigabytes(omni))
        assertEquals(6, ModelMemory.gigabytes(omni.copy(minTotalMemMb = 4_000)))
        assertEquals(3, ModelMemory.gigabytes(omni.copy(minTotalMemMb = 2_000)))
        for (mb in listOf(1_000, 2_500, 3_000, 3_700, 5_000, 7_000, 11_000)) {
            val gb = ModelMemory.gigabytes(omni.copy(minTotalMemMb = mb))
            assertTrue("a phone sold as the shown $gb GB reports at least ${(gb * 1024 * 0.88).toInt()} MB, enough for $mb", gb * 1024 * 0.88 >= mb)
        }
        MODEL_CATALOG.filter { it.minTotalMemMb == 0 }.forEach { assertTrue(it.archive, ModelMemory.fits(it, 0L)) }
    }

    /** What each model downloaded before the move to Hugging Face: one release archive pinned by its SHA-256 (proved unchanged on 2026-11-16). */
    private val oldArchiveSha = mapOf(
        "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8" to "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b",
    )

    @Test fun `every download is a Hugging Face file at a 40 hex commit, or a model on the explicit GitHub allow list`() {
        val pinned = Regex("^https://huggingface\\.co/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/resolve/[0-9a-f]{40}/[^/?#]+$")
        for (m in MODEL_CATALOG) {
            if (m.archive in ARCHIVE_MODELS_ON_GITHUB) {
                assertTrue("${m.archive} is an archive", m.files.isEmpty())
                assertEquals(oldArchiveSha.getValue(m.archive), m.sha256)
                assertTrue(ModelDownloader.downloadUrl(m).startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"))
            } else {
                assertTrue("${m.archive} needs files", m.files.isNotEmpty())
                assertEquals("${m.archive} has no archive hash", "", m.sha256)
                for (f in m.files) {
                    assertTrue("${f.name}: ${f.url}", pinned.matches(f.url))
                    assertTrue(f.url.endsWith("/" + f.name))
                    assertTrue(f.sha256.matches(Regex("[0-9a-f]{64}")) && f.bytes > 0 && f.bytes <= ModelDownloader.DEFAULT_MAX_BYTES)
                }
                assertEquals("one commit for every file of ${m.archive}", 1, m.files.map { it.url.substringAfter("/resolve/").substringBefore('/') }.toSet().size)
            }
        }
        assertTrue("the allow list names only catalog models", MODEL_CATALOG.map { it.archive }.containsAll(ARCHIVE_MODELS_ON_GITHUB))
        assertTrue(SpeakerPack.FILES.all { pinned.matches(it.url) })
    }

    @Test fun `the shown size and the space check follow the downloaded files`() {
        for (m in MODEL_CATALOG.filter { it.files.isNotEmpty() }) {
            val bytes = m.files.sumOf { it.bytes }
            assertEquals("${m.archive} sizeMb", Math.ceil(bytes / 1_000_000.0).toInt(), m.sizeMb)
        }
    }

    @Test fun `a model of separate files needs its own size plus 10 percent, an archive model three times its size`() {
        val turbo = MODEL_CATALOG.single { it.archive == "sherpa-onnx-whisper-turbo" }
        assertEquals(1_036_613_791L + 103_661_379L, ModelDownloader.requiredBytes(turbo))
        for (m in MODEL_CATALOG.filter { it.files.isNotEmpty() } + SpeakerPack.MODEL) {
            val bytes = m.files.sumOf { it.bytes }
            assertEquals("${m.archive}", bytes + bytes / 10, ModelDownloader.requiredBytes(m))
            assertFalse(ModelDownloader.hasSpace(ModelDownloader.requiredBytes(m), m))
            assertTrue(ModelDownloader.hasSpace(ModelDownloader.requiredBytes(m) + 1, m))
        }
        val archive = MODEL_CATALOG.single { it.files.isEmpty() }
        assertEquals(archive.sizeMb * 3L * 1024 * 1024, ModelDownloader.requiredBytes(archive))
    }

    private fun emptyFile(dir: File, name: String) { File(dir, name).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) } }

    @Test fun `a folder of only the pinned files is a complete model, and so is a folder installed from the old archive`() {
        for (m in MODEL_CATALOG.filter { it.files.isNotEmpty() }) {
            val fresh = Files.createTempDirectory("fresh").toFile()
            val old = Files.createTempDirectory("old").toFile()
            try {
                m.files.forEach { emptyFile(fresh, it.name); emptyFile(old, it.name) }
                // The archives also held the fp32 copies, sample audio and a readme; none of them may change what is recognised.
                listOf("test_wavs/0.wav", "README.md").forEach { emptyFile(old, it) }
                m.files.filter { it.name.endsWith(".int8.onnx") }.forEach { emptyFile(old, it.name.replace(".int8.onnx", ".onnx")) }
                assertTrue("${m.archive} fresh", LocalTranscriber.modelFilesComplete(fresh))
                assertTrue("${m.archive} old archive", LocalTranscriber.modelFilesComplete(old))
                // A model with a file missing is not complete.
                File(fresh, m.files.first { it.name != "LICENSE" && !it.name.endsWith("tokens.txt") }.name).delete()
                assertFalse("${m.archive} missing file", LocalTranscriber.modelFilesComplete(fresh))
            } finally { fresh.deleteRecursively(); old.deleteRecursively() }
        }
    }

    @Test fun `new models report their languages and decoder`() {
        val turbo = MODEL_CATALOG.single { it.archive == "sherpa-onnx-whisper-turbo" }
        assertEquals(ModelArchitecture.WHISPER, turbo.architecture)
        assertEquals("the shown size follows the files", 1037, turbo.sizeMb)
        assertEquals("", turbo.sha256)
        assertEquals(TranscriptionLanguages.CODES.toSet(), turbo.languages)
        assertEquals(listOf("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt"), turbo.files.map { it.name })
        assertTrue(turbo.files.all { it.url.startsWith("https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo/resolve/2ca6ff69fc878651b770880507669577ac41c2ff/") })
        assertEquals(turbo.files.first().url, ModelDownloader.downloadUrl(turbo))
        val ta = MODEL_CATALOG.single { it.archive == "sherpa-onnx-indicconformer-ta-int8" }
        assertEquals(ModelArchitecture.NEMO_CTC, ta.architecture)
        assertEquals(setOf("ta"), ta.languages)
        assertTrue(ta.files.map { it.name }.containsAll(listOf("model.int8.onnx", "tokens.txt", "LICENSE")))
        assertTrue(ta.files.all { "a41ba03ed8e489eda5e108cb49099b7c9cf83e8b" in it.url && "/main/" !in it.url })
    }

    @Test fun `languages fit logic for the new models`() {
        val ta = MODEL_CATALOG.single { it.archive == "sherpa-onnx-indicconformer-ta-int8" }
        val turbo = MODEL_CATALOG.single { it.archive == "sherpa-onnx-whisper-turbo" }
        assertTrue(fitsLanguages(ta, setOf("ta")))
        assertFalse(fitsLanguages(ta, setOf("ta", "en")))
        assertTrue(fitsLanguages(turbo, setOf("ta", "en", "es")))
    }

    // -- helpers --

    private fun withTempDir(block: (File) -> Unit) {
        val tmp = Files.createTempDirectory("model-test").toFile()
        try { block(tmp) } finally { tmp.deleteRecursively() }
    }

    private fun writeTarBz2(file: File, entries: Map<String, String>) {
        TarArchiveOutputStream(BZip2CompressorOutputStream(FileOutputStream(file))).use { tar ->
            for ((name, content) in entries) {
                val bytes = content.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
    }
}
