package dev.sudharsana.babbleflow

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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

/**
 * Restore and Sync now on the GPU server screen, and reading the pairing. In the oss tests because the fake server is plain HTTP, which the play
 * build refuses.
 */
class ServerJobsTest : PolishStylesFixture() {
    @get:Rule val compose = createComposeRule()
    private val server = MockWebServer()
    @Volatile private var onChunk: (String) -> Unit = {}
    @Volatile private var transcript = ""
    @Volatile private var failWith: String? = null
    private val cryptThreads = Collections.synchronizedList(mutableListOf<Thread>())
    private lateinit var store: VoiceRecordingStore
    private val queueRoot get() = File(c.noBackupFilesDir, "voice-deletions")
    private var shown by mutableStateOf(true)

    @Before fun start() {
        ServerJobs.resetForTest()
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                failWith?.let { return MockResponse().setResponseCode(500).setBody(it) }
                return when {
                    "/transcript/" in path -> MockResponse().setBody(transcript)
                    "/chunks/" in path -> { onChunk(path.substringAfter("/recordings/").substringBefore('/')); MockResponse().setBody(Buffer().write(ByteArray(320))) }
                    "/recordings?" in path -> MockResponse().setBody(JSONObject().put("total", 2).put("data", JSONArray(listOf(remote("a").json(), remote("b").json()))).toString())
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        server.start()
        awaitStartupStamp(c)
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1L).putLong(NoteDeletion.NEWEST_PREF, 0L).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto")
        val inner = AesHistoryCipher.android()
        VoiceRecordingStore.resetForTest()
        store = VoiceRecordingStore.createForTest(File(c.noBackupFilesDir, "voice-library"), object : HistoryCipher {
            override fun encrypt(value: ByteArray, aad: ByteArray): ByteArray { cryptThreads += Thread.currentThread(); return inner.encrypt(value, aad) }
            override fun decrypt(value: ByteArray, aad: ByteArray): ByteArray { cryptThreads += Thread.currentThread(); return inner.decrypt(value, aad) }
        })
        store.entries().forEach { store.delete(it.id) }
        queueRoot.deleteRecursively()
        // Robolectric reports no free space for a path it was not told about, and a restore asks before each piece.
        listOf(store.root, store.root.parentFile!!).forEach { org.robolectric.shadows.ShadowStatFs.registerStats(it.path, 1_000_000, 900_000, 800_000) }
    }

    @After fun stop() {
        ServerJobs.resetForTest()
        server.shutdown(); queueRoot.deleteRecursively(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private fun remote(id: String) = VoiceRecording(id, 5, 16000, chunks = 1, frames = 160, status = "complete")

    private fun tapRestore() {
        compose.setContent { if (shown) ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_restore_button)).performClick()
    }
    private fun finished() = compose.waitUntilIdling { !ServerJobs.busy }
    private fun says(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `a restore stores what it downloads off the calling thread`() {
        cryptThreads.clear()
        runBlocking { VoiceServerClient(c).restore(store, remote("a")) }
        assertTrue(cryptThreads.isNotEmpty())
        assertFalse(Thread.currentThread() in cryptThreads)
    }

    @Test fun `a restore goes on when the screen is left, and says what it did on return`() {
        val left = java.util.concurrent.CountDownLatch(1)
        onChunk = { left.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        tapRestore()
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        left.countDown()
        finished()
        assertEquals(listOf("a", "b"), store.ids().sorted())
        compose.runOnIdle { shown = true }
        says(c.getString(R.string.server_restored, 2))
    }

    @Test fun `Delete all ends a restore that is under way`() {
        onChunk = { if (it == "b") store.clearAll() }
        tapRestore()
        finished()
        assertEquals(emptyList<String>(), store.ids())
        assertEquals("", ServerJobs.message!!(c))
    }

    @Test fun `a recording deleted while a restore runs stays deleted`() {
        onChunk = {
            if (it == "a") VoiceRecordingStore(queueRoot, AesHistoryCipher.android()).importMember("b", "manifest",
                JSONObject().put("id", "b").put("server", server.url("/").toString()).put("key", "token").put("http", true).toString().toByteArray())
        }
        tapRestore()
        finished()
        assertEquals(listOf("a"), store.ids())
        says(c.getString(R.string.server_restored, 1))
    }

    @Test fun `Sync now says why nothing was synced before older recordings are told apart`() {
        c.appPrefs().edit().remove(NoteDeletion.NEWEST_PREF).commit()
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_now)).performClick()
        says(c.getString(R.string.server_sync_not_ready))
    }

    @Test fun `the section says automatic sync waits for the person's OK, until it is given`() {
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, held = true))), validate = false)
        compose.setContent { ServerSyncSection(c) }
        says(c.getString(R.string.server_sync_waits_ok))
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1))), validate = false)
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.server_sync_waits_ok)).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun `a server paired again between reading the address and the token gives the new pair`() {
        val moved = server.url("/").toString().replace(server.hostName, "127.0.0.2")
        var changed = false
        val (config, key) = PairedServer.capture(c) {
            if (!changed) { changed = true; Connections.pairServer(c, "GPU", moved, "new-token", true, "m", "auto") }
        }
        assertEquals(moved.trim() to "new-token", config.baseUrl to key)
    }

    @Test fun `a restore takes a transcript part as large as the app stores`() {
        val words = "y".repeat(400_000)
        transcript = JSONObject().put("original", words).put("text", words).toString()
        runBlocking { VoiceServerClient(c).restore(store, remote("a").copy(transcriptChunks = 1)) }
        assertEquals(words, store.text("a", 0).original)
    }

    @Test fun `a restore stops when the phone runs low on space, and leaves nothing behind`() {
        var asked = 0
        val two = remote("a").copy(chunks = 3, frames = 480)
        assertThrows(LowStorage::class.java) {
            runBlocking { VoiceServerClient(c).restore(store, two, freeBytes = { if (asked++ == 0) Long.MAX_VALUE else 0L }) }
        }
        assertEquals(emptyList<String>(), store.ids())
        assertTrue(store.root.parentFile!!.listFiles().orEmpty().none { it.name.startsWith("voice-restore-") })
    }

    @Test fun `a failed upload keeps a fixed line in the recording, not what the failure said`() {
        store.create("a", 16000); store.append("a", ByteArray(320)); store.modify("a") { it.copy(status = "complete") }
        failWith = "{\"detail\":\"words from the server\"}"
        assertThrows(Exception::class.java) { runBlocking { VoiceServerClient(c).sync(store, "a") } }
        assertEquals(RecordingMessages.SYNC_PENDING, store.get("a").message)
        assertEquals(c.getString(R.string.l10n_srv_vs_sync_pending), RecordingMessages.show(c, store.get("a").message))
    }
}
