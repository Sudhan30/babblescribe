package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** A recording marked [VoiceRecording.DISCARDED] is never sent. In the oss tests because the fake server is plain HTTP, which the play build refuses. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscardedUploadTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Runs as a request arrives, before its answer: the way a mark lands in the middle of an upload. */
    @Volatile private var onRequest: (String) -> Unit = {}
    private lateinit var store: VoiceRecordingStore

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        store = VoiceRecordingStore(File(app.cacheDir, "discarded-${UUID.randomUUID()}"), AesHistoryCipher { key })
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val line = "${request.method} ${request.path!!.substringAfter("/v1")}"
                requests += line
                onRequest(line)
                return MockResponse().setBody(when {
                    line.endsWith("/capabilities") -> "{\"recording_library\":true}"
                    line.startsWith("GET /recordings/") -> "{\"uploaded\":[]}"
                    "/chunks/" in line -> "{\"sha256\":\"${request.getHeader("X-Content-SHA256")}\"}"
                    else -> "{}"
                })
            }
        }
        server.start()
    }
    @After fun stop() { server.shutdown() }

    private fun client() = VoiceServerClient(app, ServerConfig(server.url("/v1").toString().removeSuffix("/"), allowHttp = true, allowNoKey = true), "k")
    private fun recording(id: String, chunks: Int = 2, parts: Int = 2): String {
        store.create(id, 16000)
        repeat(chunks) { store.append(id, ByteArray(3200) { 1 }) }
        repeat(parts) { store.text(id, it, StudioText("words")) }
        store.modify(id) { it.copy(status = "saved") }
        return id
    }
    private fun discard(id: String) { store.modify(id) { it.copy(status = VoiceRecording.DISCARDED) } }
    private fun sent(part: String) = requests.count { part in it }

    @Test fun aMarkedRecordingIsRefusedBeforeTheFirstRequest() {
        val id = recording("a"); discard(id); val before = store.get(id)
        val failure = runCatching { runBlocking { client().sync(store, id) } }.exceptionOrNull()
        assertTrue("$failure", failure is DiscardedRecording)
        assertEquals(emptyList<String>(), requests.toList())
        assertEquals("not even a message is written over it", before, store.get(id))
    }

    @Test fun aMarkSetAfterTheSnapshotSendsNothingAndIsNotARetry() {
        recording("a"); recording("b")
        val tried = mutableListOf<String>()
        val done = runBlocking {
            VoiceSyncWorker.syncRecords(store, { false }) { id ->
                if (tried.isEmpty()) listOf("a", "b").filter { it != id }.forEach(::discard)
                tried += id
                client().sync(store, id)
            }
        }
        assertTrue("a refusal is a skip", done)
        assertEquals("both were in the snapshot", 2, tried.size)
        assertEquals(0, sent("/recordings/${tried[1]}"))
        assertTrue(sent("/recordings/${tried[0]}/chunks/") == 2)
    }

    private fun markedAt(trigger: String): VoiceRecording {
        val id = recording("a")
        onRequest = { if (trigger in it) discard(id) }
        val failure = runCatching { runBlocking { client().sync(store, id) } }.exceptionOrNull()
        assertTrue("$failure", failure is DiscardedRecording)
        return store.get(id).also {
            assertEquals("the mark is never written over", VoiceRecording.DISCARDED, it.status)
            assertEquals("kept, so the server copy can still be found", client().serverUrl, it.serverUrl)
        }
    }
    @Test fun aMarkSetBetweenTwoChunksStopsTheUpload() {
        markedAt("/chunks/0")
        assertEquals(1, sent("/chunks/")); assertEquals(0, sent("/transcript/")); assertEquals("only the first manifest", 1, requests.count { it == "POST /recordings" })
    }
    @Test fun aMarkSetOnTheLastChunkSendsNoManifestOrTranscript() {
        markedAt("/chunks/1")
        assertEquals(1, requests.count { it == "POST /recordings" }); assertEquals(0, sent("/transcript/"))
    }
    @Test fun aMarkSetBetweenTwoTranscriptPartsStopsTheUpload() {
        markedAt("/transcript/0")
        assertEquals(1, sent("/transcript/"))
    }
    @Test fun aMarkSetBetweenTwoCleanupPartsStopsTheUpload() {
        val id = recording("a"); val revision = "a".repeat(64)
        repeat(2) { store.clean(id, revision, it, "clean") }
        store.modify(id) { it.copy(cleanupRevision = revision, cleanupParts = 2, cleanupOutcome = "cleaned") }
        onRequest = { if ("/cleanup/$revision/0" in it) discard(id) }
        runCatching { runBlocking { client().sync(store, id) } }
        assertEquals(1, sent("/cleanup/"))
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
    }
}
