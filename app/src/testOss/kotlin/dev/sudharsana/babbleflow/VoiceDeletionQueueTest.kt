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
    @After fun switchOff() { PhoneOnly.reset(); bindPhoneOnlyOff() }

    private fun queue(): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return VoiceRecordingStore(File(c.cacheDir, "dq-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }
    private fun put(q: VoiceRecordingStore, id: String, server: MockWebServer) {
        val payload = JSONObject().put("id", id).put("server", server.url("/").toString()).put("key", "k").put("http", true)
        q.importMember(id, "manifest", payload.toString().toByteArray())
    }

    @Test fun `a 404 from the server counts as deleted and clears the entry`() {
        val q = queue()
        MockWebServer().use { server ->
            server.start(); server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
            put(q, "gone", server)
            assertTrue(runBlocking { VoiceDeletionQueue.drain(c, q) })
            assertFalse(q.exists("gone"))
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
