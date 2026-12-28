package dev.sudharsana.babbleflow

import androidx.work.ListenableWorker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * The automatic recording sync goes to the paired server, whichever speech service is selected. A paired server and speech on this phone only is
 * the usual case here: the mirrored server settings are empty. In the oss tests because the fake server is plain HTTP, which the play build refuses.
 */
class PairedSyncTest : PolishStylesFixture() {
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var onRequest: (RecordedRequest) -> MockResponse = { ok(it) }
    private lateinit var store: VoiceRecordingStore

    @Before fun start() {
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.path!!.substringAfter("/v1")}"
                return onRequest(request)
            }
        }
        server.start()
        VoiceRecordingStore.resetForTest()
        store = VoiceRecordingStore.get(c)
        store.entries().forEach { store.delete(it.id) }
        recording("take", "complete")
    }

    @After fun stop() {
        server.shutdown(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private fun ok(request: RecordedRequest) = MockResponse().setBody(when {
        request.path!!.endsWith("/capabilities") -> "{\"recording_library\":true}"
        request.method == "GET" -> "{\"uploaded\":[]}"
        "/chunks/" in request.path!! -> "{\"sha256\":\"${request.getHeader("X-Content-SHA256")}\"}"
        else -> "{}"
    })

    private fun recording(id: String, status: String, stamp: String = "") {
        store.create(id, 16000); store.append(id, ByteArray(3200) { 1 })
        store.modify(id) { it.copy(status = status, serverUrl = stamp) }
    }

    /** Pairs the server and leaves speech on this phone, as someone who never added the server to their speech flow has it. */
    private fun pair(token: String = "token", allowNoKey: Boolean = false) {
        Connections.pairServer(c, "GPU", server.url("/").toString(), token, true, "m", "auto", allowNoKey)
        assertFalse("speech is on this phone, so the mirror names no server", ServerConfig.load(c).isConfigured)
    }

    private fun pass() = runBlocking { VoiceSyncWorker.sync(c) { false } }
    private fun chunks() = requests.filter { "/chunks/" in it }

    private fun endsQuietly() {
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `speech on this phone with a paired server syncs`() {
        pair()
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(listOf("PUT /recordings/take/chunks/0"), chunks())
        assertEquals(1, store.get("take").syncedChunks)
    }

    @Test fun `with no paired server nothing is sent`() = endsQuietly()

    @Test fun `with sync switched off nothing is sent`() {
        pair()
        c.appPrefs().edit().putBoolean("voice_server_sync", false).commit()
        endsQuietly()
    }

    @Test fun `under On this phone only nothing is sent`() {
        pair()
        PhoneOnly.set(c, true)
        endsQuietly()
    }

    @Test fun `after the server is forgotten nothing is sent`() {
        pair()
        Connections.forgetPairedServer(c)
        endsQuietly()
    }

    @Test fun `a server forgotten during a pass gets nothing more, then or later`() {
        pair()
        recording("second", "complete")
        val forgotten = java.util.concurrent.CountDownLatch(1)
        onRequest = { r -> if ("/chunks/" in r.path!!) try { Connections.forgetPairedServer(c) } finally { forgotten.countDown() }; ok(r) }
        pass()
        forgotten.await()
        assertEquals(1, chunks().size)
        val seen = requests.size
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(seen, requests.size)
    }

    @Test fun `takes that are being recorded, restored or discarded stay, and so does one for another server`() {
        pair()
        store.delete("take")
        recording("live", "recording")
        recording("half", "restoring")
        recording("gone", VoiceRecording.DISCARDED)
        recording("other", "complete", "https://old-server.example/v1")
        endsQuietly()
    }

    @Test fun `a token that is gone ends the pass without a retry`() {
        pair()
        SecureKeyStorage.saveProfileApiKey(c, PAIRED_SERVER_ID, "")
        endsQuietly()
    }

    @Test fun `a token the server refuses ends the pass without a retry`() {
        pair()
        listOf(401, 403).forEach { status ->
            onRequest = { MockResponse().setResponseCode(status) }
            assertEquals("$status", ListenableWorker.Result.success(), pass())
        }
        assertEquals(emptyList<String>(), chunks())
    }

    @Test fun `a server without the recordings feature ends the pass without a retry`() {
        pair()
        onRequest = { MockResponse().setBody("{\"recording_library\":false}") }
        assertEquals(ListenableWorker.Result.success(), pass())
        onRequest = { MockResponse().setResponseCode(404) }
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals("only the question, never a recording", listOf("GET /capabilities", "GET /capabilities"), requests.toList())
        assertEquals(0, store.get("take").syncedChunks)
    }

    @Test fun `a server that is down is still tried again`() {
        pair()
        onRequest = { MockResponse().setResponseCode(503) }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }
}
