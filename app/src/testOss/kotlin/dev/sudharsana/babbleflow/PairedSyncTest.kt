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
        queueRoot.deleteRecursively()
        recording("take", "complete")
    }

    @After fun stop() {
        server.shutdown(); queueRoot.deleteRecursively(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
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
        assertTrue("a chunk went and the server was forgotten", forgotten.await(20, java.util.concurrent.TimeUnit.SECONDS))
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

    private val queueRoot get() = java.io.File(c.noBackupFilesDir, "voice-deletions")

    /** A server delete that waits, written as the queue writes it, without scheduling anything. */
    private fun queueDelete() = VoiceRecordingStore(queueRoot, AesHistoryCipher.android()).importMember("deleted", "manifest",
        org.json.JSONObject().put("id", "deleted").put("server", server.url("/").toString()).put("key", "token").put("http", true).toString().toByteArray())

    /** A server delete that waits and cannot be sent: the server answers the delete with an error, and everything else as [other] says. */
    private fun waitingDelete(other: (RecordedRequest) -> MockResponse) {
        queueDelete()
        onRequest = { if (it.method == "DELETE") MockResponse().setResponseCode(500) else other(it) }
    }

    @Test fun `a waiting delete is still retried when the server has no recordings feature`() {
        pair()
        waitingDelete { MockResponse().setBody("{\"recording_library\":false}") }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }

    @Test fun `a waiting delete is still retried when the token is refused`() {
        pair()
        waitingDelete { MockResponse().setResponseCode(401) }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }

    @Test fun `a waiting delete is still retried when the token is gone`() {
        pair()
        waitingDelete { ok(it) }
        SecureKeyStorage.saveProfileApiKey(c, PAIRED_SERVER_ID, "")
        assertEquals(ListenableWorker.Result.retry(), pass())
        assertEquals(emptyList<String>(), chunks())
    }

    /** The server in the speech flow, and then its address changed: the step waits for the person's OK. */
    private fun heldSpeechStep() {
        pair()
        SpeechFlows.addToFlow(c, PAIRED_SERVER_ID, "m", "auto")
        val moved = server.url("/").toString().replace(server.hostName, "127.0.0.2")
        Connections.pairServer(c, "GPU", moved, "token", true, "m", "auto")
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto")
        assertTrue(SpeechFlows.load(c).steps.single { it.target == PAIRED_SERVER_ID }.held)
    }

    @Test fun `a server whose step waits for the person's OK gets no recording`() {
        heldSpeechStep()
        endsQuietly()
    }

    @Test fun `a held polishing step holds the recordings back too, until it is confirmed`() {
        pair()
        val held = PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, held = true)))
        PolishFlows.save(c, held, validate = false)
        endsQuietly()
        val work = emptyWorkManager()
        PolishFlows.save(c, held.copy(steps = held.steps.map { it.copy(held = false) }), validate = false)
        assertEquals(1, scheduled(work))
    }

    private fun emptyWorkManager(): androidx.work.WorkManager {
        runCatching { androidx.work.WorkManager.initialize(c, androidx.work.Configuration.Builder().build()) }
        val work = androidx.work.WorkManager.getInstance(c)
        work.cancelUniqueWork(VoiceSyncWorker.WORK_NAME).result.get()
        work.pruneWork().result.get()
        assertEquals(0, scheduled(work))
        return work
    }
    private fun scheduled(work: androidx.work.WorkManager) = work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().count { !it.state.isFinished }

    @Test fun `waiting deletes are still sent while a step is held`() {
        heldSpeechStep()
        queueDelete()
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(listOf("DELETE /recordings/deleted"), requests.toList())
    }

    @Test fun `the person's OK schedules the sync and the recordings go`() {
        heldSpeechStep()
        val work = emptyWorkManager()
        SpeechFlows.addToFlow(c, PAIRED_SERVER_ID, "m", "auto")
        assertEquals(1, scheduled(work))
        work.cancelUniqueWork(VoiceSyncWorker.WORK_NAME).result.get()
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(1, chunks().size)
    }

    @Test fun `a server that is down is still tried again`() {
        pair()
        onRequest = { MockResponse().setResponseCode(503) }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }
}
