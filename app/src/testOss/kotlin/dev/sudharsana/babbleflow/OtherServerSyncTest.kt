package dev.sudharsana.babbleflow

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.work.ListenableWorker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Collections

/**
 * An update from 0.35.0, which wrote the selected speech service's address on a recording as it began: a recording stamped with another address is
 * skipped, and the rest of the library still syncs. In the oss tests because the fake server is plain HTTP, which the play build refuses.
 */
class OtherServerSyncTest : PolishStylesFixture() {
    @get:Rule val compose = createComposeRule()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var failChunks = false
    private lateinit var store: VoiceRecordingStore

    @Before fun startServer() {
        ServerJobs.resetForTest()
        PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val line = "${request.method} ${request.path!!.substringAfter("/v1")}"
                requests += line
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
        awaitStartupStamp(c)
        // Stamped long ago, so no recording made here is a leftover of an older version.
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1L).putLong(NoteDeletion.NEWEST_PREF, 0L).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto")
        // The worker runs only with a speech service set up: here the cloud service of a user who also paired a server.
        c.appPrefs().edit().putString("server_url", "https://api.cloud.example/v1").putBoolean("server_enabled", true).commit()
        VoiceRecordingStore.resetForTest()
        store = VoiceRecordingStore.get(c)
        store.entries().forEach { store.delete(it.id) }
    }
    @After fun stopServer() {
        ServerJobs.resetForTest()
        server.shutdown(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private fun recording(id: String, stamp: String) {
        store.create(id, 16000); store.append(id, ByteArray(3200) { 1 })
        store.modify(id) { it.copy(status = "complete", serverUrl = stamp) }
    }
    private fun paired() = VoiceServerClient(c).serverUrl
    /** What 0.35.0 could leave: a cloud service's address, none, the paired server's and another server's. */
    private fun library() {
        recording("cloud", "https://api.cloud.example/v1")
        recording("blank", "")
        recording("paired", paired())
        recording("other", "https://old-server.example/v1")
    }
    private fun sent(id: String) = requests.count { "/recordings/$id/chunks/" in it }
    private fun pass() = runBlocking { VoiceSyncWorker.sync(c) { false } }

    @Test fun `recordings stamped with another address are skipped, the rest sync and the pass succeeds`() {
        library()
        val before = listOf("cloud", "other").associateWith { store.get(it) }
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(1, sent("blank")); assertEquals(1, sent("paired"))
        assertEquals(0, requests.count { "/recordings/cloud" in it || "/recordings/other" in it })
        before.forEach { (id, record) -> assertEquals("nothing about $id changes", record, store.get(id)) }
        assertEquals(paired(), store.get("blank").serverUrl)
    }

    @Test fun `a library with nothing but other addresses makes no request and succeeds`() {
        recording("cloud", "https://api.cloud.example/v1")
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `a recording the server fails on does not hold back the others, and the pass runs again`() {
        library(); failChunks = true
        assertEquals(ListenableWorker.Result.retry(), pass())
        assertEquals(1, sent("blank")); assertEquals(1, sent("paired"))
    }

    private fun syncNowSays(expected: String) {
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_now)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `Sync now says how many recordings were left on the phone`() {
        library()
        syncNowSays(c.getString(R.string.server_synced_some_skipped, 2, 2))
    }

    @Test fun `Sync now leaves audio an older version left without a note, and does not count it as another server's`() {
        recording("old", "")
        recording("new", "")
        store.modify("old") { it.copy(createdAt = 1_000) }
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 2_000).putLong(NoteDeletion.NEWEST_PREF, 2_000).commit()
        syncNowSays(c.getString(R.string.server_synced_count, 1))
        assertEquals(0, sent("old")); assertEquals(1, sent("new"))
    }

    @Test fun `Sync now says only what it copied when none were left`() {
        recording("blank", "")
        syncNowSays(c.getString(R.string.server_synced_count, 1))
    }
}
