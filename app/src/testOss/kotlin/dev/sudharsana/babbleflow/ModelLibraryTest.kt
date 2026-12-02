package dev.sudharsana.babbleflow

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ModelLibraryTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    @Before fun reset() {
        File(app.filesDir,"models").deleteRecursively()
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit()
    }
    private fun install() {
        ModelDownloader.modelDir(app,model).apply { mkdirs()
            File(this,"tokens.txt").writeText("a 0")
            File(this,"encoder.onnx").writeText("test")
            File(this,"decoder.onnx").writeText("test")
        }
    }
    private fun texts(root: View): List<TextView> {
        val result=mutableListOf<TextView>()
        fun visit(v: View) { if(v is TextView)result+=v;if(v is ViewGroup)for(i in 0 until v.childCount)visit(v.getChildAt(i)) }
        visit(root);return result
    }
    @Test fun `partial installs are never offered as usable models`() {
        val dir=ModelDownloader.modelDir(app,model).apply { mkdirs() }
        File(dir,"tokens.txt").writeText("a 0")
        File(dir,"encoder.onnx").writeText("partial")
        assertFalse(ModelDownloader.isInstalled(app,model))
        assertTrue(LocalTranscriber.availableModels(app).isEmpty())
    }
    private fun archive(files: Map<String,String>): ByteArray {
        val output=ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(output)).use { tar ->
            for((name,value) in files) {
                val bytes=value.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size=bytes.size.toLong() })
                tar.write(bytes);tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }
    private fun sha256(body: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private fun runDownload(body: ByteArray, expectedSha256: String = sha256(body)): DownloadState {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(body)))
            server.start()
            val finished=CountDownLatch(1)
            var terminal: DownloadState?=null
            assertTrue(ModelDownloader.startDownload(app,model,server.url("/model.tar.bz2").toString(),expectedSha256,files = emptyList()) {
                if(it is DownloadState.Done || it is DownloadState.Error) { terminal=it;finished.countDown() }
            })
            assertTrue(finished.await(10,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(ModelDownloader.isBusy(model) && System.nanoTime()<deadline) Thread.sleep(5)
            assertFalse(ModelDownloader.isBusy(model))
            assertFalse(File(app.cacheDir,"${model.archive}.tar.bz2").exists())
            return terminal!!
        }
    }
    @Test fun `download installs complete model atomically and cleans extraction cache`() {
        val result=runDownload(archive(mapOf(
            "${model.archive}/base-tokens.txt" to "a 0", "${model.archive}/base-encoder.int8.onnx" to "encoder",
            "${model.archive}/base-decoder.int8.onnx" to "decoder")))
        assertEquals(DownloadState.Done,result)
        assertTrue(ModelDownloader.isInstalled(app,model))
        assertEquals(listOf(model.archive),LocalTranscriber.availableModels(app))
        val config = LocalTranscriber.buildRecognizerConfig(ModelDownloader.modelDir(app,model), emptyList(), File(app.cacheDir,"hotwords"), "ta")!!
        assertTrue(config.modelConfig.whisper.encoder.endsWith("base-encoder.int8.onnx"))
        assertTrue(config.modelConfig.whisper.decoder.endsWith("base-decoder.int8.onnx"))
        assertTrue(config.modelConfig.tokens.endsWith("base-tokens.txt"))
        assertEquals("ta",config.modelConfig.whisper.language)
        assertEquals("the default core count is the old 2",2,config.modelConfig.numThreads)
        val four=LocalTranscriber.buildRecognizerConfig(ModelDownloader.modelDir(app,model), emptyList(), File(app.cacheDir,"hotwords"), "ta", threads = 4)!!
        assertEquals(4,four.modelConfig.numThreads)
        assertEquals(listOf(model.archive),File(app.filesDir,"models").listFiles()!!.map { it.name })
        assertTrue(ModelDownloader.delete(app,model))
        assertFalse(ModelDownloader.isInstalled(app,model))
    }
    @Test fun `archive that does not match the pinned checksum is deleted and never extracted`() {
        val good=archive(mapOf(
            "${model.archive}/base-tokens.txt" to "a 0", "${model.archive}/base-encoder.int8.onnx" to "encoder",
            "${model.archive}/base-decoder.int8.onnx" to "decoder"))
        val result=runDownload(good,sha256(byteArrayOf(9,9,9)))
        assertTrue(result is DownloadState.Error)
        assertTrue((result as DownloadState.Error).message.contains("integrity check"))
        assertFalse(ModelDownloader.isInstalled(app,model))
        assertTrue(File(app.filesDir,"models").listFiles()!!.isEmpty())
        assertTrue(runDownload(good) == DownloadState.Done) // the same bytes pass once the pin matches
    }
    @Test fun `every catalog model pins a well formed sha256`() {
        val hex=Regex("[0-9a-f]{64}")
        val archives=MODEL_CATALOG.filter { it.files.isEmpty() }
        assertTrue(archives.all { it.sha256.matches(hex) })
        assertEquals(archives.size,archives.map { it.sha256 }.toSet().size)
        val pieces=MODEL_CATALOG.flatMap { it.files }
        assertTrue(pieces.isNotEmpty() && pieces.all { it.sha256.matches(hex) && it.bytes>0 && it.url.startsWith("https://") })
        assertTrue(MODEL_CATALOG.filter { it.files.isNotEmpty() }.all { it.sha256.isEmpty() })
    }
    private val tamil = MODEL_CATALOG.first { it.archive == "sherpa-onnx-indicconformer-ta-int8" }
    private fun runFileDownload(bodies: Map<String,ByteArray>, pins: Map<String,String> = bodies.mapValues { sha256(it.value) }): DownloadState {
        MockWebServer().use { server ->
            bodies.forEach { (_, body) -> server.enqueue(MockResponse().setBody(Buffer().write(body))) }
            server.start()
            val files=bodies.map { (name,body) -> ModelFile(name,server.url("/$name").toString(),pins.getValue(name),body.size.toLong()) }
            val finished=CountDownLatch(1)
            var terminal: DownloadState?=null
            assertTrue(ModelDownloader.startDownload(app,tamil,"",tamil.sha256,files) {
                if(it is DownloadState.Done || it is DownloadState.Error) { terminal=it;finished.countDown() }
            })
            assertTrue(finished.await(10,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(ModelDownloader.isBusy(tamil) && System.nanoTime()<deadline) Thread.sleep(5)
            return terminal!!
        }
    }
    @Test fun `separate file model installs and loads through the NeMo CTC path`() {
        val result=runFileDownload(linkedMapOf("model.int8.onnx" to "weights".toByteArray(),"tokens.txt" to "<unk> 0".toByteArray(),"LICENSE" to "MIT".toByteArray()))
        assertEquals(DownloadState.Done,result)
        assertTrue(ModelDownloader.isInstalled(app,tamil))
        val config=LocalTranscriber.buildRecognizerConfig(ModelDownloader.modelDir(app,tamil),emptyList(),File(app.cacheDir,"hotwords"),"")!!
        assertTrue(config.modelConfig.nemo.model.endsWith("model.int8.onnx"))
        assertEquals(2,config.modelConfig.numThreads)
        assertEquals(3,LocalTranscriber.buildRecognizerConfig(ModelDownloader.modelDir(app,tamil),emptyList(),File(app.cacheDir,"hotwords"),"",threads=3)!!.modelConfig.numThreads)
        assertTrue(config.modelConfig.tokens.endsWith("tokens.txt"))
        assertEquals(listOf(tamil.archive),File(app.filesDir,"models").listFiles()!!.map { it.name })
    }
    private val parakeet = MODEL_CATALOG.first { it.archive == "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" }
    private val parakeetBodies = linkedMapOf(
        "encoder.int8.onnx" to "encoder weights".toByteArray(), "decoder.int8.onnx" to "decoder weights".toByteArray(),
        "joiner.int8.onnx" to "joiner weights".toByteArray(), "tokens.txt" to "<unk> 0\n".toByteArray(),
    )
    /** Runs the per-file download of the Parakeet entry against a fake server that answers by path, so the leftover files of an old attempt can be tested. */
    private fun runParakeet(bodies: Map<String, ByteArray> = parakeetBodies, rangeAware: Boolean = false, requested: MutableList<String> = mutableListOf(), ranges: MutableMap<String, String> = mutableMapOf()): DownloadState {
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    requested += request.path.orEmpty()
                    request.getHeader("Range")?.let { ranges[request.path.orEmpty()] = it }
                    val body = bodies[request.path.orEmpty().removePrefix("/")] ?: return MockResponse().setResponseCode(404)
                    val from = Regex("bytes=(\\d+)-").find(request.getHeader("Range").orEmpty())?.groupValues?.get(1)?.toInt()
                    return if (rangeAware && from != null && from < body.size)
                        MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-${body.size - 1}/${body.size}").setBody(Buffer().write(body.copyOfRange(from, body.size)))
                    else MockResponse().setBody(Buffer().write(body))
                }
            }
            server.start()
            val files = parakeet.files.map { f -> ModelFile(f.name, server.url("/${f.name}").toString(), sha256(bodies.getValue(f.name)), bodies.getValue(f.name).size.toLong()) }
            val finished = CountDownLatch(1)
            var terminal: DownloadState? = null
            assertTrue(ModelDownloader.startDownload(app, parakeet, "", parakeet.sha256, files) {
                if (it is DownloadState.Done || it is DownloadState.Error) { terminal = it; finished.countDown() }
            })
            assertTrue(finished.await(10, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (ModelDownloader.isBusy(parakeet) && System.nanoTime() < deadline) Thread.sleep(5)
            return terminal!!
        }
    }
    @Test fun `Parakeet 0_6B installs file by file into the same folder name and loads through the transducer path`() {
        assertEquals(DownloadState.Done, runParakeet())
        val dir = ModelDownloader.modelDir(app, parakeet)
        assertEquals("the folder an archive install used", File(app.filesDir, "models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"), dir)
        assertTrue(ModelDownloader.isInstalled(app, parakeet)); assertTrue(LocalTranscriber.modelFilesComplete(dir))
        assertEquals(listOf(parakeet.archive), File(app.filesDir, "models").listFiles()!!.map { it.name })
        val config = LocalTranscriber.buildRecognizerConfig(dir, emptyList(), File(app.cacheDir, "hotwords"), "")!!
        assertTrue(config.modelConfig.transducer.encoder.endsWith("encoder.int8.onnx")); assertTrue(config.modelConfig.transducer.decoder.endsWith("decoder.int8.onnx"))
        assertTrue(config.modelConfig.transducer.joiner.endsWith("joiner.int8.onnx")); assertTrue(config.modelConfig.tokens.endsWith("tokens.txt"))
    }
    @Test fun `a copy installed earlier from the archive stays installed and recognised`() {
        ModelDownloader.modelDir(app, parakeet).apply { mkdirs()
            File(this, "encoder.int8.onnx").writeText("e"); File(this, "decoder.int8.onnx").writeText("d"); File(this, "joiner.int8.onnx").writeText("j"); File(this, "tokens.txt").writeText("<unk> 0")
            File(this, "test_wavs").mkdirs(); File(this, "test_wavs/0.wav").writeText("w")   // what the old archive also held
        }
        assertTrue(ModelDownloader.isInstalled(app, parakeet))
        val requested = mutableListOf<String>()
        assertEquals(DownloadState.Done, runParakeet(requested = requested))       // asking again finds it installed and fetches nothing
        assertTrue("nothing was requested: $requested", requested.isEmpty())
        assertTrue("the installed folder was left alone", File(ModelDownloader.modelDir(app, parakeet), "test_wavs/0.wav").isFile)
    }
    @Test fun `a leftover archive download of the old address is discarded and never resumed`() {
        val dl = ModelDownloader.partialDir(app, parakeet).apply { mkdirs() }
        File(dl, "${parakeet.archive}.tar.bz2.part").writeBytes(ByteArray(4096) { 7 }); File(dl, "${parakeet.archive}.tar.bz2.part.etag").writeText("\"old-asset\"")
        File(dl, "${parakeet.archive}.tar.bz2").writeBytes(ByteArray(16))
        val requested = mutableListOf<String>()
        assertEquals(DownloadState.Done, runParakeet(requested = requested))
        assertTrue("only the four pinned files were asked for: $requested", requested.all { it.removePrefix("/") in parakeetBodies.keys } && requested.size == 4)
        assertFalse("the old partial folder is gone", dl.exists()); assertTrue(ModelDownloader.isInstalled(app, parakeet))
        assertEquals(listOf(parakeet.archive), File(app.filesDir, "models").listFiles()!!.map { it.name })
    }
    @Test fun `a stale partial of a pinned file that a server would continue is rejected by its hash, and a retry starts clean`() {
        val dl = ModelDownloader.partialDir(app, parakeet).apply { mkdirs() }
        // Bytes from another version of the file, shorter than the real one: a server that honours Range glues the rest of the real file onto them.
        File(File(dl, parakeet.archive).apply { mkdirs() }, "encoder.int8.onnx.part").writeBytes("old rebu".toByteArray())
        val ranges = mutableMapOf<String, String>()
        val result = runParakeet(rangeAware = true, ranges = ranges)
        assertEquals("the partial was continued, from byte 8", "bytes=8-", ranges["/encoder.int8.onnx"])
        assertTrue(result is DownloadState.Error); assertEquals(DownloadFailure.CHECKSUM, (result as DownloadState.Error).kind)
        assertFalse(ModelDownloader.isInstalled(app, parakeet)); assertFalse("the bad partial was removed", dl.exists())
        assertEquals(DownloadState.Done, runParakeet(rangeAware = true))
    }
    @Test fun `separate file model with a wrong hash is rejected and leaves nothing behind`() {
        val bodies=linkedMapOf("model.int8.onnx" to "weights".toByteArray(),"tokens.txt" to "<unk> 0".toByteArray())
        val result=runFileDownload(bodies,mapOf("model.int8.onnx" to sha256("weights".toByteArray()),"tokens.txt" to sha256(byteArrayOf(9))))
        assertTrue(result is DownloadState.Error)
        assertEquals(DownloadFailure.CHECKSUM,(result as DownloadState.Error).kind)
        assertFalse(ModelDownloader.isInstalled(app,tamil))
        assertTrue(File(app.filesDir,"models").listFiles()!!.isEmpty())
    }
    @Test fun `separate file model missing its tokens is not installed`() {
        val result=runFileDownload(linkedMapOf("model.int8.onnx" to "weights".toByteArray()))
        assertTrue(result is DownloadState.Error)
        assertFalse(ModelDownloader.isInstalled(app,tamil))
        assertTrue(File(app.filesDir,"models").listFiles()!!.isEmpty())
    }
    @Test fun `interrupted or incomplete model archive leaves nothing installed and can be retried`() {
        assertTrue(runDownload(archive(mapOf("${model.archive}/tokens.txt" to "partial"))) is DownloadState.Error)
        assertFalse(ModelDownloader.isInstalled(app,model))
        assertTrue(File(app.filesDir,"models").listFiles()!!.isEmpty())
        assertTrue(runDownload(byteArrayOf(1,2,3)) is DownloadState.Error)
        assertFalse(ModelDownloader.isInstalled(app,model))
    }
    @Test fun `cancelling active download cleans partial files and duplicate jobs are rejected`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1024*1024))).throttleBody(1024,100,TimeUnit.MILLISECONDS))
            server.start()
            val started=CountDownLatch(1);val finished=CountDownLatch(1)
            ModelDownloader.startDownload(app,model,server.url("/slow").toString(),files = emptyList()) {
                if(it is DownloadState.Downloading && it.progress>0) started.countDown()
                if(it is DownloadState.Error) finished.countDown()
            }
            assertTrue(started.await(5,TimeUnit.SECONDS))
            assertFalse(ModelDownloader.startDownload(app,model,server.url("/duplicate").toString(),files = emptyList()))
            ModelDownloader.cancel(model)
            assertTrue(finished.await(5,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(ModelDownloader.isBusy(model) && System.nanoTime()<deadline) Thread.sleep(5)
            assertFalse(ModelDownloader.isInstalled(app,model))
            assertFalse(File(app.cacheDir,"${model.archive}.tar.bz2").exists())
            assertTrue(File(app.filesDir,"models").listFiles()!!.isEmpty())
        }
    }
}
