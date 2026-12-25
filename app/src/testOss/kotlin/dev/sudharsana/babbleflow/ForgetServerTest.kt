package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.UUID

/** Forget this server: what was already under way sends nothing more, and no copy of the token is left in the delete queue. */
class ForgetServerTest : PolishStylesFixture() {
    private lateinit var server: MockWebServer
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private var onRequest: (RecordedRequest) -> MockResponse = { ok() }
    private val queueRoot get() = File(c.noBackupFilesDir, "voice-deletions")

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        queueRoot.deleteRecursively()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse { seen += "${request.method} ${request.path}"; return onRequest(request) }
        }
        server.start()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "old-token", true, "m", "auto")
    }
    @After fun stop() { server.shutdown(); queueRoot.deleteRecursively(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest() }

    private fun ok(body: String = "{}") = MockResponse().setBody(body)
    private fun queue(cipher: HistoryCipher = AesHistoryCipher.android()) = VoiceRecordingStore(queueRoot, cipher)
    private fun entry(id: String, key: String = "old-token", address: String = server.url("/").toString()) =
        queue().importMember(id, "manifest", JSONObject().put("id", id).put("server", address).put("key", key).put("http", true).toString().toByteArray())
    private fun stored(id: String) = JSONObject(String(queue().read(id, "manifest")))
    private fun forget() = Connections.forgetPairedServer(c)
    /** Forget from the server's thread, while a request waits for its answer. The request ends as soon as Forget cancels it, so a test waits for the rest. */
    private val forgotten = java.util.concurrent.CountDownLatch(1)
    private fun forgetMidRequest() = try { forget() } finally { forgotten.countDown() }
    private fun recordings(vararg ids: String) = VoiceRecordingStore(File(c.cacheDir, "fs-${UUID.randomUUID()}"), AesHistoryCipher.android()).also { store ->
        ids.forEach { store.create(it, 16000); store.append(it, ByteArray(3200)); store.append(it, ByteArray(3200)); store.modify(it) { r -> r.copy(status = "saved") } }
    }
    private fun upload(request: RecordedRequest): MockResponse = when {
        request.path!!.endsWith("/capabilities") -> ok("{\"recording_library\":true}")
        request.method == "GET" -> ok("{\"uploaded\":[]}")
        request.path!!.contains("/chunks/") -> ok("{\"sha256\":\"${request.getHeader("X-Content-SHA256")}\"}")
        else -> ok()
    }

    @Test fun `an upload in progress sends nothing after Forget, a second recording included`() {
        val store = recordings("first", "second")
        onRequest = { r -> if (r.path!!.contains("/chunks/0")) forgetMidRequest(); upload(r) }
        val client = VoiceServerClient(c)
        assertThrows(Exception::class.java) { runBlocking { VoiceSyncWorker.syncRecords(store, { false }) { client.sync(store, it) } } }
        forgotten.await()
        assertEquals("the chunk on the wire is the last request: $seen", 1, seen.count { "/chunks/" in it })
        assertTrue(seen.last().contains("/chunks/0"))
    }

    @Test fun `Forget cancels a request that waits for its answer`() {
        val arrived = java.util.concurrent.CountDownLatch(1)
        onRequest = { arrived.countDown(); MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE) }
        val client = VoiceServerClient(c)
        val call = Thread { runCatching { runBlocking { client.capabilities() } } }.apply { start() }
        arrived.await()
        forget()
        // Far inside the client's own time limits: only the cancel ends it this soon.
        call.join(5_000)
        assertFalse(call.isAlive)
    }

    @Test fun `a client made before Forget sends nothing afterwards`() {
        val client = VoiceServerClient(c)
        forget()
        assertThrows(Exception::class.java) { runBlocking { client.capabilities() } }
        assertThrows(Exception::class.java) { runBlocking { client.remoteRecordings() } }
        assertEquals(emptyList<String>(), seen)
    }

    @Test fun `a delete answered 404 during Forget does not go on to ask for capabilities`() {
        entry("one")
        onRequest = { r -> if (r.method == "DELETE") { forgetMidRequest(); MockResponse().setResponseCode(404) } else ok("{\"recording_library\":true}") }
        assertFalse(runBlocking { VoiceDeletionQueue.drain(c) })
        forgotten.await()
        assertEquals(listOf("DELETE /v1/recordings/one"), seen.toList())
        assertEquals("", stored("one").getString("key"))
    }

    @Test fun `a drain that read the pairing and the entry before Forget sends nothing`() {
        entry("one")
        var armed = true
        val android = AesHistoryCipher.android()
        val forgetsOnRead = object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = android.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = android.decrypt(bytes, aad).also { if (armed) { armed = false; forget() } }
        }
        runBlocking { VoiceDeletionQueue.drain(c, queue(forgetsOnRead)) }
        assertEquals(emptyList<String>(), seen.toList())
    }

    @Test fun `an entry that cannot be read is overwritten, and a leftover temporary file goes`() {
        entry("plain")
        File(queueRoot, "plain/manifest.tmp").writeText("old-token")
        File(queueRoot, "broken").mkdirs(); File(queueRoot, "broken/manifest").writeBytes(ByteArray(40) { 7 })
        forget()
        val broken = stored("broken")
        assertEquals("", broken.getString("key")); assertEquals("", broken.getString("server")); assertTrue(broken.getBoolean("forgotten"))
        assertFalse(File(queueRoot, "plain/manifest.tmp").exists())
        assertEquals(setOf("plain", "broken"), VoiceDeletionQueue.queuedIds(c))
    }

    @Test fun `Forget stops, and stays paired, when an entry cannot be rewritten`() {
        entry("stuck")
        File(queueRoot, "stuck/manifest.tmp").mkdirs()
        assertThrows(Exception::class.java) { forget() }
        assertNotNull(Connections.get(c, PAIRED_SERVER_ID))
    }

    @Test fun `every waiting entry loses its token, whatever address it names`() {
        entry("mine"); entry("older", key = "older-token", address = "https://older.example.com")
        forget()
        assertEquals("", stored("mine").getString("key")); assertEquals("", stored("older").getString("key"))
    }

    /** Waits until [thread] waits for a monitor that [owner] holds, or has ended. No sleeps: the runtime says which. */
    private fun untilHeldUpBy(thread: Thread, owner: Thread) {
        val threads = java.lang.management.ManagementFactory.getThreadMXBean()
        while (thread.isAlive && threads.getThreadInfo(thread.id)?.lockOwnerId != owner.id) Thread.yield()
    }

    /** A queue that stops at its next write, or with [onRead] just after its next read, until [release]. */
    private class Gate(private val inner: HistoryCipher, private val onRead: Boolean = false) : HistoryCipher {
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        private fun stop() { reached.countDown(); release.await() }
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { if (!onRead) stop(); return inner.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad).also { if (onRead) stop() }
    }

    @Test fun `an enqueue that read the token before Forget cannot write it back afterwards`() {
        val gate = Gate(AesHistoryCipher.android())
        val enqueue = Thread { runCatching { VoiceDeletionQueue.enqueue(c, VoiceRecording("late", 1, 16000), queue(gate)) } }.apply { start() }
        gate.reached.await()
        val forget = Thread { forget() }.apply { start() }
        untilHeldUpBy(forget, enqueue)
        gate.release.countDown()
        enqueue.join(); forget.join()
        assertEquals("", stored("late").getString("key"))
    }

    @Test fun `a drain that finishes during Forget does not bring its entry back`() {
        entry("done")
        val gate = Gate(AesHistoryCipher.android(), onRead = true)
        val forgetting = Thread { VoiceDeletionQueue.forget(queue(gate)) }
        val drain = Thread { runBlocking { VoiceDeletionQueue.drain(c, queue()) } }
        onRequest = { _ -> forgetting.start(); gate.reached.await(); ok() }
        drain.start()
        gate.reached.await()
        untilHeldUpBy(drain, forgetting)
        gate.release.countDown()
        drain.join(); forgetting.join()
        assertEquals(emptySet<String>(), VoiceDeletionQueue.queuedIds(c))
    }

    @Test fun `pairing again with deletes waiting schedules a sync`() {
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        val work = androidx.work.WorkManager.getInstance(c)
        work.cancelUniqueWork(VoiceSyncWorker.WORK_NAME).result.get()
        work.pruneWork().result.get()
        entry("one"); forget()
        assertTrue(work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().none { !it.state.isFinished })
        Connections.pairServer(c, "GPU", server.url("/").toString(), "new-token", true, "m", "auto")
        assertTrue(work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().isNotEmpty())
    }

    @Test fun `entries left by a server forgotten earlier are cleaned before anything is sent`() {
        entry("old")
        // As a version before this one left it: nothing paired, the token still in the queue.
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(emptyList())).commit()
        assertTrue(runBlocking { VoiceDeletionQueue.drain(c) })
        assertEquals(emptyList<String>(), seen.toList())
        assertEquals("", stored("old").getString("key"))
    }
}
