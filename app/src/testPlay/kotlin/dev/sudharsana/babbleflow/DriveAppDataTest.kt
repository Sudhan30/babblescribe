package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** [DriveAppData] against HTTPS MockWebServers. The test only TLS seam is the internal constructor; production code cannot reach it. */
class DriveAppDataTest {
    private val server = MockWebServer()
    private val elsewhere = MockWebServer()
    private val delays = mutableListOf<Long>()
    private val tokensGiven = mutableListOf<String>()
    private lateinit var drive: DriveAppData
    private lateinit var certificates: HandshakeCertificates

    @Before fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        certificates = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(cert.certificate).build()
        server.useHttps(certificates.sslSocketFactory(), false)
        server.start()
        elsewhere.useHttps(certificates.sslSocketFactory(), false) // an https target, so a followed redirect would really arrive
        elsewhere.start()
        drive = newDrive()
    }
    @After fun stop() { runCatching { server.shutdown() }; runCatching { elsewhere.shutdown() } }

    private val canceledCalls = java.util.concurrent.atomic.AtomicInteger()
    private fun newDrive(pause: suspend (Long) -> Unit = { delays += it }) = DriveAppData(
        { "tok-${tokensGiven.size + 1}".also { tokensGiven += it } }, server.url("/"),
        certificates.sslSocketFactory() to certificates.trustManager, pause, { canceledCalls.incrementAndGet() },
    )
    /** Each wait must be in its range: a backoff of f ms waits between f/2 and f ms (jitter), an exact wait is a single value. */
    private fun assertWaits(actual: List<Long>, vararg expected: LongRange) {
        assertEquals("$actual", expected.size, actual.size)
        expected.forEachIndexed { i, range -> assertTrue("wait $i = ${actual[i]} not in $range", actual[i] in range) }
    }
    private fun backoff(full: Long) = full / 2..full
    private fun exact(ms: Long) = ms..ms
    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun session(upload: String = "u1") = server.url("/upload/drive/v3/files?uploadType=resumable&upload_id=$upload").toString()
    private fun fileJson(id: String = "fid1", name: String = "B-x", size: Long = 5) = """{"id":"$id","name":"$name","size":"$size","md5Checksum":"abc"}"""
    private fun failure(block: suspend () -> Unit): DriveException {
        try { runBlocking { block() } } catch (e: DriveException) { return e }
        fail("expected a DriveException"); throw AssertionError()
    }
    private fun body(request: RecordedRequest) = request.body.readByteArray()
    private fun next(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    // --- Listing, about, download, delete ---

    @Test fun `a listing follows its page tokens and keeps to the hidden folder`() {
        server.enqueue(json("""{"nextPageToken":"t1","files":[{"id":"a1","name":"B-1","size":"10","md5Checksum":"m"},{"id":"a2","name":"M-1"}]}"""))
        server.enqueue(json("""{"files":[{"id":"a3","name":"B-2","size":"7"}]}"""))
        val files = runBlocking { drive.listFiles() }
        assertEquals(listOf("B-1", "M-1", "B-2"), files.map { it.name })
        assertEquals(10L, files[0].size); assertEquals("m", files[0].md5Checksum); assertNull(files[1].size)
        val first = next(); val second = next()
        assertEquals("/drive/v3/files", first.requestUrl!!.encodedPath)
        assertEquals("appDataFolder", first.requestUrl!!.queryParameter("spaces"))
        assertNull(first.requestUrl!!.queryParameter("pageToken"))
        assertEquals("appDataFolder", second.requestUrl!!.queryParameter("spaces"))
        assertEquals("t1", second.requestUrl!!.queryParameter("pageToken"))
        assertEquals("Bearer tok-1", first.getHeader("Authorization")); assertEquals("Bearer tok-2", second.getHeader("Authorization"))
        assertEquals("the shared User-Agent, not OkHttp's with its version", USER_AGENT, first.getHeader("User-Agent"))
    }
    @Test fun `a listing can be filtered by name prefix and refuses bad entries and loops`() {
        server.enqueue(json("""{"files":[{"id":"a1","name":"B-1"},{"id":"a2","name":"M-1"}]}"""))
        assertEquals(listOf("B-1"), runBlocking { drive.listFiles("B-").map { it.name } })
        server.enqueue(json("""{"files":[{"id":"a/b","name":"B-1"}]}"""))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.listFiles() }.kind)
        server.enqueue(json("""{"files":[{"id":"a1","name":""}]}"""))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.listFiles() }.kind)
        server.enqueue(json("""{"nextPageToken":"same","files":[]}""")); server.enqueue(json("""{"nextPageToken":"same","files":[]}"""))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.listFiles() }.kind)
    }
    @Test fun `about reads the email and the storage`() {
        server.enqueue(json("""{"user":{"emailAddress":"a@b.example"},"storageQuota":{"limit":"16106127360","usage":"1234"}}"""))
        assertEquals(DriveAbout("a@b.example", 16106127360L, 1234L), runBlocking { drive.about() })
        assertTrue(next().requestUrl!!.encodedPath == "/drive/v3/about")
        server.enqueue(json("""{"user":{},"storageQuota":{"usage":"5"}}"""))
        assertEquals(DriveAbout(null, null, 5L), runBlocking { drive.about() })
    }
    @Test fun `download sends a range, bounds the size and delete treats gone as false`() {
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-9/20").setBody("56789"))
        val out = ByteArrayOutputStream()
        assertEquals(5L, runBlocking { drive.download("fid1", out, 100, 5L..9L) })
        assertEquals("56789", out.toString())
        val request = next()
        assertEquals("bytes=5-9", request.getHeader("Range")); assertEquals("media", request.requestUrl!!.queryParameter("alt"))
        server.enqueue(MockResponse().setBody("0123456789"))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.download("fid1", ByteArrayOutputStream(), 5) }.kind)
        server.enqueue(MockResponse().setBody("x".repeat(50)).setChunkedBody("x".repeat(50), 7))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.download("fid1", ByteArrayOutputStream(), 20) }.kind)
        val before = server.requestCount
        assertThrows(IllegalArgumentException::class.java) { runBlocking { drive.download("../x", ByteArrayOutputStream(), 5) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { drive.delete("a/b") } }
        assertEquals("an invalid id never reaches the network", before, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(204)); server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(runBlocking { drive.delete("fid1") }); assertFalse(runBlocking { drive.delete("fid1") })
    }

    // --- Resumable uploads ---

    @Test fun `starting an upload creates the file in the hidden folder and returns the checked session address`() {
        server.enqueue(MockResponse().setHeader("Location", session("abc")))
        val address = runBlocking { drive.startUpload("B-0123456789abcdef", 1234) }
        assertEquals(session("abc"), address)
        val request = next()
        assertEquals("POST", request.method); assertEquals("/upload/drive/v3/files", request.requestUrl!!.encodedPath)
        assertEquals("resumable", request.requestUrl!!.queryParameter("uploadType"))
        assertEquals("1234", request.getHeader("X-Upload-Content-Length"))
        val metadata = JSONObject(String(body(request)))
        assertEquals("B-0123456789abcdef", metadata.getString("name"))
        assertEquals(listOf("appDataFolder"), (0 until metadata.getJSONArray("parents").length()).map { metadata.getJSONArray("parents").getString(it) })
        assertEquals(2, metadata.length())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { drive.startUpload("bad name/..", 5) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { drive.startUpload("B-1", 0) } }
    }
    @Test fun `a session address that is not Googles is refused before any byte is sent`() {
        val bad = listOf(
            elsewhere.url("/upload/drive/v3/files?uploadType=resumable&upload_id=x").toString().replace("http://", "https://"), // another port, same host name
            session().replace("https://", "http://"),
            session().replace("https://", "https://user:pw@"),
            server.url("/other/path?upload_id=x").toString(),
            server.url("/upload/drive/v3/files").toString(),
            "https://evil.example/upload/drive/v3/files?upload_id=x",
            "not a url",
            "//evil.example/upload/drive/v3/files?upload_id=x",
        )
        for (address in bad) {
            server.enqueue(MockResponse().setHeader("Location", address))
            val error = failure { drive.startUpload("B-1", 10) }
            assertEquals(address, DriveErrorKind.UNTRUSTED_URL, error.kind)
            next()
            assertFalse("no address may leak into the message", error.message.orEmpty().contains("evil") || error.message.orEmpty().contains("pw"))
        }
        assertEquals("nothing was sent anywhere else", 0, elsewhere.requestCount)
        // The same check guards addresses the caller stored earlier.
        val before = server.requestCount
        for (address in bad) {
            assertEquals(address, DriveErrorKind.UNTRUSTED_URL, failure { drive.uploadStatus(address, 10) }.kind)
            assertEquals(address, DriveErrorKind.UNTRUSTED_URL, failure { drive.uploadPart(address, 0, 10, ByteArray(10), 10) }.kind)
            assertEquals(address, DriveErrorKind.UNTRUSTED_URL, failure { drive.upload(address, 10) { ByteArray(10).inputStream() } }.kind)
        }
        assertEquals(before, server.requestCount); assertEquals(0, elsewhere.requestCount)
    }
    @Test fun `a missing session address is an error`() {
        server.enqueue(MockResponse())
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.startUpload("B-1", 10) }.kind)
    }
    @Test fun `the offset query reads Drives range and a finished upload`() {
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-524287"))
        server.enqueue(MockResponse().setResponseCode(308))
        server.enqueue(json(fileJson(size = 1000), 200))
        server.enqueue(json(fileJson(size = 1000), 201))
        assertEquals(UploadStatus.Incomplete(524288), runBlocking { drive.uploadStatus(session(), 1000000) })
        val query = next()
        assertEquals("PUT", query.method); assertEquals("bytes */1000000", query.getHeader("Content-Range")); assertEquals(0, query.bodySize)
        assertEquals(UploadStatus.Incomplete(0), runBlocking { drive.uploadStatus(session(), 1000000) })
        assertEquals("fid1", (runBlocking { drive.uploadStatus(session(), 1000) } as UploadStatus.Complete).file.id)
        assertTrue(runBlocking { drive.uploadStatus(session(), 1000) } is UploadStatus.Complete)
        for (range in listOf("bytes=5-10", "bytes=0-x", "items=0-3", "bytes=0-99999999")) {
            server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", range))
            assertEquals(range, DriveErrorKind.PROTOCOL, failure { drive.uploadStatus(session(), 1000) }.kind)
        }
        server.enqueue(MockResponse().setResponseCode(404)); server.enqueue(MockResponse().setResponseCode(410))
        assertEquals(DriveErrorKind.SESSION_EXPIRED, failure { drive.uploadStatus(session(), 1000) }.kind)
        assertEquals(DriveErrorKind.SESSION_EXPIRED, failure { drive.uploadStatus(session(), 1000) }.kind)
    }

    private fun stream(from: Long, total: Long): InputStream = object : InputStream() {
        var at = from
        override fun read(): Int = if (at >= total) -1 else byteAt(at++)
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= total) return -1
            val count = minOf(len.toLong(), total - at).toInt()
            for (i in 0 until count) b[off + i] = byteAt(at + i).toByte()
            at += count
            return count
        }
    }
    private fun byteAt(i: Long) = ((i * 7 + 3) and 0xff).toInt()

    @Test fun `an upload resumes from the offset Drive saved and again after a part it saved only in part`() {
        val total = 17_000_000L
        val part = DriveAppData.PART_BYTES
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-${part - 1}"))                       // status: first part is in
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-12582911"))                          // part 2: only 12 MiB are saved
        server.enqueue(json(fileJson(size = total), 200))                                                                    // part 3 finishes
        val opened = mutableListOf<Long>()
        val file = runBlocking { drive.upload(session(), total) { opened += it; stream(it, total) } }
        assertEquals("fid1", file.id)
        assertEquals(listOf(part.toLong(), 12582912L), opened)
        val status = next(); val two = next(); val three = next()
        assertEquals("bytes */17000000", status.getHeader("Content-Range"))
        assertEquals("bytes 8388608-16777215/17000000", two.getHeader("Content-Range"))
        assertEquals("bytes 12582912-16999999/17000000", three.getHeader("Content-Range"))
        assertArrayEquals(ByteArray(part) { byteAt(part + it.toLong()).toByte() }, body(two))
        val last = body(three)
        assertEquals(4417088, last.size)
        assertArrayEquals(ByteArray(last.size) { byteAt(12582912L + it).toByte() }, last)
        for (request in listOf(status, two, three)) assertEquals("/upload/drive/v3/files", request.requestUrl!!.encodedPath)
    }
    @Test fun `an upload that makes no progress or has too little data stops`() {
        server.enqueue(MockResponse().setResponseCode(308))
        repeat(3) { server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-99")) }
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-99"))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.upload(session(), 1000) { stream(it, 1000) } }.kind)
        server.enqueue(MockResponse().setResponseCode(308))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.upload(session(), 1000) { stream(it, 500) } }.kind)
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-999"))
        assertEquals("Drive holds every byte but never finished", DriveErrorKind.PROTOCOL, failure { drive.upload(session(), 1000) { stream(it, 1000) } }.kind)
    }
    @Test fun `uploadBytes starts, queries and sends one part`() {
        server.enqueue(MockResponse().setHeader("Location", session("k")))
        server.enqueue(MockResponse().setResponseCode(308))
        server.enqueue(json(fileJson(name = "K-1", size = 5), 200))
        val file = runBlocking { drive.uploadBytes("K-1", byteArrayOf(1, 2, 3, 4, 5)) }
        assertEquals("K-1", file.name)
        next(); next()
        val put = next()
        assertEquals("bytes 0-4/5", put.getHeader("Content-Range")); assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), body(put))
    }

    // --- Redirects, errors and retries ---

    @Test fun `a redirect to the same host is refused too`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/drive/v3/files").toString()))
        server.enqueue(json("""{"files":[]}"""))
        assertEquals(DriveErrorKind.REDIRECT, failure { drive.listFiles() }.kind)
        assertEquals(1, server.requestCount)
    }
    @Test fun `the client itself refuses other hosts plain http and credentials in the address`() {
        val before = server.requestCount
        for (url in listOf(elsewhere.url("/x").toString(), "https://evil.example/x", "https://127.0.0.1:${server.port}/x", // same port, other host
            server.url("/x").toString().replace("https://", "http://"), server.url("/x").toString().replace("https://", "https://user:pw@"))) {
            val error = try {
                drive.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().close(); null
            } catch (e: java.io.IOException) { e }
            assertTrue("$url: expected the client's own refusal, got $error", error is DriveException && error.kind == DriveErrorKind.PROTOCOL)
        }
        assertEquals(before, server.requestCount); assertEquals(0, elsewhere.requestCount)
    }
    @Test fun `a redirect is refused and never followed`() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", elsewhere.url("/x").toString()))
            assertEquals("list $code", DriveErrorKind.REDIRECT, failure { drive.listFiles() }.kind)
        }
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/x").toString()))
        assertEquals(DriveErrorKind.REDIRECT, failure { drive.download("fid1", ByteArrayOutputStream(), 10) }.kind)
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url("/x").toString()))
        assertEquals(DriveErrorKind.REDIRECT, failure { drive.delete("fid1") }.kind)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/x").toString()))
        assertEquals(DriveErrorKind.REDIRECT, failure { drive.startUpload("B-1", 5) }.kind)
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/x").toString()))
        assertEquals(DriveErrorKind.REDIRECT, failure { drive.uploadStatus(session(), 5) }.kind)
        assertEquals("a redirect is never retried", 9, server.requestCount)
        assertEquals(0, elsewhere.requestCount); assertTrue(delays.isEmpty())
    }
    @Test fun `401 is an auth error and is not retried`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"secret-body"}"""))
        val error = failure { drive.listFiles() }
        assertEquals(DriveErrorKind.AUTH, error.kind); assertEquals(401, error.status)
        assertEquals(1, server.requestCount); assertTrue(delays.isEmpty())
    }
    private fun forbidden(reason: String) = MockResponse().setResponseCode(403).setBody("""{"error":{"errors":[{"reason":"$reason"}],"message":"secret-body"}}""")
    @Test fun `403 storage quota is a quota error and is not retried`() {
        server.enqueue(forbidden("storageQuotaExceeded"))
        assertEquals(DriveErrorKind.QUOTA, failure { drive.uploadStatus(session(), 5) }.kind)
        assertEquals(1, server.requestCount); assertTrue(delays.isEmpty())
    }
    @Test fun `403 rate limits retry with a backoff and then report RATE`() {
        for (reason in listOf("userRateLimitExceeded", "rateLimitExceeded")) {
            delays.clear()
            repeat(DriveAppData.MAX_ATTEMPTS) { server.enqueue(forbidden(reason)) }
            val error = failure { drive.listFiles() }
            assertEquals(reason, DriveErrorKind.RATE, error.kind)
            assertWaits(delays, backoff(1000), backoff(2000), backoff(4000))
        }
        assertEquals(2 * DriveAppData.MAX_ATTEMPTS, server.requestCount)
    }
    @Test fun `any other 403 is a permission error`() {
        server.enqueue(forbidden("insufficientPermissions")); server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(DriveErrorKind.PERMISSION, failure { drive.listFiles() }.kind)
        assertEquals(DriveErrorKind.PERMISSION, failure { drive.listFiles() }.kind)
        assertEquals(2, server.requestCount)
    }
    @Test fun `429 honours Retry-After up to a cap and is then retried with a fresh token`() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "99999"))
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(json("""{"files":[]}"""))
        assertTrue(runBlocking { drive.listFiles() }.isEmpty())
        assertWaits(delays, exact(7000), exact(DriveAppData.MAX_RETRY_AFTER_MS), backoff(4000))
        assertEquals(listOf("Bearer tok-1", "Bearer tok-2", "Bearer tok-3", "Bearer tok-4"), (1..4).map { next().getHeader("Authorization") })
    }
    @Test fun `429 that never clears reports RATE with the wait Google asked for`() {
        repeat(DriveAppData.MAX_ATTEMPTS) { server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "30")) }
        val error = failure { drive.listFiles() }
        assertEquals(DriveErrorKind.RATE, error.kind); assertEquals(30_000L, error.retryAfterMs)
        assertEquals(DriveAppData.MAX_ATTEMPTS, server.requestCount); assertEquals(3, delays.size)
    }
    @Test fun `5xx backs off and then succeeds or gives up`() {
        server.enqueue(MockResponse().setResponseCode(500)); server.enqueue(MockResponse().setResponseCode(503)); server.enqueue(json("""{"files":[]}"""))
        assertTrue(runBlocking { drive.listFiles() }.isEmpty())
        assertWaits(delays, backoff(1000), backoff(2000))
        delays.clear()
        repeat(DriveAppData.MAX_ATTEMPTS) { server.enqueue(MockResponse().setResponseCode(502)) }
        val error = failure { drive.listFiles() }
        assertEquals(DriveErrorKind.SERVER, error.kind); assertWaits(delays, backoff(1000), backoff(2000), backoff(4000))
    }
    @Test fun `a dropped connection is retried and then reported as a network error`() {
        repeat(DriveAppData.MAX_ATTEMPTS) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val error = failure { drive.listFiles() }
        assertEquals(DriveErrorKind.NETWORK, error.kind); assertEquals(3, delays.size)
    }
    @Test fun `no message repeats the token a name or a body`() {
        server.enqueue(forbidden("insufficientPermissions")); server.enqueue(MockResponse().setResponseCode(401).setBody("secret-body B-private-name"))
        server.enqueue(MockResponse().setResponseCode(404).setBody("secret-body"))
        val errors = listOf(failure { drive.listFiles() }, failure { drive.listFiles() }, failure { drive.delete("fid1").let { if (!it) throw DriveException(DriveErrorKind.NOT_FOUND, message = "x") } })
        for (e in errors) for (secret in listOf("tok-", "secret-body", "B-private-name", "fid1", "localhost", "Bearer")) {
            assertFalse("${e.message} holds $secret", e.message.orEmpty().contains(secret))
        }
    }
    @Test fun `a different token is asked for on every request and cookies and caches are not kept`() {
        server.enqueue(json("""{"files":[]}""").setHeader("Set-Cookie", "a=b; Path=/").setHeader("Cache-Control", "max-age=3600"))
        server.enqueue(json("""{"files":[]}""").setHeader("Cache-Control", "max-age=3600"))
        runBlocking { drive.listFiles(); drive.listFiles() }
        val first = next(); val second = next()
        assertEquals(2, server.requestCount)
        assertNull(first.getHeader("Cookie")); assertNull("no cookie jar", second.getHeader("Cookie"))
        assertEquals("Bearer tok-1", first.getHeader("Authorization")); assertEquals("Bearer tok-2", second.getHeader("Authorization"))
        assertEquals(listOf("tok-1", "tok-2"), tokensGiven)
    }

    // --- Bounds ---

    private fun padded(size: Int, key: String = "pad"): String {
        val head = """{"files":[],"$key":""""
        return head + "a".repeat(size - head.length - 2) + "\"}"
    }
    @Test fun `metadata bodies are bounded at 64 KB and listings at 1 MB`() {
        val metadata = DriveAppData.METADATA_LIMIT; val listing = DriveAppData.LISTING_LIMIT
        server.enqueue(json(padded(metadata)))
        assertEquals(DriveAbout(null, null, null), runBlocking { drive.about() })
        server.enqueue(json(padded(metadata + 1)))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.about() }.kind)
        server.enqueue(json(padded(listing)))
        assertTrue(runBlocking { drive.listFiles() }.isEmpty())
        server.enqueue(json(padded(listing + 1)))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.listFiles() }.kind)
        // A chunked body has no length to check up front.
        server.enqueue(MockResponse().setBody(padded(listing + 5000)).setChunkedBody(padded(listing + 5000), 4096))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.listFiles() }.kind)
        // The same bound holds for the answer to an upload part, and a hostile 403 body cannot get past it.
        server.enqueue(json(padded(metadata + 1)))
        assertEquals(DriveErrorKind.TOO_LARGE, failure { drive.uploadStatus(session(), 5) }.kind)
        server.enqueue(MockResponse().setResponseCode(403).setBody(padded(metadata + 1)))
        assertEquals(DriveErrorKind.PERMISSION, failure { drive.listFiles() }.kind)
    }
    @Test fun `deeply nested JSON is refused`() {
        server.enqueue(json("""{"a":[[[[[[[1]]]]]]]}""")) // depth 8
        assertEquals(DriveAbout(null, null, null), runBlocking { drive.about() })
        server.enqueue(json("""{"a":[[[[[[[[1]]]]]]]]}""")) // depth 9
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.about() }.kind)
        server.enqueue(json("""{"a":"[[[[[[[[[[[[[[[[[[[[[ \" {{{{{{{{{{{{"}""")) // brackets inside a string do not count
        assertEquals(DriveAbout(null, null, null), runBlocking { drive.about() })
        server.enqueue(json("not json"))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.about() }.kind)
    }

    // --- Cancellation ---

    @Test fun `cancelling stops the call that is in flight`() {
        server.enqueue(json("""{"files":[]}""").setBodyDelay(30, TimeUnit.SECONDS))
        runBlocking {
            val call = async(Dispatchers.IO) { drive.listFiles() }
            withContext(Dispatchers.IO) { next() }
            val started = System.nanoTime()
            withTimeout(WAIT_MILLIS) { call.cancelAndJoin() }
            assertTrue(call.isCancelled)
            // A cancel that is not cooperative would wait out the 30 s delay; a starved runner only needs to stay well under that.
            assertTrue("the call stopped at once, not after the 30 s delay", System.nanoTime() - started < 15_000_000_000L)
            // The OkHttp call itself was cancelled, not just abandoned.
            withTimeout(WAIT_MILLIS) { while (canceledCalls.get() == 0) kotlinx.coroutines.delay(20) }
        }
        assertEquals("a cancelled call is not retried", 1, server.requestCount)
        assertTrue(delays.isEmpty())
    }
    @Test fun `cancelling stops a wait between retries`() {
        server.enqueue(MockResponse().setResponseCode(503))
        val waiting = CompletableDeferred<Unit>()
        val patient = newDrive { waiting.complete(Unit); awaitCancellation() }
        runBlocking {
            val call = async(Dispatchers.IO) { patient.listFiles() }
            withTimeout(WAIT_MILLIS) { waiting.await() }
            withTimeout(WAIT_MILLIS) { call.cancelAndJoin() }
            assertTrue(call.isCancelled)
        }
        assertEquals(1, server.requestCount)
    }

    // --- Audit fixes ---

    @Test fun `a download that breaks after some bytes is not retried and reports how many were written`() {
        val data = "0123456789".repeat(1000)
        server.enqueue(MockResponse().setBody(data).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        (server.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(true) // a retry would get a 404 at once and show up in the request count
        val out = ByteArrayOutputStream()
        val error = failure { drive.download("fid1", out, 100_000) }
        assertEquals(DriveErrorKind.PARTIAL, error.kind)
        assertTrue("some bytes were written", out.size() > 0 && out.size() < data.length)
        assertEquals("the exception reports what is in the output", out.size().toLong(), error.bytesWritten)
        assertEquals("no retry", 1, server.requestCount); assertTrue(delays.isEmpty())
        // The caller resumes with a range that starts after the bytes it has.
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes ${out.size()}-9999/10000").setBody(data.substring(out.size())))
        runBlocking { drive.download("fid1", out, 100_000, out.size().toLong()..9999L) }
        assertEquals(data, out.toString())
        server.takeRequest(); assertEquals("bytes=${error.bytesWritten}-9999", server.takeRequest().getHeader("Range"))
    }
    @Test fun `a download that breaks before any byte is still retried`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)); server.enqueue(MockResponse().setBody("abc"))
        val out = ByteArrayOutputStream()
        assertEquals(3L, runBlocking { drive.download("fid1", out, 100) }); assertEquals("abc", out.toString()); assertEquals(1, delays.size)
    }
    @Test fun `a range request needs a matching 206 and a plain request cannot be answered with 206`() {
        fun download(range: LongRange?, response: MockResponse): DriveException { server.enqueue(response); return failure { drive.download("fid1", ByteArrayOutputStream(), 1000, range) } }
        assertEquals(DriveErrorKind.PROTOCOL, download(5L..9L, MockResponse().setResponseCode(206).setBody("56789")).kind)                                       // no Content-Range
        assertEquals(DriveErrorKind.PROTOCOL, download(5L..9L, MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-4/20").setBody("01234")).kind) // wrong start
        assertEquals(DriveErrorKind.PROTOCOL, download(5L..9L, MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-30/40").setBody("56789")).kind) // past the end asked for
        assertEquals(DriveErrorKind.PROTOCOL, download(5L..9L, MockResponse().setResponseCode(206).setHeader("Content-Range", "items 5-9/20").setBody("56789")).kind)
        assertEquals(DriveErrorKind.PROTOCOL, download(5L..9L, MockResponse().setBody("0123456789")).kind)                                                   // 200 for a range that starts after 0
        assertEquals(DriveErrorKind.PROTOCOL, download(null, MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-4/5").setBody("01234")).kind)
        // A 200 for a range that starts at 0 is the whole file, and it is accepted when it fits the range.
        server.enqueue(MockResponse().setBody("01234")); val out = ByteArrayOutputStream()
        assertEquals(5L, runBlocking { drive.download("fid1", out, 1000, 0L..9L) })
        server.enqueue(MockResponse().setBody("0123456789ab"))
        assertEquals("a 200 longer than the range", DriveErrorKind.TOO_LARGE, failure { drive.download("fid1", ByteArrayOutputStream(), 1000, 0L..9L) }.kind)
        for (bad in listOf(-1L..5L, 5L..4L)) assertThrows(IllegalArgumentException::class.java) { runBlocking { drive.download("fid1", ByteArrayOutputStream(), 100, bad) } }
    }
    @Test fun `Retry-After is capped for negative huge and overflowing values`() {
        for (value in listOf("-5", "99999999999", "99999999999999999999999")) {
            delays.clear()
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", value)); server.enqueue(json("""{"files":[]}"""))
            runBlocking { drive.listFiles() }
            assertEquals(value, listOf(DriveAppData.MAX_RETRY_AFTER_MS), delays)
        }
        delays.clear()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0")); server.enqueue(json("""{"files":[]}"""))
        runBlocking { drive.listFiles() }
        assertEquals(listOf(0L), delays)
    }
    @Test fun `an upload cannot be kept alive by a server that jumps back and forth`() {
        server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-99")) // status: 100 held
        repeat(6) { i -> server.enqueue(MockResponse().setResponseCode(308).setHeader("Range", if (i % 2 == 0) "bytes=0-49" else "bytes=0-99")) }
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.upload(session(), 1000) { stream(it, 1000) } }.kind)
        assertTrue("it stopped within the stall limit", server.requestCount <= 1 + 3)
    }
    @Test fun `a session address may carry only the upload parameters`() {
        val allowed = listOf(session(), session() + "&fields=id,name", server.url("/upload/drive/v3/files?upload_id=x").toString())
        for (address in allowed) {
            server.enqueue(MockResponse().setResponseCode(308))
            assertEquals(address, UploadStatus.Incomplete(0), runBlocking { drive.uploadStatus(address, 10) })
        }
        val before = server.requestCount
        for (address in listOf(session() + "&access_token=x", session() + "&evil=1", session() + "&upload_id=second", session().replace("resumable", "media"), session() + "#frag")) {
            assertEquals(address, DriveErrorKind.UNTRUSTED_URL, failure { drive.uploadStatus(address, 10) }.kind)
        }
        assertEquals(before, server.requestCount)
    }
    @Test fun `the call timeout grows with the part and has a floor and a cap`() {
        assertEquals(60_000L, DriveAppData.callTimeoutFor(0))
        assertEquals(60_000L + 8L * 1024 * 1024 * 1000 / (32 * 1024), DriveAppData.callTimeoutFor(8L * 1024 * 1024))
        assertEquals(316_000L, DriveAppData.callTimeoutFor(8L * 1024 * 1024))
        assertEquals(3_600_000L, DriveAppData.callTimeoutFor(Long.MAX_VALUE / 2000))
        assertEquals(60_000L, DriveAppData.callTimeoutFor(-5))
    }
    @Test fun `nothing is written to the output after a cancel`() {
        val firstWrite = java.util.concurrent.CountDownLatch(1)
        val cancelledAt = java.util.concurrent.atomic.AtomicLong(0)
        val lateWrites = java.util.concurrent.atomic.AtomicInteger()
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (cancelledAt.get() != 0L) lateWrites.incrementAndGet()
                firstWrite.countDown()
            }
        }
        server.enqueue(MockResponse().setBody("x".repeat(200_000)).throttleBody(20_000, 100, TimeUnit.MILLISECONDS))
        runBlocking {
            val call = async(Dispatchers.IO) { drive.download("fid1", out, 1_000_000) }
            assertTrue(firstWrite.await(5, TimeUnit.SECONDS))
            withTimeout(WAIT_MILLIS) { call.cancelAndJoin() }
            cancelledAt.set(System.nanoTime())
            kotlinx.coroutines.delay(600)
        }
        assertEquals("no write after the cancel", 0, lateWrites.get())
    }
    @Test fun `a Drive answer with the audit payload is refused without a stack overflow`() {
        for (levels in listOf(3, 30_000)) {
            val text = "{'q':'\"','a':" + "[".repeat(levels) + "]".repeat(levels) + "}"
            assertTrue(text.length < DriveAppData.METADATA_LIMIT)
            server.enqueue(json(text))
            assertEquals(DriveErrorKind.PROTOCOL, failure { drive.about() }.kind)
        }
        // Comments are refused in a listing too.
        server.enqueue(json("""{"files":[]} // sneaky"""))
        assertEquals(DriveErrorKind.PROTOCOL, failure { drive.listFiles() }.kind)
    }
}
