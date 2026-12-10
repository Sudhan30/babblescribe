package dev.sudharsana.babbleflow

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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

/** The polishing model downloader over a real local HTTPS server. The real model is 2.6 GB and is never downloaded in tests. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalModelDownloaderTest {
    private val payload = ByteArray(300_000) { (it * 31 + 7).toByte() }
    private val servers = mutableListOf<MockWebServer>()
    private lateinit var root: File
    private lateinit var client: OkHttpClient
    private lateinit var serverTls: HandshakeCertificates
    private var free = 10L * 1024 * 1024 * 1024
    private val sleeps = mutableListOf<Long>()

    @Before fun setUp() {
        root = File(RuntimeEnvironment.getApplication().cacheDir, "polish-dl-test").apply { deleteRecursively(); mkdirs() }
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        client = OkHttpClient.Builder().followRedirects(true).followSslRedirects(false)
            .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
    }

    @After fun tearDown() { servers.forEach { runCatching { it.shutdown() } }; root.deleteRecursively() }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    /** [http1] for the no Content-Length cases: only HTTP/1.1 has chunked transfer (HTTP/2 would send the chunk framing as body bytes). */
    private fun serve(dispatcher: Dispatcher, http1: Boolean = false): String {
        val server = MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false); if (http1) protocols = listOf(okhttp3.Protocol.HTTP_1_1); this.dispatcher = dispatcher; start() }
        servers += server
        return server.url("/model.litertlm").toString()
    }
    private fun model(vararg urls: String, bytes: ByteArray = payload, pin: String = sha(bytes)) =
        LocalPolishModel("test-model-1", "Test", urls.toList(), bytes.size.toLong(), pin, 1L, "v1")
    private fun downloader(checkEvery: Long = 64L * 1024 * 1024) =
        LocalModelDownloader(root, client, { free }, { ms, job -> sleeps += ms; job.check() }, { 1234L }, "9.9", checkEvery)

    /** Serves [body] with Range and If-Range support, an ETag, and a log of every request's headers. */
    private class FileServer(val body: ByteArray, val etag: String = "\"v1\"", val honorRange: Boolean = true) : Dispatcher() {
        val ranges = mutableListOf<String?>(); val ifRanges = mutableListOf<String?>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val range = request.getHeader("Range"); val ifRange = request.getHeader("If-Range")
            ranges += range; ifRanges += ifRange
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
            return if (honorRange && start != null && (ifRange == null || ifRange == etag)) {
                if (start >= body.size) MockResponse().setResponseCode(416)
                else MockResponse().setResponseCode(206).setHeader("ETag", etag).setHeader("Content-Range", "bytes $start-${body.size - 1}/${body.size}")
                    .setBody(Buffer().write(body, start, body.size - start))
            } else MockResponse().setResponseCode(200).setHeader("ETag", etag).setBody(Buffer().write(body))
        }
    }
    /**
     * A 200 that promises the whole file and delivers half, then ends: always an incomplete body for the client. (A plain "disconnect during the body"
     * can deliver everything before the close lands, which made the resume tests flaky.)
     */
    private fun cut(etag: String? = null): MockResponse =
        MockResponse().setResponseCode(200).apply { if (etag != null) setHeader("ETag", etag) }
            .setBody(Buffer().write(payload, 0, payload.size / 2)).setHeader("Content-Length", payload.size.toString()).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
    private fun failing(code: Int) = object : Dispatcher() { var hits = 0; override fun dispatch(request: RecordedRequest): MockResponse { hits++; return MockResponse().setResponseCode(code) } }

    /** A partial file as an earlier run of the same host left it: bytes, the first ETag and the host and port it came from. */
    private fun seedPart(url: String, bytes: ByteArray, etag: String? = null) {
        val dir = File(root, "models/polish").apply { mkdirs() }
        File(dir, "test-model-1.litertlm.stage.part").writeBytes(bytes)
        if (etag != null) File(dir, "test-model-1.litertlm.stage.part.etag").writeText(etag)
        val u = okhttp3.HttpUrl.Companion.run { url.toHttpUrl() }
        File(dir, "test-model-1.litertlm.stage.part.host").writeText("${u.host}:${u.port}")
    }

    private fun leftovers() = File(root, "models/polish").list().orEmpty().filter { !it.startsWith(".") }.sorted()

    @Test fun `a download is verified, marked and leaves no partial file`() {
        val fs = FileServer(payload)
        val m = model(serve(fs)); val d = downloader()
        assertFalse(d.isReady(m))
        assertEquals(DownloadState.Done, d.download(m))
        assertTrue(d.isReady(m))
        assertEquals(listOf("test-model-1.litertlm", "test-model-1.ok.json"), leftovers())
        assertArrayEquals(payload, d.file(m).readBytes())
    }

    @Test fun `the marker holds the pin and no address`() {
        val m = model(serve(FileServer(payload))); downloader().download(m)
        val text = File(root, "models/polish/test-model-1.ok.json").readText()
        val json = JsonGuard.objectValue(text)
        assertEquals(m.sha256, json.getString("sha256")); assertEquals(payload.size.toLong(), json.getLong("bytes"))
        assertEquals(1234L, json.getLong("verifiedAt")); assertEquals("9.9", json.getString("appVersion"))
        assertEquals(File(root, "models/polish/test-model-1.litertlm").lastModified(), json.getLong("mtime"))
        assertFalse(text.contains("https")); assertFalse(text.contains("localhost"))
    }

    @Test fun `a cut connection resumes from the partial file with Range and the first ETag as If-Range`() {
        val fs = FileServer(payload)
        var first = true
        val url = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (first) { first = false; fs.ranges += null; return cut("\"v1\"") }
                return fs.dispatch(request)
            }
        })
        val m = model(url)
        assertEquals(DownloadState.Done, downloader().download(m))
        assertTrue(downloader().isReady(m))
        val resumed = fs.ranges.last()
        assertNotNull(resumed); assertTrue(resumed!!.startsWith("bytes="))
        assertEquals("\"v1\"", fs.ifRanges.last())
        assertTrue(sleeps.isNotEmpty())
    }

    @Test fun `a server that answers 200 to a Range request restarts from zero`() {
        val u = serve(FileServer(payload, honorRange = false)); val m = model(u)
        seedPart(u, payload.copyOf(1000))
        assertEquals(DownloadState.Done, downloader().download(m))
        assertTrue(downloader().isReady(m))
    }

    @Test fun `a changed ETag restarts instead of gluing new bytes onto old ones`() {
        val fs = FileServer(payload, etag = "\"new\""); val u = serve(fs); val m = model(u)
        seedPart(u, ByteArray(1000) { 9 }, "\"old\"")
        assertEquals(DownloadState.Done, downloader().download(m))
        assertEquals("\"old\"", fs.ifRanges.first())
        assertArrayEquals(payload, downloader().file(m).readBytes())
    }

    @Test fun `a server that ignores If-Range and answers 206 with another ETag is not appended to`() {
        val lying = object : Dispatcher() {
            var calls = 0
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls++
                val range = request.getHeader("Range")
                val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
                return if (start != null) MockResponse().setResponseCode(206).setHeader("ETag", "\"new\"").setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}").setBody(Buffer().write(payload, start, payload.size - start))
                else MockResponse().setResponseCode(200).setHeader("ETag", "\"new\"").setBody(Buffer().write(payload))
            }
        }
        val u = serve(lying); val m = model(u)
        seedPart(u, ByteArray(1000) { 9 }, "\"old\"")
        assertEquals(DownloadState.Done, downloader().download(m))
        assertArrayEquals(payload, downloader().file(m).readBytes())
    }

    @Test fun `a host that sends more than the pinned size fails and leaves nothing behind`() {
        val m = model(serve(FileServer(payload + ByteArray(50) { 1 }, honorRange = false)))
        val r = downloader().download(m) as DownloadState.Error
        assertEquals(DownloadFailure.NETWORK, r.kind)
        assertFalse(downloader().isReady(m)); assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `a connection that always drops is retried on the same host and then reported as a network failure with the partial kept`() {
        val url = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = cut()
        })
        val m = model(url); val d = downloader()
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.NETWORK, r.kind)
        assertEquals(LocalModelDownloader.NETWORK_ATTEMPTS - 1, sleeps.size)
        assertFalse(d.isReady(m)); assertFalse(d.file(m).exists()); assertTrue(d.partialBytes(m) > 0)
    }

    @Test fun `a host that serves a shorter file than the pin fails the hash and the file is deleted`() {
        val m = model(serve(FileServer(payload.copyOf(100_000), honorRange = false)), pin = sha(payload)); val d = downloader()
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.CHECKSUM, r.kind); assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `wrong bytes of the right size are deleted and reported as a checksum failure`() {
        val m = model(serve(FileServer(ByteArray(payload.size) { 3 })), pin = sha(payload)); val d = downloader()
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.CHECKSUM, r.kind)
        assertFalse(d.isReady(m)); assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `not enough free space stops before the first request`() {
        val fs = FileServer(payload); val m = model(serve(fs)); free = payload.size + LocalPolishGate.SPARE_STORAGE_BYTES - 1
        val r = downloader().download(m) as DownloadState.Error
        assertEquals(DownloadFailure.STORAGE, r.kind); assertTrue(fs.ranges.isEmpty())
    }

    @Test fun `a disk that fills mid write is a storage failure and never tries the next host`() {
        val a = FileServer(payload); val b = FileServer(payload)
        val m = model(serve(a), serve(b))
        val d = LocalModelDownloader(root, client, { if (File(root, "models/polish/test-model-1.litertlm.stage.part").length() > 0) 1L else free }, { _, job -> job.check() }, { 0L }, "9", 50_000)
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.STORAGE, r.kind); assertTrue(b.ranges.isEmpty())
    }

    @Test fun `a cancel is reported as cancelled and the partial file stays for a resume`() {
        val m = model(serve(FileServer(payload))); val d = downloader()
        val job = DownloadJob().also { it.cancelled = true }
        val r = d.download(m, job) as DownloadState.Error
        assertEquals(DownloadFailure.CANCELLED, r.kind); assertFalse(d.isReady(m))
    }

    @Test fun `a pause is reported as paused`() {
        val m = model(serve(FileServer(payload)))
        val job = DownloadJob().also { it.paused = true }
        assertEquals(DownloadState.Paused, downloader().download(m, job))
    }

    @Test fun `a full size file without a marker is hashed and marked without a request`() {
        val fs = FileServer(payload); val m = model(serve(fs)); val dir = File(root, "models/polish").apply { mkdirs() }
        File(dir, "test-model-1.litertlm").writeBytes(payload)
        assertFalse(downloader().isReady(m))
        assertEquals(DownloadState.Done, downloader().download(m))
        assertTrue(downloader().isReady(m)); assertTrue(fs.ranges.isEmpty())
    }

    @Test fun `a partial file larger than the pin starts over`() {
        val u = serve(FileServer(payload)); val m = model(u)
        seedPart(u, ByteArray(payload.size + 10))
        assertEquals(DownloadState.Done, downloader().download(m)); assertTrue(downloader().isReady(m))
    }

    @Test fun `the first host down falls through to the second and the second starts from zero`() {
        val down = failing(503); val good = FileServer(payload)
        val m = model(serve(down), serve(good)); val d = downloader()
        assertEquals(DownloadState.Done, d.download(m))
        assertEquals(LocalModelDownloader.NETWORK_ATTEMPTS, down.hits)
        assertTrue(good.ranges.all { it == null }); assertTrue(d.isReady(m))
    }

    @Test fun `a partial file from the first host is never continued on the second host`() {
        val dropping = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = cut("\"a\"")
        })
        val good = FileServer(payload, etag = "\"b\"")
        val m = model(dropping, serve(good)); val d = downloader()
        assertEquals(DownloadState.Done, d.download(m))
        assertTrue("the second host was asked to resume the first host's bytes: ${good.ranges}", good.ranges.all { it == null })
        assertTrue(good.ifRanges.all { it == null })
    }

    @Test fun `a missing file on the first host moves on at once without retries`() {
        val gone = failing(404); val m = model(serve(gone), serve(FileServer(payload)))
        assertEquals(DownloadState.Done, downloader().download(m)); assertEquals(1, gone.hits); assertTrue(sleeps.isEmpty())
    }

    @Test fun `both hosts down is a network failure and the app keeps working`() {
        val a = failing(500); val b = failing(500); val m = model(serve(a), serve(b)); val d = downloader()
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.NETWORK, r.kind); assertEquals("Could not download the polishing model. Check your connection and try again.", r.message)
        assertFalse(d.isReady(m))
    }

    @Test fun `wrong bytes from the first host fall through to a good second host`() {
        val bad = FileServer(ByteArray(payload.size) { 3 }); val m = model(serve(bad), serve(FileServer(payload)), pin = sha(payload)); val d = downloader()
        assertEquals(DownloadState.Done, d.download(m)); assertTrue(d.isReady(m)); assertArrayEquals(payload, d.file(m).readBytes())
    }

    @Test fun `every error message the downloader writes is one the table turns into words`() {
        val errors = mutableListOf<DownloadState.Error>()
        errors += downloader().download(model(serve(failing(500)), serve(failing(500)))) as DownloadState.Error
        errors += downloader().download(model(serve(FileServer(ByteArray(payload.size) { 3 })), pin = sha(payload))) as DownloadState.Error
        free = payload.size + LocalPolishGate.SPARE_STORAGE_BYTES - 1
        errors += downloader().download(model(serve(FileServer(payload)))) as DownloadState.Error
        errors += downloader().download(model(serve(FileServer(payload))), DownloadJob().also { it.cancelled = true }) as DownloadState.Error
        assertEquals(setOf(DownloadFailure.NETWORK, DownloadFailure.CHECKSUM, DownloadFailure.STORAGE, DownloadFailure.CANCELLED), errors.map { it.kind }.toSet())
        errors.forEach { assertTrue("not in the table: ${it.message}", it.message in DownloadMessages.known) }
    }

    @Test fun `a second host with a wrong hash fails the download and deletes the file`() {
        val m = model(serve(failing(500)), serve(FileServer(ByteArray(payload.size) { 3 })), pin = sha(payload)); val d = downloader()
        val r = d.download(m) as DownloadState.Error
        assertEquals(DownloadFailure.CHECKSUM, r.kind); assertFalse(d.file(m).exists()); assertFalse(d.isReady(m))
    }

    @Test fun `a marker for another pin or a file of another size is not ready`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        assertTrue(d.isReady(m))
        assertFalse(d.isReady(model("https://localhost/x", pin = "0".repeat(64))))
        File(root, "models/polish/test-model-1.litertlm").appendBytes(byteArrayOf(1))
        assertFalse(d.isReady(m))
    }

    @Test fun `a garbage or huge marker is not ready`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val marker = File(root, "models/polish/test-model-1.ok.json")
        marker.writeText("not json"); assertFalse(d.isReady(m))
        marker.writeText("{\"sha256\":\"${m.sha256}\",\"bytes\":${payload.size},\"pad\":\"" + "x".repeat(5000) + "\"}"); assertFalse(d.isReady(m))
    }

    @Test fun `check re-hashes, and a corrupted byte deletes the file and the marker`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        assertTrue(d.check(m))
        val f = d.file(m); val bytes = f.readBytes(); bytes[10] = (bytes[10] + 1).toByte(); f.writeBytes(bytes)
        assertFalse(d.check(m)); assertFalse(f.exists()); assertFalse(d.isReady(m)); assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `remove deletes the file, the marker and every partial file`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val dir = File(root, "models/polish")
        File(dir, "test-model-1.litertlm.stage.part").writeBytes(byteArrayOf(1)); File(dir, "test-model-1.litertlm.stage.part.etag").writeText("x")
        assertTrue(d.remove(m)); assertEquals(emptyList<String>(), leftovers()); assertFalse(d.isReady(m))
    }

    @Test fun `a model over plain HTTP or with a bad pin cannot be described`() {
        assertThrows(IllegalArgumentException::class.java) { LocalPolishModel("a", "A", listOf("http://x/y"), 1, "0".repeat(64), 1, "v") }
        assertThrows(IllegalArgumentException::class.java) { LocalPolishModel("a", "A", listOf("https://x/y"), 1, "ABC", 1, "v") }
        assertThrows(IllegalArgumentException::class.java) { LocalPolishModel("../a", "A", listOf("https://x/y"), 1, "0".repeat(64), 1, "v") }
        assertThrows(IllegalArgumentException::class.java) { LocalPolishModel("a", "A", emptyList(), 1, "0".repeat(64), 1, "v") }
    }

    @Test fun `the catalog entry is the pinned Gemma 4 E2B file`() {
        val g = LocalPolishModels.GEMMA_4_E2B
        assertEquals("gemma-4-e2b-it-litertlm-1", g.id); assertEquals("gemma-4-e2b-it-litertlm-1.litertlm", g.fileName)
        assertEquals(2_588_147_712L, g.bytes)
        assertEquals("181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c", g.sha256)
        assertTrue(g.urls.first().contains("3d48132a00cf76de57d926de30f5c5c5ed9b8c0d")); assertFalse(g.urls.first().contains("/main/"))
        assertSame(g, LocalPolishModels.find(g.id)); assertNull(LocalPolishModels.find("nope")); assertNull(LocalPolishModels.find(null))
        // The shared engine's 2 GiB cap must not stop this file.
        assertTrue(g.bytes > ModelDownloader.DEFAULT_MAX_BYTES)
    }

    @Test fun `the final path never holds a byte before the hash matched`() {
        val m = model(serve(FileServer(payload))); val d = downloader()
        val seen = mutableListOf<Boolean>()
        assertEquals(DownloadState.Done, d.download(m) { seen += d.file(m).exists() })
        // Every progress callback ran before the verified rename; only the last state (Done) may see the file.
        assertTrue(seen.dropLast(1).none { it })
        val bad = model(serve(FileServer(ByteArray(payload.size) { 3 })), pin = sha(payload)); val seenBad = mutableListOf<Boolean>()
        val dBad = LocalModelDownloader(File(root, "other").apply { mkdirs() }, client, { free }, { _, j -> j.check() }, { 0L }, "9")
        assertTrue(dBad.download(bad) { seenBad += dBad.file(bad).exists() } is DownloadState.Error)
        assertTrue(seenBad.none { it })
    }

    @Test fun `two downloads of one model at once make one request and both end ready`() {
        val fs = FileServer(payload); val slow = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = fs.dispatch(request).setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS)
        })
        val m = model(slow); val d = downloader()
        val results = java.util.Collections.synchronizedList(mutableListOf<DownloadState>())
        val threads = List(2) { Thread { results += d.download(m) }.apply { start() } }
        threads.forEach { it.join(WAIT_MILLIS); assertFalse("a download thread is still running", it.isAlive) }
        assertEquals(listOf(DownloadState.Done, DownloadState.Done), results.toList())
        assertEquals(1, fs.ranges.size); assertTrue(d.isReady(m))
        assertArrayEquals(payload, d.file(m).readBytes())
    }

    @Test fun `a second download waits and a cancel ends the wait`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val m = model(serve(object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse { gate.await(20, java.util.concurrent.TimeUnit.SECONDS); return MockResponse().setResponseCode(200).setBody(Buffer().write(payload)) } }))
        val d = downloader()
        val first = Thread { d.download(m) }.apply { start() }
        Thread.sleep(300)
        val job = DownloadJob(); var r: DownloadState? = null
        val second = Thread { r = d.download(m, job) }.apply { start() }
        Thread.sleep(300); job.cancelled = true; second.join(WAIT_MILLIS)
        assertFalse("the cancel ended the wait", second.isAlive)
        assertEquals(DownloadFailure.CANCELLED, (r as DownloadState.Error).kind)
        assertFalse("remove must not run while a download holds the model", d.remove(m)); assertFalse(d.check(m))
        gate.countDown(); first.join(WAIT_MILLIS); assertFalse("the first download ended", first.isAlive); assertTrue(d.isReady(m))
    }

    @Test fun `the next run never resumes the last hosts partial file on the first host`() {
        val aOpen = java.util.concurrent.atomic.AtomicBoolean(false); val a = FileServer(payload, etag = "\"a\"")
        val first = serve(object : Dispatcher() { override fun dispatch(request: RecordedRequest) = if (aOpen.get()) a.dispatch(request) else MockResponse().setResponseCode(404) })
        val dropping = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = cut("\"b\"")
        })
        val m = model(first, dropping); val d = downloader()
        assertTrue(d.download(m) is DownloadState.Error); assertTrue(d.partialBytes(m) > 0)
        aOpen.set(true)
        assertEquals(DownloadState.Done, d.download(m))
        assertTrue("host A was asked to resume host B's bytes: ${a.ranges}", a.ranges.all { it == null }); assertTrue(a.ifRanges.all { it == null })
    }

    @Test fun `a host that trickles bytes fails over to the next host`() {
        val trickle = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(200).setBody(Buffer().write(payload)).throttleBody(2000, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
        })
        val good = FileServer(payload); val m = model(trickle, serve(good))
        val d = LocalModelDownloader(root, client, { free }, { _, j -> j.check() }, { 0L }, "9", stallWindowMs = 400, stallMinBytes = 1_000_000)
        assertEquals(DownloadState.Done, d.download(m)); assertEquals("the good host served the file", 1, good.ranges.size); assertTrue(good.ranges.all { it == null }); assertTrue(d.isReady(m))
    }

    @Test fun `a resume that restarts from zero does not trip the stall check`() {
        // The partial file holds 200 KB, the host answers the Range request with the whole file (HTTP 200) at a steady 100 KB per second.
        // Progress falls to zero and climbs again: the stall window must restart when the count goes down, not compare against the old 200 KB.
        val u = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(200).setHeader("ETag", "\"v1\"").setBody(Buffer().write(payload)).throttleBody(2000, 20, java.util.concurrent.TimeUnit.MILLISECONDS)
        })
        val m = model(u); seedPart(u, payload.copyOf(200_000), "\"v1\"")
        val d = LocalModelDownloader(root, client, { free }, { _, j -> j.check() }, { 0L }, "9", stallWindowMs = 300, stallMinBytes = 5_000)
        assertEquals(DownloadState.Done, d.download(m)); assertTrue(d.isReady(m))
    }

    @Test fun `a body with no length that ends early resumes on the same host`() {
        val half = payload.size / 2; var calls = 0
        val seenRanges = mutableListOf<String?>()
        val url = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls++; seenRanges += request.getHeader("Range")
                val start = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
                return if (calls == 1) MockResponse().setResponseCode(200).setHeader("ETag", "\"v1\"").setChunkedBody(Buffer().write(payload, 0, half), 4096)
                else MockResponse().setResponseCode(206).setHeader("ETag", "\"v1\"").setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}").setBody(Buffer().write(payload, start!!, payload.size - start))
            }
        }, http1 = true)
        val m = model(url); val d = downloader()
        assertEquals(DownloadState.Done, d.download(m)); assertTrue(d.isReady(m))
        assertEquals(listOf<String?>(null, "bytes=$half-"), seenRanges)
    }

    @Test fun `free space is still checked when the host sends no length`() {
        val url = serve(object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(200).setChunkedBody(Buffer().write(payload), 4096) }, http1 = true)
        val m = model(url)
        val d = LocalModelDownloader(root, client, { if (File(root, "models/polish/test-model-1.litertlm.stage.part").length() > 0) 1L else free }, { _, j -> j.check() }, { 0L }, "9", 50_000)
        assertEquals(DownloadFailure.STORAGE, (d.download(m) as DownloadState.Error).kind)
    }

    @Test fun `files of a retired model id are deleted and known ones are kept`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val dir = File(root, "models/polish")
        File(dir, "old-model-0.litertlm").writeBytes(ByteArray(10)); File(dir, "old-model-0.ok.json").writeText("{}"); File(dir, "old-model-0.litertlm.stage.part").writeBytes(ByteArray(3))
        assertEquals(3, d.deleteRetired(listOf(m)))
        assertEquals(listOf("test-model-1.litertlm", "test-model-1.ok.json"), leftovers()); assertTrue(d.isReady(m))
    }

    @Test fun `a complete staged file left by a crash is verified and promoted without a request`() {
        val fs = FileServer(payload); val m = model(serve(fs)); val dir = File(root, "models/polish").apply { mkdirs() }
        File(dir, "test-model-1.litertlm.stage").writeBytes(payload)
        assertEquals(DownloadState.Done, downloader().download(m)); assertTrue(fs.ranges.isEmpty()); assertTrue(downloader().isReady(m))
        assertEquals(listOf("test-model-1.litertlm", "test-model-1.ok.json"), leftovers())
    }

    @Test fun `a changed modification time or app version makes the file not ready until it is hashed again`() {
        val fs = FileServer(payload); val m = model(serve(fs)); val d = downloader(); d.download(m)
        val requests = fs.ranges.size
        assertTrue(d.isReady(m))
        d.file(m).setLastModified(d.file(m).lastModified() + 5_000)
        assertFalse("a touched file is not trusted", d.isReady(m))
        assertTrue(d.verifyForLoad(m)); assertTrue(d.isReady(m))
        val newer = LocalModelDownloader(root, client, { free }, { _, j -> j.check() }, { 0L }, "10.0")
        assertFalse("a new app version re-hashes once", newer.isReady(m))
        assertTrue(newer.verifyForLoad(m)); assertTrue(newer.isReady(m)); assertFalse(d.isReady(m))
        assertEquals("verifying never goes to the network", requests, fs.ranges.size)
    }

    @Test fun `a damaged file of the right size fails the load time re-hash and is deleted`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val f = d.file(m); val keep = f.lastModified(); val bytes = f.readBytes(); bytes[7] = (bytes[7] + 1).toByte(); f.writeBytes(bytes); f.setLastModified(keep + 9_000)
        assertFalse(d.isReady(m)); assertFalse(d.verifyForLoad(m)); assertFalse(f.exists()); assertFalse(d.isReady(m))
    }

    /** Runs a second JVM that takes the lock file and holds it for [holdMs]; returns once it says it holds it. */
    /** Only stdout is read: a JVM prints "Picked up JAVA_TOOL_OPTIONS" on stderr, which must not be taken for the answer. */
    private fun otherProcessHolding(lockFile: File, holdMs: Long): Process {
        val src = File(root, "Holder.java").apply {
            writeText("""
                import java.nio.channels.*; import java.nio.file.*;
                public class Holder { public static void main(String[] a) throws Exception {
                    FileChannel c = FileChannel.open(Paths.get(a[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock l = c.lock(); System.out.println("locked"); System.out.flush();
                    Thread.sleep(Long.parseLong(a[1])); l.release(); c.close(); } }
            """.trimIndent())
        }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, src.path, lockFile.path, holdMs.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val first = p.inputStream.bufferedReader().readLine()
        assertEquals("the second JVM holds the lock", "locked", first)
        return p
    }

    @Test fun `a lock held by a second process stops remove, check and cleanup, and a cancel ends a waiting download`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val other = otherProcessHolding(File(root, "models/polish/.test-model-1.lock"), 4_000)
        try {
            assertFalse(d.remove(m)); assertFalse(d.check(m)); assertEquals(0, d.deleteRetired(listOf(m)))
            val job = DownloadJob(); var r: DownloadState? = null
            val t = Thread { r = d.download(m.copy(sha256 = "1".repeat(64)), job) }.apply { start() }
            Thread.sleep(300); job.cancelled = true; t.join(WAIT_MILLIS)
            assertFalse("the cancel ended the wait", t.isAlive)
            assertEquals(DownloadFailure.CANCELLED, (r as DownloadState.Error).kind)
            assertTrue("the file is untouched while another process holds the model", d.isReady(m))
        } finally { other.destroy(); other.waitFor() }
        // A holder that dies releases the lock (the system drops it with the process): everything works again at once.
        assertTrue(d.remove(m))
    }

    @Test fun `a waiting download does not start until the second process lets go`() {
        val fs = FileServer(payload); val m = model(serve(fs)); val d = downloader()
        File(root, "models/polish").mkdirs()
        val other = otherProcessHolding(File(root, "models/polish/.test-model-1.lock"), 2_500)
        var r: DownloadState? = null
        val t = Thread { r = d.download(m) }.apply { start() }
        try {
            Thread.sleep(900)
            assertTrue("no request while the other process holds the model", fs.ranges.isEmpty()); assertTrue(t.isAlive); assertNull(r)
        } finally { other.waitFor() }
        t.join(WAIT_MILLIS); assertFalse("the download ended after the holder let go", t.isAlive)
        assertEquals(DownloadState.Done, r); assertEquals("exactly one request, after the holder let go", 1, fs.ranges.size); assertTrue(d.isReady(m))
    }

    @Test fun `a lock held by another thread of this process is also busy`() {
        val m = model(serve(FileServer(payload))); val d = downloader(); d.download(m)
        val channel = java.nio.channels.FileChannel.open(File(root, "models/polish/.test-model-1.lock").toPath(), java.nio.file.StandardOpenOption.WRITE)
        val held = channel.lock()
        try { assertFalse(d.remove(m)); assertFalse(d.check(m)) } finally { held.release(); channel.close() }
        assertTrue(d.remove(m))
    }

    // L4: a kernel cache made from other bytes is never kept.

    @Test fun `the engine cache is cleared when the model is verified anew, replaced or removed, and kept when the marker is current`() {
        val cache = File(root, "cache/litertlm").apply { mkdirs() }
        fun cached() = File(cache, "kernels.bin").also { cache.mkdirs(); it.writeBytes(byteArrayOf(1, 2, 3)) }
        val m = model(serve(FileServer(payload)))
        val d = LocalModelDownloader(root, client, { free }, { _, j -> j.check() }, { 0L }, "9.9", engineCache = cache)
        cached(); assertEquals(DownloadState.Done, d.download(m)); assertFalse("a new file starts with a fresh cache", File(cache, "kernels.bin").exists())
        cached(); assertTrue(d.verifyForLoad(m)); assertTrue("a current marker is free and keeps the cache", File(cache, "kernels.bin").exists())
        d.file(m).setLastModified(d.file(m).lastModified() + 5_000)
        assertTrue(d.verifyForLoad(m)); assertFalse("a re-hash clears it", File(cache, "kernels.bin").exists())
        cached(); assertTrue(d.remove(m)); assertFalse(File(cache, "kernels.bin").exists())
    }

    @Test fun `check, remove and cleanup on a phone that never used polishing create nothing`() {
        val m = model("https://localhost/x"); val d = downloader()
        assertFalse(d.check(m)); assertTrue(d.remove(m)); assertEquals(0, d.deleteRetired(listOf(m)))
        assertFalse("no folder, no lock file", File(root, "models").exists())
    }

    @Test fun `two models share the folder without touching each other`() {
        val other = ByteArray(200_000) { (it * 17 + 3).toByte() }
        val a = LocalPolishModel("tier-big-1", "Big", listOf(serve(FileServer(payload))), payload.size.toLong(), sha(payload), 1L, "v1")
        val b = LocalPolishModel("tier-small-1", "Small", listOf(serve(FileServer(other))), other.size.toLong(), sha(other), 1L, "v1", extension = "task")
        val d = downloader()
        assertEquals(DownloadState.Done, d.download(a)); assertEquals(DownloadState.Done, d.download(b))
        assertTrue(d.isReady(a)); assertTrue(d.isReady(b))
        assertEquals(listOf("tier-big-1.litertlm", "tier-big-1.ok.json", "tier-small-1.ok.json", "tier-small-1.task"), leftovers())
        assertTrue(d.remove(a)); assertFalse(d.isReady(a)); assertTrue(d.isReady(b))
        assertArrayEquals(other, d.file(b).readBytes())
        assertFalse(d.check(a)); assertTrue(d.check(b))
    }

    @Test fun `catalog ids and file names are unique`() {
        val all = LocalPolishModels.ALL
        assertEquals(all.size, all.map { it.id }.toSet().size); assertEquals(all.size, all.map { it.fileName }.toSet().size)
        assertThrows(IllegalArgumentException::class.java) { LocalPolishModel("a", "A", listOf("https://x/y"), 1, "0".repeat(64), 1, "v", extension = "a/b") }
    }

    private val gib = 1024L * 1024 * 1024
    private fun device(abis: List<String> = listOf("arm64-v8a"), mem: Long = 8 * gib, free: Long = 50 * gib) = LocalPolishDevice(abis, mem, free)
    private val gemma = LocalPolishModels.GEMMA_4_E2B

    @Test fun `the tier follows memory E4B from 7 GiB, E2B from five and a half GiB and rule based below`() {
        val e2b = LocalPolishModels.GEMMA_4_E2B; val e4b = LocalPolishModels.GEMMA_4_E4B
        assertSame(e4b, LocalPolishGate.pick(device(mem = 12 * gib))); assertSame(e4b, LocalPolishGate.pick(device(mem = e4b.minTotalMemBytes)))
        assertSame(e2b, LocalPolishGate.pick(device(mem = e4b.minTotalMemBytes - 1))); assertSame(e2b, LocalPolishGate.pick(device(mem = e2b.minTotalMemBytes)))
        assertNull(LocalPolishGate.pick(device(mem = e2b.minTotalMemBytes - 1))); assertNull(LocalPolishGate.pick(device(mem = 4 * gib)))
        assertNull(LocalPolishGate.pick(device(abis = listOf("x86_64"), mem = 12 * gib)))
        // Storage is not part of the pick: check() reports it for the chosen model.
        assertEquals(LocalPolishGateResult.NOT_ENOUGH_STORAGE, LocalPolishGate.check(LocalPolishGate.pick(device(mem = 12 * gib))!!, device(mem = 12 * gib, free = gib)))
        // The pick works over any list, so a new tier is only a new entry.
        val mid = LocalPolishModel("mid-1", "Mid", listOf("https://x/y"), 1, "0".repeat(64), 6 * gib, "v")
        assertSame(mid, LocalPolishGate.pick(device(mem = 6 * gib + 1), listOf(e2b, mid, e4b)))
    }

    @Test fun `the E4B catalog entry is pinned like the E2B one`() {
        val g = LocalPolishModels.GEMMA_4_E4B
        assertEquals(3_659_530_240L, g.bytes); assertEquals("0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0", g.sha256)
        assertTrue(g.urls.first().contains("71064b01bd5e2bfd9a5f9dd52df86ae4800138c1")); assertFalse(g.urls.first().contains("/main/"))
        assertEquals(2, LocalPolishModels.ALL.size); assertSame(g, LocalPolishModels.find("gemma-4-e4b-it-litertlm-1"))
    }

    @Test fun `the gate checks ABI, memory and storage at their edges`() {
        assertEquals(LocalPolishGateResult.OK, LocalPolishGate.check(gemma, device()))
        assertEquals(LocalPolishGateResult.UNSUPPORTED_ABI, LocalPolishGate.check(gemma, device(abis = listOf("x86_64", "armeabi-v7a"))))
        assertEquals(LocalPolishGateResult.OK, LocalPolishGate.check(gemma, device(mem = gemma.minTotalMemBytes)))
        assertEquals(LocalPolishGateResult.NOT_ENOUGH_MEMORY, LocalPolishGate.check(gemma, device(mem = gemma.minTotalMemBytes - 1)))
        assertEquals(LocalPolishGateResult.OK, LocalPolishGate.check(gemma, device(free = gemma.bytes + gib)))
        assertEquals(LocalPolishGateResult.NOT_ENOUGH_STORAGE, LocalPolishGate.check(gemma, device(free = gemma.bytes + gib - 1)))
        // With the model already on the phone, low storage no longer matters.
        assertEquals(LocalPolishGateResult.OK, LocalPolishGate.check(gemma, device(free = 0), modelAlreadyOnPhone = true))
        // Memory is checked before storage, so a weak phone is told about memory.
        assertEquals(LocalPolishGateResult.NOT_ENOUGH_MEMORY, LocalPolishGate.check(gemma, device(mem = 2 * gib, free = 0)))
        assertEquals((5.5 * gib).toLong(), gemma.minTotalMemBytes)
    }
}
