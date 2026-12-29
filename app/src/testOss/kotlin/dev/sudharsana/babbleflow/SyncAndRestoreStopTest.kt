package dev.sudharsana.babbleflow

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.work.ListenableWorker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Collections

/** What ends a sync or a restore, what is tried again, and what the screen says. In the oss tests because the fake server is plain HTTP. */
class SyncAndRestoreStopTest : PolishStylesFixture() {
    @get:Rule val compose = createComposeRule()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var answer: (RecordedRequest) -> MockResponse? = { null }
    private lateinit var store: VoiceRecordingStore
    private val queueRoot get() = File(c.noBackupFilesDir, "voice-deletions")

    @Before fun start() {
        ServerJobs.resetForTest()
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                requests += "${request.method} ${path.substringAfter("/v1")}"
                answer(request)?.let { return it }
                return when {
                    path.endsWith("/capabilities") -> MockResponse().setBody("{\"recording_library\":true}")
                    "/chunks/" in path && request.method == "GET" -> MockResponse().setBody(Buffer().write(ByteArray(320)))
                    "/chunks/" in path -> MockResponse().setBody(JSONObject().put("sha256", request.getHeader("X-Content-SHA256")).toString())
                    "/recordings?" in path -> MockResponse().setBody(JSONObject().put("total", 2).put("data", JSONArray(listOf(remote("a").json(), remote("b").json()))).toString())
                    request.method == "GET" && "/recordings/" in path -> MockResponse().setBody("{\"uploaded\":[]}")
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        server.start()
        awaitStartupStamp(c)
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1L).putLong(NoteDeletion.NEWEST_PREF, 0L).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto")
        VoiceRecordingStore.resetForTest()
        store = VoiceRecordingStore.createForTest(File(c.noBackupFilesDir, "voice-library"), AesHistoryCipher.android())
        store.entries().forEach { store.delete(it.id) }
        queueRoot.deleteRecursively()
        space(800_000)
    }

    @After fun stop() {
        ServerJobs.resetForTest()
        server.shutdown(); queueRoot.deleteRecursively(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private fun space(free: Int) = listOf(store.root, store.root.parentFile!!).forEach { org.robolectric.shadows.ShadowStatFs.registerStats(it.path, 1_000_000, free, free) }
    private fun remote(id: String) = VoiceRecording(id, 5, 16000, chunks = 1, frames = 160, status = "complete")
    private fun take(id: String, at: Long = 10) {
        store.create(id, 16000); store.append(id, ByteArray(320)); store.modify(id) { it.copy(createdAt = at, status = "complete") }
    }
    private fun queueDelete(id: String) = VoiceRecordingStore(queueRoot, AesHistoryCipher.android()).importMember(id, "manifest",
        JSONObject().put("id", id).put("server", server.url("/").toString()).put("key", "token").put("http", true).toString().toByteArray())
    private fun pass() = runBlocking { VoiceSyncWorker.sync(c) { false } }
    private fun tap(button: Int) {
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(button)).performClick()
    }
    private fun finished(): String {
        compose.waitUntilIdling { !ServerJobs.busy }
        return ServerJobs.message?.invoke(c).orEmpty()
    }
    private fun fetched(id: String) = requests.count { it.startsWith("GET /recordings/$id/chunks/") }

    @Test fun `a meeting with more parts than audio segments restores from the server`() {
        answer = { if ("/transcript/" in it.path!!) MockResponse().setBody("{\"original\":\"turn\",\"text\":\"turn\"}") else null }
        runBlocking { VoiceServerClient(c).restore(store, remote("a").copy(transcriptChunks = 3)) }
        assertEquals(3, store.get("a").transcriptChunks)
    }

    @Test fun `a recording the server says is gone is not tried again by itself`() {
        take("take")
        answer = { if (it.method == "POST") MockResponse().setResponseCode(410) else null }
        assertEquals(ListenableWorker.Result.success(), pass())
    }

    @Test fun `a missing audio file is not tried again by itself`() {
        take("take")
        assertTrue(File(store.root, "take/audio-0").delete())
        assertEquals(ListenableWorker.Result.success(), pass())
    }

    @Test fun `an unreadable manifest is not tried again by itself, and the others go`() {
        take("take"); take("bad")
        File(store.root, "bad/manifest").writeBytes(ByteArray(40))
        assertEquals(ListenableWorker.Result.success(), pass())
        assertTrue("PUT /recordings/take/chunks/0" in requests)
    }

    @Test fun `a failure that can pass is tried again, also beside one that cannot`() {
        take("gone", 20); take("busy", 10)
        assertTrue(File(store.root, "gone/audio-0").delete())
        answer = { if (it.method == "PUT" && "/busy/chunks/" in it.path!!) MockResponse().setResponseCode(500) else null }
        assertEquals(ListenableWorker.Result.retry(), pass())
    }

    @Test fun `a restore stops when the server takes nothing, and says why`() {
        answer = { if ("/chunks/" in it.path!!) MockResponse().setResponseCode(503) else null }
        tap(R.string.server_restore_button)
        val said = finished()
        assertEquals(0, fetched("b"))
        assertEquals(c.getString(R.string.server_restored, 0) + "\n" + c.getString(R.string.l10n_srv_vs_needs_update), said)
    }

    private fun cannotGive(status: Int) {
        answer = { if ("/a/chunks/" in it.path!!) MockResponse().setResponseCode(status) else null }
        tap(R.string.server_restore_button)
        val said = finished()
        assertEquals(listOf("b"), store.ids())
        assertEquals(c.getString(R.string.server_restore_some_failed, 1, 1), said)
    }

    @Test fun `a part missing on the server does not hold back the rest of a restore`() = cannotGive(404)
    @Test fun `a recording gone from the server does not hold back the rest of a restore`() = cannotGive(410)
    @Test fun `a server fault on one recording does not hold back the rest of a restore`() = cannotGive(500)

    @Test fun `a restore stops when the network fails, and says why`() {
        answer = { if ("/chunks/" in it.path!!) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else null }
        tap(R.string.server_restore_button)
        val said = finished()
        assertEquals(0, fetched("b"))
        assertEquals(2, said.lines().size)
        assertEquals(c.getString(R.string.server_restored, 0), said.lines().first())
    }

    @Test fun `a restore stops when the phone has no room, and says why`() {
        space(0)
        tap(R.string.server_restore_button)
        assertEquals(c.getString(R.string.server_restored, 0) + "\n" + c.getString(R.string.problem_low_storage_save), finished())
    }

    @Test fun `Sync now never ends in what was synced while a server delete still waits`() {
        take("take"); queueDelete("old")
        answer = { if (it.method == "DELETE") MockResponse().setResponseCode(500) else null }
        tap(R.string.server_sync_now)
        assertEquals(c.getString(R.string.server_synced_count, 1) + "\n" + c.getString(R.string.server_deletes_waiting), finished())
    }

    @Test fun `Sync now after a partial failure also says how many synced`() {
        take("good", 20); take("bad", 10)
        answer = { if (it.method == "PUT" && "/bad/chunks/" in it.path!!) MockResponse().setResponseCode(500) else null }
        tap(R.string.server_sync_now)
        val said = finished().lines()
        assertEquals(c.getString(R.string.server_synced_count, 1), said.first())
        assertEquals(2, said.size)
    }

    @Test fun `changing the server's address stops a restore that is under way`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        answer = { if ("/a/chunks/" in it.path!!) { asked.countDown(); release.await(20, java.util.concurrent.TimeUnit.SECONDS) }; null }
        tap(R.string.server_restore_button)
        compose.waitUntilIdling { asked.count == 0L }
        Connections.pairServer(c, "GPU", server.url("/").toString().replace(server.hostName, "127.0.0.2"), "new-token", true, "m", "auto")
        release.countDown()
        finished()
        assertEquals(emptyList<String>(), store.ids())
        assertEquals(0, fetched("b"))
    }

    @Test fun `a recording deleted on this phone while a restore runs does not come back`() {
        answer = { if ("/a/chunks/" in it.path!!) store.delete("b"); null }
        tap(R.string.server_restore_button)
        assertEquals(c.getString(R.string.server_restored, 1), finished())
        assertEquals(listOf("a"), store.ids())
    }

    @Test fun `a note deleted while a restore runs does not get its audio back, though it had none here`() {
        val repo = TranscriptRepository.get(c)
        val entry = TranscriptEntry(text = "a note whose audio is on the server", recordingId = "b")
        assertTrue(runBlocking { repo.save(entry, repo.policy()) })
        answer = { if ("/a/chunks/" in it.path!!) assertNull(runBlocking { NoteDeletion.delete(c, entry.id, false) }); null }
        tap(R.string.server_restore_button)
        finished()
        assertEquals(listOf("a"), store.ids())
    }

    @Test fun `a changed address stops the old run even when the new key cannot be saved`() {
        val old = VoiceServerClient(c)
        var markDuring: Long? = null
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Connections.KEY && markDuring == null) { markDuring = PairedForgets.mark(); FakeAndroidKeyStore.failGetKey = { true } }
        }
        c.appPrefs().registerOnSharedPreferenceChangeListener(listener)
        ServerJobs.start { kotlinx.coroutines.awaitCancellation() }
        val moved = server.url("/").toString().replace(server.hostName, "127.0.0.2")
        assertTrue(runCatching { Connections.pairServer(c, "GPU", moved, "new-token", true, "m", "auto") }.isFailure)
        c.appPrefs().unregisterOnSharedPreferenceChangeListener(listener)
        FakeAndroidKeyStore.failGetKey = null
        assertEquals("a client built during the writes may send nothing", -1L, markDuring)
        compose.waitUntilIdling { !ServerJobs.busy }
        requests.clear()
        assertTrue(runCatching { runBlocking { old.capabilities() } }.isFailure)
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `a long transcript part is drawn one piece at a time`() {
        take("long")
        val words = "word ".repeat(3_000)
        store.text("long", 0, StudioText(words))
        compose.setContent { AudioOnlyDetail(c, store.get("long"), null, null, {}, {}) }
        fun drawn() = compose.onNodeWithTag("audio-part-text").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }
        compose.waitUntilIdling { drawn().isNotEmpty() }
        assertEquals(words.take(DRAWN_PIECE), drawn())
        compose.onNodeWithText(c.getString(R.string.notes_audio_next)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(words.substring(DRAWN_PIECE, 2 * DRAWN_PIECE), drawn())
        assertEquals("the stored text stays whole", words, store.text("long", 0).text)
    }

    @Test fun `Previous opens the earlier part at its last piece`() {
        take("long")
        val words = "word ".repeat(1_500)
        store.text("long", 0, StudioText(words)); store.text("long", 1, StudioText("next part"))
        compose.setContent { AudioOnlyDetail(c, store.get("long"), null, null, {}, {}) }
        fun drawn() = compose.onNodeWithTag("audio-part-text").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }
        fun tapText(id: Int) = compose.onNodeWithText(c.getString(id)).performScrollTo().performClick()
        compose.waitUntilIdling { drawn().isNotEmpty() }
        tapText(R.string.notes_audio_next); compose.waitForIdle()
        tapText(R.string.notes_audio_next)
        compose.waitUntilIdling { drawn() == "next part" }
        tapText(R.string.notes_audio_previous)
        compose.waitUntilIdling { drawn() != "next part" }
        assertEquals(words.substring(DRAWN_PIECE), drawn())
    }
}
