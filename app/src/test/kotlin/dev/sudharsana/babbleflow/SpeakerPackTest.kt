package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The speaker pack's pins, and the download engine refusing a pack file that is not what was pinned. The real files (30 MB) are never downloaded here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeakerPackTest {
    private val server = MockWebServer()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Before fun setUp() { server.start(); ModelDownloader.backoffMs = { 0L } }
    @After fun tearDown() { server.shutdown(); ModelDownloader.backoffMs = { 2000L shl (it - 1).coerceIn(0, 4) } }

    // ---- the real pins ----
    @Test fun `every pack file is pinned by a SHA-256 and a size, over https, at an immutable address`() {
        assertEquals(3, SpeakerPack.FILES.size)
        for (f in SpeakerPack.FILES) {
            assertTrue("${f.name} hash", Regex("[0-9a-f]{64}").matches(f.sha256)); assertTrue("${f.name} size", f.bytes > 0)
            assertTrue("${f.name} https", f.url.startsWith("https://"))
            assertFalse("${f.name} must not follow a branch", Regex("/(main|master|HEAD)/|resolve/(main|master)").containsMatchIn(f.url))
            assertTrue("${f.name} name is a plain file name", '/' !in f.name && f.name != ".." && f.name.isNotEmpty())
        }
        assertEquals(SpeakerPack.FILES.size, SpeakerPack.FILES.map { it.name }.toSet().size)
        val hf = SpeakerPack.FILES.filter { it.url.startsWith("https://huggingface.co/") }
        assertTrue("the Hugging Face files name a 40 hex commit", hf.isNotEmpty() && hf.all { Regex("/resolve/[0-9a-f]{40}/").containsMatchIn(it.url) })
        assertTrue("every pack file is on Hugging Face now", SpeakerPack.FILES.all { it.url.startsWith("https://huggingface.co/") })
        assertEquals("one embedding commit", 2, SpeakerPack.FILES.map { it.url.substringAfter("/resolve/").substringBefore('/') }.toSet().size)
    }

    @Test fun `the pack is a downloadable model but not a speech model`() {
        assertFalse(MODEL_CATALOG.any { it.archive == SpeakerPack.ARCHIVE || it.architecture == ModelArchitecture.SPEAKER_PACK })
        assertSame(SpeakerPack.MODEL, ModelDownloader.find(SpeakerPack.ARCHIVE))
        assertNull(ModelDownloader.find("not-a-model"))
        assertEquals(SpeakerPack.FILES, SpeakerPack.MODEL.files)
    }

    @Test fun `a folder is a complete pack only with every file at its pinned size`() {
        val dir = File(ctx.cacheDir, "pack-complete").apply { deleteRecursively(); mkdirs() }
        val files = listOf(ModelFile("a.onnx", "https://x/a", "0".repeat(64), 5), ModelFile("b.onnx", "https://x/b", "0".repeat(64), 7))
        assertFalse(SpeakerPack.complete(dir, files))
        File(dir, "a.onnx").writeBytes(ByteArray(5)); assertFalse(SpeakerPack.complete(dir, files))
        File(dir, "b.onnx").writeBytes(ByteArray(6)); assertFalse("wrong size", SpeakerPack.complete(dir, files))
        File(dir, "b.onnx").writeBytes(ByteArray(7)); assertTrue(SpeakerPack.complete(dir, files))
        assertFalse("no files is not a pack", SpeakerPack.complete(dir, emptyList()))
        dir.deleteRecursively()
    }

    // ---- the engine with a pack shaped model ----
    private val first = ByteArray(40_000) { (it * 7 + 1).toByte() }
    private val second = ByteArray(60_000) { (it * 13 + 5).toByte() }
    private val model = Model("Test pack", "speaker-pack-test", 1, 0, ModelArchitecture.SPEAKER_PACK, sha256 = "", files = emptyList())
    private fun files() = listOf(
        ModelFile("seg.onnx", server.url("/seg.onnx").toString(), sha(first), first.size.toLong()),
        ModelFile("emb.onnx", server.url("/emb.onnx").toString(), sha(second), second.size.toLong()),
    )
    private fun serve(vararg answers: Pair<String, ByteArray>) {
        val map = answers.toMap()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = map[request.path]?.let { MockResponse().setResponseCode(200).setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
        }
    }
    private fun run(files: List<ModelFile>): DownloadState {
        val done = CountDownLatch(1); var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, "unused", files = files, networkAttempts = 1, onState = { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() })
        assertTrue("finished", done.await(20, TimeUnit.SECONDS))
        awaitWorker()
        return last!!
    }
    /** The worker reports Done or Error before it has left: its own cleanup of the partial folder must not race another delete of it. */
    private fun awaitWorker() {
        val until = System.currentTimeMillis() + 5_000
        while (ModelDownloader.isBusy(model) && System.currentTimeMillis() < until) Thread.sleep(10)
        assertFalse("the download worker has left", ModelDownloader.isBusy(model))
    }
    @After fun clean() { awaitWorker(); ModelDownloader.delete(ctx, model); ModelDownloader.partialDir(ctx, model).deleteRecursively() }

    @Test fun `a file left in the partial folder by an older run is not installed next to the verified files`() {
        serve("/seg.onnx" to first, "/emb.onnx" to second)
        val real = model.copy(files = files())
        val partial = File(ModelDownloader.partialDir(ctx, real), real.archive).apply { mkdirs() }
        File(partial, "stale-encoder.int8.onnx").writeBytes(ByteArray(10) { 9 })
        File(partial, "stale-dir").apply { mkdirs() }.let { File(it, "x").writeBytes(ByteArray(1)) }
        val done = CountDownLatch(1); var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, real, "unused", files = real.files, onState = { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() })
        assertTrue(done.await(20, TimeUnit.SECONDS)); assertEquals(DownloadState.Done, last)
        assertEquals(setOf("seg.onnx", "emb.onnx"), ModelDownloader.modelDir(ctx, real).list()!!.toSet())
        ModelDownloader.delete(ctx, real)
    }

    @Test fun `files that match their pins install as a pack`() {
        serve("/seg.onnx" to first, "/emb.onnx" to second)
        val files = files()
        // the model's own files drive completeness, so describe it the way SpeakerPack.MODEL is described
        val real = model.copy(files = files)
        val done = CountDownLatch(1); var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, real, "unused", files = files, onState = { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() })
        assertTrue(done.await(20, TimeUnit.SECONDS)); assertEquals(DownloadState.Done, last)
        assertTrue(ModelDownloader.isInstalled(ctx, real))
        assertArrayEquals(second, File(ModelDownloader.modelDir(ctx, real), "emb.onnx").readBytes())
        ModelDownloader.delete(ctx, real)
    }

    @Test fun `a file of the right size but changed bytes is refused and nothing is installed`() {
        val tampered = second.copyOf().also { it[30_000] = (it[30_000] + 1).toByte() }
        serve("/seg.onnx" to first, "/emb.onnx" to tampered)
        val state = run(files())
        assertTrue("checksum failure, got $state", state is DownloadState.Error && state.kind == DownloadFailure.CHECKSUM)
        assertFalse(ModelDownloader.modelDir(ctx, model).exists())
        assertFalse(ModelDownloader.isInstalled(ctx, model))
        assertFalse("the bad file is not kept to resume from", ModelDownloader.partialDir(ctx, model).exists())
        assertFalse(model.archive in ModelDownloader.pending(ctx))
    }

    @Test fun `a first file that changed is refused before the second is fetched`() {
        val tampered = first.copyOf().also { it[0] = (it[0] + 1).toByte() }
        serve("/seg.onnx" to tampered, "/emb.onnx" to second)
        val state = run(files())
        assertTrue(state is DownloadState.Error && state.kind == DownloadFailure.CHECKSUM)
        assertEquals("only the first file was asked for", listOf("/seg.onnx"), generateSequence { server.takeRequest(50, TimeUnit.MILLISECONDS) }.map { it.path }.toList())
        assertFalse(ModelDownloader.modelDir(ctx, model).exists())
    }

    // ---- hashing before load ----
    private fun hashed(vararg contents: ByteArray): Pair<File, List<ModelFile>> {
        val dir = File(ctx.cacheDir, "pack-verify").apply { deleteRecursively(); mkdirs() }
        val files = contents.mapIndexed { i, c -> File(dir, "f$i.onnx").writeBytes(c); ModelFile("f$i.onnx", "https://x/f$i", sha(c), c.size.toLong()) }
        return dir to files
    }

    @Test fun `verify accepts files that match their pins`() {
        val (dir, files) = hashed(first, second)
        assertTrue(SpeakerPack.verify(dir, files)); dir.deleteRecursively()
    }

    @Test fun `verify refuses a changed byte, a wrong size and a missing file`() {
        val (dir, files) = hashed(first, second)
        File(dir, "f1.onnx").writeBytes(second.copyOf().also { it[100] = (it[100] + 1).toByte() })
        assertFalse("same size, one byte changed", SpeakerPack.verify(dir, files))
        File(dir, "f1.onnx").writeBytes(second.copyOf(second.size - 1)); assertFalse("short", SpeakerPack.verify(dir, files))
        File(dir, "f1.onnx").writeBytes(second); assertTrue(SpeakerPack.verify(dir, files))
        File(dir, "f0.onnx").delete(); assertFalse("missing", SpeakerPack.verify(dir, files))
        assertFalse("an empty list is not a pack", SpeakerPack.verify(dir, emptyList())); dir.deleteRecursively()
    }

    @Test fun `verify stops when cancelled`() {
        val (dir, files) = hashed(first, second)
        assertFalse(SpeakerPack.verify(dir, files, cancelled = { true })); dir.deleteRecursively()
    }

    @Test fun `the speaker job hashes the pack first and never builds the model from a file that does not match`() {
        val built = java.util.concurrent.atomic.AtomicInteger()
        val job = SpeakerJob({ _, _ -> built.incrementAndGet(); FixtureBackend() }, { _, _ -> false })
        try { job.execute(SpeakerProtocol.Request(File("/nowhere"), 60_000, null, 1), java.io.ByteArrayInputStream(ByteArray(0)), { false }) { }; fail("expected a refusal") }
        catch (_: IllegalStateException) { }
        assertEquals(0, built.get())
        val ok = SpeakerJob({ _, _ -> built.incrementAndGet(); FixtureBackend() }, { _, _ -> true })
        ok.execute(SpeakerProtocol.Request(File("/nowhere"), 60_000, null, 1), fixturePcm(60) { 0 }, { false }) { }
        assertEquals(1, built.get())
    }
}
