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
    private val CUTOFF = 1_000_000L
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
        awaitStartupStamp(c)
        // As on a phone that updated some time ago: recordings made before this moment with no note are leftovers.
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, CUTOFF).putLong(NoteDeletion.NEWEST_PREF, CUTOFF).commit()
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

    /** A recording made before the cutoff, as an older version left it. */
    private fun old(id: String, status: String = "complete") {
        recording(id, status)
        store.modify(id) { it.copy(createdAt = CUTOFF - 1) }
    }
    private fun note(id: String, recordingId: String) = runBlocking {
        TranscriptRepository.get(c).save(TranscriptEntry(id, System.currentTimeMillis(), "words", "en", "t", recordingId = recordingId), TranscriptRepository.get(c).policy())
    }
    private fun uploaded() = chunks().map { it.substringAfter("/recordings/").substringBefore('/') }.sorted()

    /** A leftover, a kept leftover, an old take a note names, an old meeting, an old unfinished one and a new one without a note. */
    private fun oldLibrary() {
        pair()
        store.delete("take")
        old("leftover"); old("chosen"); old("named"); old("meeting"); old("unfinished", "saved"); recording("fresh", "complete")
        note("n1", "named")
        MeetingRuntime.get(c).putMeeting(MeetingRecord("meeting", MeetingStatus.RECORDED, updatedAt = 5), 0)
        assertTrue(MeetingRuntime.get(c).hasMeetingRow("meeting"))
        c.appPrefs().edit().putStringSet(NoteDeletion.KEPT_PREF, setOf("chosen")).commit()
    }

    @Test fun `audio left without a note by an older version stays on the phone unless it was kept`() {
        oldLibrary()
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(listOf("chosen", "fresh", "meeting", "named", "unfinished"), uploaded())
    }

    @Test fun `it stays with history off, and beside a note that cannot be read the rest still goes`() {
        oldLibrary()
        // A note whose text cannot be opened, as after a lost Keystore key: its row is damaged where the repository keeps it.
        note("broken", "")
        fun field(of: Any, name: String) = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of)!!
        val database = field(field(TranscriptRepository.get(c), "store"), "db") as android.database.sqlite.SQLiteOpenHelper
        database.writableDatabase.execSQL("UPDATE transcripts SET payload = x'00' WHERE id = 'broken'")
        assertTrue(runBlocking { TranscriptRepository.get(c).audioIndex() }.unreadableIds.isNotEmpty())
        c.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(listOf("chosen", "fresh", "meeting", "named", "unfinished"), uploaded())
    }

    @Test fun `until the cutoff is stamped nothing is uploaded and the pass runs again`() {
        pair()
        c.appPrefs().edit().remove(NoteDeletion.NEWEST_PREF).commit()
        assertEquals(ListenableWorker.Result.retry(), pass())
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `switching sync off stops an upload before its next part`() {
        pair()
        store.append("take", ByteArray(3200))
        onRequest = { r -> if ("/chunks/" in r.path!!) c.appPrefs().edit().putBoolean("voice_server_sync", false).commit(); ok(r) }
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(1, chunks().size)
    }

    @Test fun `a held speaker step holds the recordings back`() {
        pair()
        putSpeaker(held = true)
        endsQuietly()
    }

    /** Why the speaker flow schedules nothing: it takes no step of the paired server, so none can be confirmed there. */
    @Test fun `the speaker flow refuses a step of the paired server`() {
        pair()
        assertThrows(IllegalArgumentException::class.java) { SpeakerFlows.addToFlow(c, PAIRED_SERVER_ID, "m") }
    }

    /** A speaker step of the paired server, written as stored: no screen offers one, but a stored flow may hold it. */
    private fun putSpeaker(held: Boolean) = c.appPrefs().edit().putString(SpeakerFlows.KEY,
        SpeakerFlow(steps = listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, held = held, model = "m"))).json().toString()).commit()

    private val heldPolish = PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, held = true)))
    private val confirmedPolish get() = heldPolish.copy(steps = heldPolish.steps.map { it.copy(held = false) })

    @Test fun `with two flows held, confirming one schedules nothing`() {
        heldSpeechStep()
        PolishFlows.save(c, heldPolish, validate = false)
        val work = emptyWorkManager()
        PolishFlows.save(c, confirmedPolish, validate = false)
        assertEquals(0, scheduled(work))
        SpeechFlows.addToFlow(c, PAIRED_SERVER_ID, "m", "auto")
        assertEquals(1, scheduled(work))
    }

    @Test fun `removing the held step schedules nothing, and the next pass syncs`() {
        pair()
        PolishFlows.save(c, heldPolish, validate = false)
        val work = emptyWorkManager()
        PolishFlows.save(c, heldPolish.copy(steps = emptyList()), validate = false)
        assertEquals(0, scheduled(work))
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(1, chunks().size)
    }

    @Test fun `a flow that is stored but cannot be read holds the recordings back`() {
        pair()
        listOf(SpeechFlows.KEY, PolishFlows.KEY, SpeakerFlows.KEY).forEach { key ->
            val before = c.appPrefs().getString(key, null)
            c.appPrefs().edit().putString(key, "{damaged").commit()
            assertEquals(key, ListenableWorker.Result.success(), pass())
            assertEquals(key, emptyList<String>(), requests.toList())
            c.appPrefs().edit().apply { if (before == null) remove(key) else putString(key, before) }.commit()
        }
    }

    @Test fun `a server that is down is still tried again`() {
        pair()
        onRequest = { MockResponse().setResponseCode(503) }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }
}
