package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The server delete queue: a 404 is done, a drain never overlaps an upload, and enqueue reports an unpaired server as such. */
class VoiceDeletionQueueTest : PolishStylesFixture() {
    @After fun switchOff() { PhoneOnly.reset(); bindPhoneOnlyOff(); PairedForgets.resetForTest() }

    private fun queue(): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return VoiceRecordingStore(File(c.cacheDir, "dq-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }
    private fun put(q: VoiceRecordingStore, id: String, server: MockWebServer) {
        val payload = JSONObject().put("id", id).put("server", server.url("/").toString()).put("key", "k").put("http", true)
        q.importMember(id, "manifest", payload.toString().toByteArray())
    }

    private fun dropped(q: VoiceRecordingStore, id: String) = !q.exists(id)
    private fun answer(code: Int, body: String = "{}") = MockResponse().setResponseCode(code).setBody(body)

    @Test fun `a 404 counts as deleted only when the server has the recording library`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(answer(404)); server.enqueue(answer(200, "{\"recording_library\":true}"))
            put(q, "gone", server)
            assertTrue(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertTrue(dropped(q, "gone"))
            assertEquals(2, server.requestCount)
        }
        q.root.deleteRecursively()
    }

    @Test fun `the capabilities are asked once in a pass`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start()
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    if (request.path!!.endsWith("/capabilities")) answer(200, "{\"recording_library\":true}") else answer(404)
            }
            put(q, "one", server); put(q, "two", server); put(q, "three", server)
            assertTrue(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertEquals("three deletes and one question", 4, server.requestCount)
        }
        q.root.deleteRecursively()
    }

    @Test fun `a 404 from a server without the recording library keeps the entry`() {
        for (capabilities in listOf(answer(200, "{\"recording_library\":false}"), answer(200), answer(404), answer(500))) {
            val q = queue()
            MockWebServer().use { server ->
                server.start(); server.enqueue(answer(404)); server.enqueue(capabilities)
                put(q, "keep", server)
                assertFalse(runBlocking { VoiceDeletionQueue.drain(c, q) })
                assertTrue(q.exists("keep"))
            }
            q.root.deleteRecursively()
        }
    }

    private fun stored(q: VoiceRecordingStore, id: String) = JSONObject(String(q.read(id, "manifest")))

    private fun pair(server: MockWebServer, token: String) = Connections.pairServer(c, "GPU", server.url("/").toString(), token, true, "m", "auto")

    @Test fun `forgetting the server blanks the token in what waits, sends nothing, and sends once it is paired again`() {
        FakeAndroidKeyStore.install()
        try {
            val q = VoiceRecordingStore(File(c.noBackupFilesDir, "voice-deletions"), AesHistoryCipher.android())
            MockWebServer().use { server ->
                server.start(); pair(server, "old-token")
                put(q, "waiting", server)
                Connections.forgetPairedServer(c)
                assertEquals("", stored(q, "waiting").getString("key"))
                assertEquals(server.url("/").toString(), stored(q, "waiting").getString("server"))
                assertTrue("nothing left to retry", runBlocking { VoiceDeletionQueue.drain(c) })
                assertEquals(0, server.requestCount)
                assertEquals("a restore still leaves it out", setOf("waiting"), VoiceDeletionQueue.queuedIds(c))
                pair(server, "new-token")
                server.enqueue(answer(200))
                assertTrue(runBlocking { VoiceDeletionQueue.drain(c) })
                assertEquals("Bearer new-token", server.takeRequest().getHeader("Authorization"))
                assertTrue(VoiceDeletionQueue.queuedIds(c).isEmpty())
            }
            q.root.deleteRecursively()
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `deleting the paired connection does the same, and another paired server never receives it`() {
        FakeAndroidKeyStore.install()
        try {
            val q = VoiceRecordingStore(File(c.noBackupFilesDir, "voice-deletions"), AesHistoryCipher.android())
            MockWebServer().use { old -> MockWebServer().use { other ->
                old.start(); other.start(); pair(old, "old-token")
                put(q, "waiting", old)
                Connections.remove(c, Connections.get(c, PAIRED_SERVER_ID)!!)
                pair(other, "other-token")
                assertTrue(runBlocking { VoiceDeletionQueue.drain(c) })
                assertEquals(0, old.requestCount); assertEquals(0, other.requestCount)
                assertEquals("", stored(q, "waiting").getString("key"))
            } }
            q.root.deleteRecursively()
        } finally { FakeAndroidKeyStore.remove() }
    }

    @Test fun `an entry for a keyless server written before the marker is still sent`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(answer(200))
            put(q, "keyless", server)
            q.importMember("keyless", "manifest", stored(q, "keyless").put("key", "").toString().toByteArray())
            assertTrue(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertEquals(1, server.requestCount)
        }
        q.root.deleteRecursively()
    }

    @Test fun `a 410 from the server also counts as deleted`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setResponseCode(410).setBody("{}"))
            put(q, "gone", server)
            assertTrue(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertFalse(q.exists("gone"))
        }
        q.root.deleteRecursively()
    }

    @Test fun `another server error keeps the entry for a retry`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
            put(q, "keep", server)
            assertFalse(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertTrue(q.exists("keep"))
        }
        q.root.deleteRecursively()
    }

    @Test fun `a drain waits for an upload that holds the sync lock`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
            put(q, "wait", server)
            runBlocking {
                val release = CompletableDeferred<Unit>()
                val holding = CompletableDeferred<Unit>()
                val upload = launch(Dispatchers.IO) { VoiceServerClient.withSyncLock { holding.complete(Unit); release.await() } }
                holding.await()
                val drain = launch(Dispatchers.IO) { VoiceDeletionQueue.drain(c, q) }
                Thread.sleep(300)
                assertEquals("the drain ran while an upload held the lock", 0, server.requestCount)
                release.complete(Unit)
                withTimeout(10_000) { upload.join(); drain.join() }
                assertEquals(1, server.requestCount)
                assertFalse(q.exists("wait"))
            }
        }
        q.root.deleteRecursively()
    }

    @Test fun `enqueue with no paired server throws the dedicated not paired error`() {
        val q = queue()
        assertThrows(NotPairedException::class.java) { VoiceDeletionQueue.enqueue(c, VoiceRecording("r", 1, 48000, serverUrl = "http://s/v1"), q) }
        assertFalse(q.exists("r"))
        q.root.deleteRecursively()
    }

    @Test fun `enqueue for a recording of a different server throws the dedicated not paired error`() {
        val q = queue()
        Connections.pairServer(c, "GPU", "https://gpu.example.com", "", false, "m", "auto", allowNoKey = true)
        assertThrows(NotPairedException::class.java) { VoiceDeletionQueue.enqueue(c, VoiceRecording("r", 1, 48000, serverUrl = "https://other.example.com/v1"), q) }
        assertFalse(q.exists("r"))
        q.root.deleteRecursively()
    }
}
