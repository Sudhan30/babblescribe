package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Resume logic of the shared download engine, against a real local HTTP server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelDownloadResumeTest {
    private val server = MockWebServer()
    private val payload = ByteArray(300_000) { (it * 31 + 7).toByte() }
    private lateinit var dir: File

    @Before fun setUp() {
        server.start()
        dir = File(RuntimeEnvironment.getApplication().cacheDir, "resume-test").apply { deleteRecursively(); mkdirs() }
        ModelDownloader.backoffMs = { 0L }
    }

    @After fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
        ModelDownloader.backoffMs = { 2000L shl (it - 1).coerceIn(0, 4) }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun url() = server.url("/file.bin").toString()
    private fun part(name: String = "file.bin") = File(dir, "$name.part")

    private fun rangeServer(honor: Boolean) = object : Dispatcher() {
        val seen = mutableListOf<String?>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val range = request.getHeader("Range")
            seen += range
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
            return if (honor && start != null) {
                if (start >= payload.size) MockResponse().setResponseCode(416)
                else MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                    .setBody(Buffer().write(payload, start, payload.size - start))
            } else MockResponse().setResponseCode(200).setBody(Buffer().write(payload))
        }
    }

    @Test fun `range honored continues the partial file and only fetches the rest`() {
        part().writeBytes(payload.copyOfRange(0, 120_000))
        val d = rangeServer(honor = true).also { server.dispatcher = it }
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {}, expectedBytes = payload.size.toLong())
        assertEquals(listOf<String?>("bytes=120000-"), d.seen)
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
        assertFalse(part().exists())
        ModelDownloader.verifySha256(File(dir, "file.bin"), sha(payload))
    }

    @Test fun `range ignored restarts from zero and still ends with the right bytes`() {
        part().writeBytes(ByteArray(120_000) { 9 }) // junk that must not survive
        val d = rangeServer(honor = false).also { server.dispatcher = it }
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {}, expectedBytes = payload.size.toLong())
        assertEquals(listOf<String?>("bytes=120000-"), d.seen)
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    @Test fun `partial larger than the expected size is dropped before any request carries a range`() {
        part().writeBytes(ByteArray(payload.size + 10))
        val d = rangeServer(honor = true).also { server.dispatcher = it }
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {}, expectedBytes = payload.size.toLong())
        assertEquals(listOf<String?>(null), d.seen)
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    @Test fun `server answering 416 for the partial restarts from zero`() {
        part().writeBytes(ByteArray(50_000))
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {})
        assertEquals("bytes=50000-", server.takeRequest().getHeader("Range"))
        assertNull(server.takeRequest().getHeader("Range"))
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    @Test fun `content range that starts elsewhere is not appended`() {
        part().writeBytes(payload.copyOfRange(0, 1000))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 500-${payload.size - 1}/${payload.size}")
            .setBody(Buffer().write(payload, 500, payload.size - 500)))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {})
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    @Test fun `a dropped connection keeps the bytes and the next call resumes`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        try {
            ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {})
            fail("expected the dropped connection to fail")
        } catch (_: IOException) { }
        val kept = part().length()
        assertTrue("some bytes are kept for the resume", kept in 1 until payload.size)
        val d = rangeServer(honor = true).also { server.dispatcher = it }
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {})
        assertEquals(listOf<String?>("bytes=$kept-"), d.seen)
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    @Test fun `a resume through a redirect keeps Range and If-Range, gets a 206 and never reports progress below what was kept (W-018)`() {
        val kept = 90_000
        part().writeBytes(payload.copyOfRange(0, kept))
        File(dir, "file.bin.part.etag").writeText("\"strong-tag\"")
        val seen = mutableListOf<Pair<String?, String?>>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/file.bin") return MockResponse().setResponseCode(302).setHeader("Location", server.url("/cdn.bin").toString())
                seen += request.getHeader("Range") to request.getHeader("If-Range")
                val start = request.getHeader("Range")!!.removePrefix("bytes=").removeSuffix("-").toInt()
                return MockResponse().setResponseCode(206).setHeader("ETag", "\"strong-tag\"")
                    .setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}").setBody(Buffer().write(payload, start, payload.size - start))
            }
        }
        val progress = mutableListOf<Float>()
        ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = { if (it is DownloadState.Downloading) progress += it.progress }, expectedBytes = payload.size.toLong())
        assertEquals(listOf<Pair<String?, String?>>("bytes=$kept-" to "\"strong-tag\""), seen)
        assertTrue(progress.isNotEmpty())
        assertTrue("progress starts at or above the kept share: ${progress.first()}", progress.all { it >= kept.toFloat() / payload.size - 0.001f })
        assertArrayEquals(payload, File(dir, "file.bin").readBytes())
    }

    // Whole engine: pinned hash, retries, cancel.
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val model = Model("Test model", "sherpa-onnx-test-resume", 1, 0, ModelArchitecture.NEMO_CTC, sha256 = "")
    private fun runEngine(files: List<ModelFile>): DownloadState {
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, "unused", files = files, networkAttempts = ModelDownloader.USER_NETWORK_ATTEMPTS, onState = {
            last = it
            if (it is DownloadState.Done || it is DownloadState.Error) done.countDown()
        })
        assertTrue("download finished", done.await(20, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 5000
        while (ModelDownloader.isBusy(model) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        return last!!
    }

    @After fun cleanModel() { ModelDownloader.delete(ctx, model); ModelDownloader.partialDir(ctx, model).deleteRecursively() }

    @Test fun `a resumed file that fails its pinned hash is deleted and the model is not installed`() {
        val partial = ModelDownloader.partialDir(ctx, model).let { File(it, model.archive).apply { mkdirs() } }
        File(partial, "model.bin.part").writeBytes(ByteArray(100_000) { 1 }) // corrupt prefix
        server.dispatcher = rangeServer(honor = true)
        val state = runEngine(listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong())))
        assertTrue(state is DownloadState.Error && state.kind == DownloadFailure.CHECKSUM)
        assertFalse(ModelDownloader.isInstalled(ctx, model))
        assertFalse("nothing is left to resume from a failed hash", ModelDownloader.partialDir(ctx, model).exists())
        assertFalse(ModelDownloader.modelDir(ctx, model).exists())
        assertFalse(model.archive in ModelDownloader.pending(ctx))
    }

    @Test fun `network loss keeps the partial file and the pending entry, then a later run resumes with a range`() {
        val file = ModelFile("model.bin", url(), sha(payload), payload.size.toLong())
        repeat(6) {
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        }
        val state = runEngine(listOf(file))
        assertTrue(state is DownloadState.Error && state.kind == DownloadFailure.NETWORK)
        val kept = File(ModelDownloader.partialDir(ctx, model), "${model.archive}/model.bin.part").length()
        assertTrue("partial bytes survive a network failure", kept > 0)
        repeat(6) { server.takeRequest() }
        val d = rangeServer(honor = true).also { server.dispatcher = it }
        runEngine(listOf(file)) // not installable (no real model files) but must have resumed
        assertEquals(listOf<String?>("bytes=$kept-"), d.seen.take(1))
    }

    @Test fun `cancel stops the transfer and deletes the partial file`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong())), onState = {
            last = it
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
            if (it is DownloadState.Done || it is DownloadState.Error) done.countDown()
        })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        ModelDownloader.cancel(model)
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue((last as DownloadState.Error).kind == DownloadFailure.CANCELLED)
        val deadline = System.currentTimeMillis() + 5000
        while (ModelDownloader.isBusy(model) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(ModelDownloader.partialDir(ctx, model).exists())
        assertFalse(model.archive in ModelDownloader.pending(ctx))
    }

    @Test fun `pausing keeps the partial file and the pending entry and reports no error`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        val errors = mutableListOf<DownloadState>()
        // register the pending entry the way download() does
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf(model.archive)).commit()
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong())), onState = {
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
            if (it is DownloadState.Error) errors += it
        })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        ModelDownloader.pauseAll()
        val deadline = System.currentTimeMillis() + 5000
        while (ModelDownloader.isBusy(model) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(errors.isEmpty())
        assertTrue(File(ModelDownloader.partialDir(ctx, model), "${model.archive}/model.bin.part").length() > 0)
        assertTrue(model.archive in ModelDownloader.pending(ctx))
    }

    // -- audit follow ups --

    private fun tarBz2(vararg files: Pair<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(out)).use { tar ->
            for ((name, value) in files) {
                val b = value.toByteArray()
                tar.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry(name).apply { size = b.size.toLong() })
                tar.write(b); tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    private fun waitIdle() {
        val end = System.currentTimeMillis() + 30_000
        while (ModelDownloader.isBusy(model) && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    @Test fun `archive download resumes with a range, checks the pinned hash and installs`() {
        val archive = tarBz2("${model.archive}/base-tokens.txt" to "a 0", "${model.archive}/base-encoder.int8.onnx" to "encoder " + "x".repeat(5000),
            "${model.archive}/base-decoder.int8.onnx" to "decoder")
        val cut = archive.size / 2
        File(ModelDownloader.partialDir(ctx, model), "${model.archive}.tar.bz2.part").apply { parentFile!!.mkdirs(); writeBytes(archive.copyOfRange(0, cut)) }
        val seen = mutableListOf<String?>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.getHeader("Range")
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $cut-${archive.size - 1}/${archive.size}")
                    .setBody(Buffer().write(archive, cut, archive.size - cut))
            }
        }
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, url(), sha(archive)) { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS)); waitIdle()
        assertEquals(DownloadState.Done, last)
        assertEquals(listOf<String?>("bytes=$cut-"), seen)
        assertTrue(ModelDownloader.isInstalled(ctx, model))
        assertFalse(ModelDownloader.partialDir(ctx, model).exists())
    }

    @Test fun `archive whose resumed bytes fail the pinned hash is deleted`() {
        val archive = tarBz2("${model.archive}/base-tokens.txt" to "a 0")
        File(ModelDownloader.partialDir(ctx, model), "${model.archive}.tar.bz2.part").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(10) { 7 }) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-${archive.size - 1}/${archive.size}").setBody(Buffer().write(archive, 10, archive.size - 10))
        }
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, url(), sha(archive)) { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS)); waitIdle()
        assertEquals(DownloadFailure.CHECKSUM, (last as DownloadState.Error).kind)
        assertFalse(ModelDownloader.isInstalled(ctx, model))
        assertFalse(ModelDownloader.partialDir(ctx, model).exists())
    }

    @Test fun `a 206 longer than the pinned size is cut off before it can fill the disk`() {
        part().writeBytes(payload.copyOfRange(0, 1000))
        val big = ByteArray(payload.size * 3) { 5 }
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 1000-${big.size - 1}/${big.size}")
            .setBody(Buffer().write(big, 1000, big.size - 1000)))
        try {
            ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {}, expectedBytes = payload.size.toLong())
            fail("expected the oversize response to be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("more than"))
        }
        assertTrue("never wrote past the pinned size", part().length() <= payload.size)
        assertFalse(File(dir, "file.bin").exists())
    }

    @Test fun `a server that keeps answering 206 from the wrong place stops after a bounded number of restarts`() {
        part().writeBytes(payload.copyOfRange(0, 100))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 7-${payload.size - 1}/${payload.size}").setBody(Buffer().write(payload, 7, payload.size - 7))
        }
        try {
            ModelDownloader.downloadFile(url(), File(dir, "file.bin"), onState = {})
            fail("expected the restart bound")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("could not resume"))
        }
        assertEquals(3, server.requestCount)
    }

    @Test fun `a 404 is not retried`() {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404) }
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong())),
            networkAttempts = ModelDownloader.USER_NETWORK_ATTEMPTS) { last = it; if (it is DownloadState.Error) done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS)); waitIdle()
        assertEquals(1, server.requestCount)
        assertEquals(DownloadFailure.NETWORK, (last as DownloadState.Error).kind)
    }

    @Test fun `a pending entry for an unknown model is dropped when the host resumes`() {
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf("sherpa-onnx-not-in-the-catalog")).commit()
        ModelDownloader.resumePending(ctx)
        assertTrue(ModelDownloader.pending(ctx).isEmpty())
    }

    @Test fun `pausing publishes Paused and cancelling afterwards clears the pending entry, the partial files and the state`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf(model.archive)).commit()
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong()))) {
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        ModelDownloader.pauseAll(); waitIdle()
        assertEquals(DownloadState.Paused, ModelDownloader.state(model))
        assertTrue(model.archive in ModelDownloader.pending(ctx))
        ModelDownloader.cancel(model, ctx) // no live job: this is the Cancel button on a paused row
        val st = ModelDownloader.state(model) as DownloadState.Error
        assertEquals(DownloadFailure.CANCELLED, st.kind)
        assertFalse(model.archive in ModelDownloader.pending(ctx))
        assertFalse(ModelDownloader.partialDir(ctx, model).exists())
    }

    /**
     * The leaving thread is held inside its own exit by a latch, so the restart overlaps with it on every run: nothing here depends
     * on how the scheduler orders the two threads. The first run's state callback runs on its engine thread, so blocking in it
     * (on Paused) keeps that thread registered and paused, exactly the "still leaving" moment.
     */
    @Test fun `a restart right after a pause takes over from the leaving thread`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        val leaving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val file = ModelFile("model.bin", url(), sha(payload), payload.size.toLong())
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(file)) {
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
            if (it is DownloadState.Paused) { leaving.countDown(); release.await(30, TimeUnit.SECONDS) }
        }
        assertTrue(started.await(30, TimeUnit.SECONDS))
        server.dispatcher = rangeServer(honor = true)
        ModelDownloader.pauseAll()
        assertTrue("the old thread reached its exit", leaving.await(30, TimeUnit.SECONDS))
        assertTrue("the old thread is still registered", ModelDownloader.isBusy(model))
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        assertTrue("the restart takes the old run's place", ModelDownloader.startDownload(ctx, model, "unused", files = listOf(file)) {
            last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown()
        })
        // The restart starts from the bytes the paused run kept, not from a flash of 0%.
        val restarted = ModelDownloader.state(model)
        assertTrue("the restart's own state replaced the old Paused: $restarted", restarted is DownloadState.Downloading && restarted.progress > 0f)
        assertEquals("the restarted run has not touched the server while the old thread is still leaving", 1, server.requestCount)
        release.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS)); waitIdle()
        assertTrue("the restart ran to its own end", last is DownloadState.Error || last is DownloadState.Done)
        assertEquals("then it made its own request", 2, server.requestCount)
        assertFalse("a late Paused from the leaving thread must not replace the new run's state", ModelDownloader.state(model) is DownloadState.Paused)
    }

    @Test fun `partials that nothing owns are removed after a week, owned ones stay`() {
        val stale = File(ModelDownloader.partialDir(ctx, model), "x.part").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(10)) }
        val other = MODEL_CATALOG.first { it.archive != model.archive }
        val owned = File(ModelDownloader.partialDir(ctx, other), "y.part").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(10)) }
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf(other.archive)).commit()
        ModelDownloader.cleanStalePartials(ctx, now = System.currentTimeMillis() + 8L * 24 * 3600 * 1000)
        assertFalse(stale.exists())
        assertTrue(owned.exists())
        ModelDownloader.cleanStalePartials(ctx) // fresh partials are never touched
        assertTrue(owned.exists())
        ModelDownloader.delete(ctx, other); ctx.getSharedPreferences("model_downloads", 0).edit().clear().commit()
    }

    @Test fun `the notification cancel receiver cancels a live download and ignores other actions`() {
        val real = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" } // the receiver only knows catalog models
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, real, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong()))) {
            last = it
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
            if (it is DownloadState.Error) done.countDown()
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val receiver = ModelDownloadCancelReceiver()
        receiver.onReceive(ctx, android.content.Intent("something.else").putExtra(ModelDownloadCancelReceiver.EXTRA_ARCHIVE, real.archive))
        assertTrue("another action cancels nothing", ModelDownloader.isBusy(real))
        receiver.onReceive(ctx, android.content.Intent(ModelDownloadCancelReceiver.ACTION_CANCEL).putExtra(ModelDownloadCancelReceiver.EXTRA_ARCHIVE, real.archive))
        assertTrue(done.await(10, TimeUnit.SECONDS))
        val end = System.currentTimeMillis() + 5000
        while (ModelDownloader.isBusy(real) && System.currentTimeMillis() < end) Thread.sleep(10)
        assertEquals("$last", DownloadFailure.CANCELLED, (last as DownloadState.Error).kind)
        ModelDownloader.delete(ctx, real)
    }

    // -- handover and cancel races --

    @Test fun `hashing stops at the next buffer when the run is cancelled or paused and keeps the file`() {
        val f = File(dir, "big.bin").apply { writeBytes(ByteArray(2_000_000) { 1 }) }
        var calls = 0
        try {
            ModelDownloader.verifySha256(f, sha(ByteArray(0))) { calls++; if (calls == 3) throw IOException("Download cancelled") }
            fail("expected the cancel to stop the hash")
        } catch (e: IOException) { assertEquals("Download cancelled", e.message) }
        assertEquals("stopped on the third buffer, not after reading all ~31", 3, calls)
        assertTrue("an interrupted hash is not a mismatch: the file stays", f.exists())
        // and a normal run still checks every buffer and still rejects a wrong hash
        var all = 0
        try { ModelDownloader.verifySha256(f, "0".repeat(64)) { all++ } } catch (_: IOException) { }
        assertTrue(all > 20)
        assertFalse("a real mismatch still deletes the file", f.exists())
    }

    @Test fun `a restart waits for the old thread to be fully gone, however long it takes`() {
        val old = Thread { Thread.sleep(5_600) } // longer than the old five second cap
        old.start()
        val t0 = System.nanoTime()
        ModelDownloader.awaitExit(old)
        val waitedMs = (System.nanoTime() - t0) / 1_000_000
        assertFalse(old.isAlive)
        assertTrue("waited $waitedMs ms", waitedMs >= 5_500)
        ModelDownloader.awaitExit(null) // nothing to wait for
    }

    @Test fun `a resume that lost the race to a cancel starts nothing`() {
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf(model.archive)).commit()
        // The resume read the pending list, then a cancel cleared the entry before the resume could register its run.
        val lock = ModelDownloader.lockFor(model.archive)
        var started: Boolean? = null
        val resume = Thread { started = ModelDownloader.startDownload(ctx, model, "unused", onlyIfPending = true) }
        synchronized(lock) {
            resume.start()
            val end = System.currentTimeMillis() + 5000
            while (resume.state != Thread.State.BLOCKED && System.currentTimeMillis() < end) Thread.sleep(5)
            assertEquals("the resume waits on the model lock", Thread.State.BLOCKED, resume.state)
            ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", emptySet()).commit() // the cancel wins
        }
        resume.join(5000)
        assertEquals(false, started)
        assertFalse(ModelDownloader.isBusy(model))
        assertFalse("no files were created for a cancelled download", ModelDownloader.partialDir(ctx, model).exists())
    }

    @Test fun `a cancel with no live run does not delete files under a run that registered first`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        val started = CountDownLatch(1)
        ctx.getSharedPreferences("model_downloads", 0).edit().putStringSet("pending", setOf(model.archive)).commit()
        val done = CountDownLatch(1)
        var last: DownloadState? = null
        ModelDownloader.startDownload(ctx, model, "unused", files = listOf(ModelFile("model.bin", url(), sha(payload), payload.size.toLong())), onlyIfPending = true) {
            last = it
            if (it is DownloadState.Downloading && it.progress > 0.05f) started.countDown()
            if (it is DownloadState.Done || it is DownloadState.Error) done.countDown()
        }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        ModelDownloader.cancel(model, ctx) // a run is live now: this must stop it, not wipe its folder from under it
        assertTrue(done.await(10, TimeUnit.SECONDS)); waitIdle()
        assertEquals(DownloadFailure.CANCELLED, (last as DownloadState.Error).kind)
    }

    /** A model of three small pinned files named so the loader accepts them: the folder is complete once all three are in place. */
    private fun smallModel(wrongEncoder: Boolean = false): Pair<List<ModelFile>, Map<String, ByteArray>> {
        val bytes = linkedMapOf("base-tokens.txt" to "a 0".toByteArray(), "base-encoder.int8.onnx" to "encoder".toByteArray(), "base-decoder.int8.onnx" to "decoder".toByteArray())
        val files = bytes.map { (n, b) -> ModelFile(n, server.url("/$n").toString(), sha(b), b.size.toLong()) }
        val onDisk = if (wrongEncoder) bytes + ("base-encoder.int8.onnx" to "ENCODER".toByteArray()) else bytes // same size, other bytes
        return files to onDisk
    }

    private fun place(onDisk: Map<String, ByteArray>) = onDisk.forEach { (n, b) -> File(ModelDownloader.partialDir(ctx, model), "${model.archive}/$n").apply { parentFile!!.mkdirs(); writeBytes(b) } }

    private fun runToEnd(files: List<ModelFile>): List<DownloadState> {
        val states = java.util.Collections.synchronizedList(mutableListOf<DownloadState>())
        val done = CountDownLatch(1)
        ModelDownloader.startDownload(ctx, model, "unused", files = files) { states += it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() }
        assertTrue(done.await(30, TimeUnit.SECONDS)); waitIdle()
        return states.toList()
    }

    @Test fun `kept verified files are hashed under Extracting, the first progress is not 0 percent and the run ends Done`() {
        val (files, onDisk) = smallModel(); place(onDisk)
        val seen = runToEnd(files)
        val first = seen.first()
        assertTrue("the first state carries the kept bytes: $first", first is DownloadState.Downloading && first.progress > 0f)
        assertTrue("hashing the kept files shows as Extracting: $seen", seen.any { it is DownloadState.Extracting })
        assertEquals(DownloadState.Done, seen.last())
        assertTrue(ModelDownloader.isInstalled(ctx, model))
        assertEquals("the kept files needed no request", 0, server.requestCount)
    }

    @Test fun `a kept file of the right size but the wrong bytes fails its checksum and leaves no partial folder`() {
        val (files, onDisk) = smallModel(wrongEncoder = true); place(onDisk)
        val last = runToEnd(files).last()
        assertTrue("$last", last is DownloadState.Error && last.kind == DownloadFailure.CHECKSUM)
        assertFalse("a checksum failure starts again from nothing", ModelDownloader.partialDir(ctx, model).exists())
        assertFalse(ModelDownloader.isInstalled(ctx, model))
    }

    @Test fun `only bytes this run will reuse count, and leftovers it never reads are deleted`() {
        val (files, onDisk) = smallModel()
        val dl = ModelDownloader.partialDir(ctx, model).apply { deleteRecursively(); mkdirs() }
        place(onDisk)
        val reusable = files.sumOf { it.bytes }
        File(dl, "${model.archive}/old-name.bin").writeBytes(ByteArray(5000))          // a file an older pin named
        File(dl, "${model.archive}/base-tokens.txt.part").writeBytes(ByteArray(9000))   // a partial far larger than its pin
        File(dl, "stray/leftover").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(7000)) }
        assertEquals("each counts at most its pinned size, strangers count for nothing", reusable + files.first { it.name == "base-tokens.txt" }.bytes, ModelDownloader.reusableBytes(dl, model, files))
        ModelDownloader.pruneLeftovers(dl, model, files)
        assertFalse(File(dl, "${model.archive}/old-name.bin").exists()); assertFalse(File(dl, "stray").exists())
        assertTrue(File(dl, "${model.archive}/base-encoder.int8.onnx").exists())
        assertEquals(0L, ModelDownloader.reusableBytes(File(dl, "missing"), model, files))
    }

    @Test fun `reusable bytes count as free space and the formula is unchanged`() {
        val big = MODEL_CATALOG.first { it.files.isNotEmpty() }
        val need = ModelDownloader.requiredBytes(big)
        val dl = File(ctx.cacheDir, "partial-space").apply { deleteRecursively() }
        val first = big.files.first()
        File(dl, "${big.archive}/${first.name}.part").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1500)) }
        assertEquals(1500L, ModelDownloader.reusableBytes(dl, big))
        assertFalse(ModelDownloader.hasSpace(need - 1000, big))
        assertTrue("1500 reusable bytes make up the gap", ModelDownloader.hasSpace(need - 1000 + ModelDownloader.reusableBytes(dl, big), big))
        dl.deleteRecursively()
    }

    @Test fun `initial progress is the kept bytes over the whole size, never 100 percent`() {
        val m = MODEL_CATALOG.first { it.files.isNotEmpty() }
        val total = m.files.sumOf { it.bytes }
        assertEquals(0f, ModelDownloader.initialProgress(m, 0L), 0f)
        assertEquals(0.5f, ModelDownloader.initialProgress(m, total / 2), 0.001f)
        assertEquals(0.99f, ModelDownloader.initialProgress(m, total * 2), 0f)
    }

    @Test fun `the notification counts a queued second language model as waiting`() {
        ModelDownloader.clearQueued(ctx)
        assertEquals(0, ModelDownloader.waitingCount(ctx))
        val second = MODEL_CATALOG.last { it.archive != model.archive }
        ctx.appPrefs().edit().putString(ModelDownloader.QUEUED_KEY, "${model.archive}|${second.archive}").commit()
        assertEquals("the second model has not started, it still counts", 1, ModelDownloader.waitingCount(ctx))
        ModelDownloader.clearQueued(ctx)
    }
}
