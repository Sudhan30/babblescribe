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
    private val opened = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
    @Volatile private var failChunks = false

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val aes = AesHistoryCipher { key }
        store = VoiceRecordingStore(File(app.cacheDir, "discarded-${UUID.randomUUID()}"), object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = aes.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = aes.decrypt(bytes, aad).also { if (String(aad).endsWith(":audio-0")) opened += it }
        })
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val line = "${request.method} ${request.path!!.substringAfter("/v1")}"
                requests += line
                onRequest(line)
                if (failChunks && "/chunks/" in line) return MockResponse().setResponseCode(500)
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

    private fun config() = ServerConfig(server.url("/v1").toString().removeSuffix("/"), allowHttp = true, allowNoKey = true)
    private fun client() = VoiceServerClient(app, config(), "k")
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
    @Test fun theAudioReadForAnUploadIsWipedWhenTheRequestFails() {
        val id = recording("a")
        opened.clear(); failChunks = true
        assertTrue(runCatching { runBlocking { client().sync(store, id) } }.isFailure)
        assertTrue(opened.isNotEmpty() && opened.all { a -> a.all { it == 0.toByte() } })
    }

    /** A take cut off by a process death can have run with history switched off, so it waits while history is off. */
    @Test fun anInterruptedTakeWaitsWhileHistoryIsOffAndGoesWhenItIsOn() {
        val cut = recording("cut"); val saved = recording("saved")
        store.modify(cut) { it.copy(status = "interrupted") }
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertTrue(runBlocking { VoiceSyncWorker.syncRecords(store, { false }) { client().sync(store, it) } })
        assertEquals(0, sent("/recordings/$cut")); assertEquals(2, sent("/recordings/$saved/chunks/"))
        assertEquals("nothing is deleted", "interrupted", store.get(cut).status)
        app.appPrefs().edit().putBoolean("save_history", true).commit()
        runBlocking { client().sync(store, cut) }
        assertEquals(2, sent("/recordings/$cut/chunks/"))
        val meeting = recording("meeting"); store.modify(meeting) { it.copy(status = "interrupted") }
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        runBlocking { VoiceServerClient(app, config(), "k", isMeeting = { true }).sync(store, meeting) }
        assertEquals(2, sent("/recordings/$meeting/chunks/"))
    }

    private fun historyOff() { app.appPrefs().edit().putBoolean("save_history", false).commit() }
    private fun pass() = runBlocking { VoiceSyncWorker.syncRecords(store, { false }) { client().sync(store, it) } }

    /** Left behind by a process death, or still being transcribed: neither is settled. */
    @Test fun aTranscribingTakeWaitsWhileHistoryIsOff() {
        val stale = recording("stale"); val live = recording("live"); val done = recording("done")
        for (id in listOf(stale, live)) store.modify(id) { it.copy(status = "transcribing") }
        store.modify(done) { it.copy(status = "complete") }
        LiveWork.register(live, LiveKind.TAKE_WRITE)
        historyOff()
        try { assertTrue(pass()) } finally { LiveWork.unregister(live) }
        assertEquals(0, sent("/recordings/$stale")); assertEquals(0, sent("/recordings/$live"))
        assertEquals("what is settled still goes", 2, sent("/recordings/$done/chunks/"))
        assertTrue(store.exists(stale) && store.exists(live))
    }

    @Test fun aSavedTakeWhoseJobIsStillLiveWaitsAndGoesOnceItIsOver() {
        val id = recording("a")
        LiveWork.register(id, LiveKind.TAKE_WRITE)
        historyOff()
        try { assertTrue(pass()); assertEquals(0, sent("/recordings/$id")) } finally { LiveWork.unregister(id) }
        assertTrue(pass())
        assertEquals(2, sent("/recordings/$id/chunks/"))
    }

    @Test fun aMeetingStillSyncsWhileHistoryIsOff() {
        val id = recording("m"); store.modify(id) { it.copy(status = "transcribing") }
        historyOff()
        runBlocking { VoiceServerClient(app, config(), "k", isMeeting = { true }).sync(store, id) }
        assertEquals(2, sent("/recordings/$id/chunks/"))
    }

    @Test fun historySwitchedOffBetweenTwoPartsHoldsATranscribingTake() {
        val id = recording("a"); store.modify(id) { it.copy(status = "transcribing") }
        onRequest = { if ("/chunks/0" in it) historyOff() }
        assertTrue(runCatching { runBlocking { client().sync(store, id) } }.exceptionOrNull() is DiscardedRecording)
        assertEquals(1, sent("/recordings/$id/chunks/"))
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
