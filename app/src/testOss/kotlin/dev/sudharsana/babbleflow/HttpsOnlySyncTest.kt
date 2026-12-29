package dev.sudharsana.babbleflow

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.work.ListenableWorker
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * With an http address nothing of the recording sync goes unless the person taps Sync now. The fake server is on this machine, so the tests say it
 * is not this phone and it stands for one on the network.
 */
class HttpsOnlySyncTest : PolishStylesFixture() {
    @get:Rule val compose = createComposeRule()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var store: VoiceRecordingStore
    private val queueRoot get() = File(c.noBackupFilesDir, "voice-deletions")
    /** An https address that answers nothing: a request to it is seen by the pass or the drain failing. */
    private val secure = "https://gpu.invalid/"

    @Before fun start() {
        ServerJobs.resetForTest(); PairedForgets.resetForTest()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += "${request.method} ${request.path!!.substringAfter("/v1")}"
                return MockResponse().setBody(when {
                    request.path!!.endsWith("/capabilities") -> "{\"recording_library\":true}"
                    request.method == "GET" -> "{\"uploaded\":[]}"
                    "/chunks/" in request.path!! -> "{\"sha256\":\"${request.getHeader("X-Content-SHA256")}\"}"
                    else -> "{}"
                })
            }
        }
        server.start()
        awaitStartupStamp(c)
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1L).putLong(NoteDeletion.NEWEST_PREF, 0L).commit()
        UnattendedSync.isThisPhone = { false }
        VoiceRecordingStore.resetForTest()
        store = VoiceRecordingStore.get(c)
        store.entries().forEach { store.delete(it.id) }
        queueRoot.deleteRecursively()
        store.create("take", 16000); store.append("take", ByteArray(320)); store.modify("take") { it.copy(status = "complete") }
    }

    @After fun stop() {
        UnattendedSync.resetForTest(); ServerJobs.resetForTest()
        server.shutdown(); queueRoot.deleteRecursively(); VoiceRecordingStore.resetForTest(); PhoneOnly.reset(); bindPhoneOnlyOff(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest()
    }

    private val plain get() = server.url("/").toString()
    private fun pair(address: String) = Connections.pairServer(c, "GPU", address, "token", true, "m", "auto")
    private fun queue() = VoiceRecordingStore(queueRoot, AesHistoryCipher.android())
    private fun queueDelete(address: String) = queue().importMember("deleted", "manifest",
        JSONObject().put("id", "deleted").put("server", address).put("key", "token").put("http", address.startsWith("http:")).toString().toByteArray())
    private fun waiting() = VoiceDeletionQueue.queuedIds(c)
    private fun pass() = runBlocking { VoiceSyncWorker.sync(c) { false } }
    private fun drain(acting: Boolean = false) = runBlocking { VoiceDeletionQueue.drain(c, acting) }

    @Test fun `the background pass sends an http address nothing, and does not ask to run again`() {
        pair(plain)
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(emptyList<String>(), requests.toList())
        assertEquals(0, store.get("take").syncedChunks)
    }

    @Test fun `an https address is still synced to by itself`() {
        pair(secure)
        assertEquals("tried, and the address answers nothing", ListenableWorker.Result.retry(), pass())
    }

    @Test fun `a delete for an http address stays until Sync now`() {
        pair(plain); queueDelete(plain)
        assertTrue("held is not unfinished", drain())
        assertEquals(ListenableWorker.Result.success(), pass())
        assertEquals(emptyList<String>(), requests.toList())
        assertEquals(setOf("deleted"), waiting())
        assertTrue(drain(acting = true))
        assertEquals(listOf("DELETE /recordings/deleted"), requests.toList())
        assertEquals(emptySet<String>(), waiting())
    }

    @Test fun `a delete is judged by its own address, not the paired one`() {
        pair(plain); queueDelete(secure)
        assertFalse("sent to, and it answers nothing", drain())
        queueRoot.deleteRecursively()
        pair(secure); queueDelete(plain)
        assertTrue(drain())
        assertEquals(emptyList<String>(), requests.toList())
        assertEquals(setOf("deleted"), waiting())
    }

    @Test fun `Sync now sends recordings and held deletes over http`() {
        pair(plain); queueDelete(plain)
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_now)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.server_synced_count, 1)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("DELETE /recordings/deleted" in requests)
        assertTrue("PUT /recordings/take/chunks/0" in requests)
        assertEquals(emptySet<String>(), waiting())
    }

    @Test fun `the section says an http address needs a tap, in place of the OK line`() {
        pair(plain)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, held = true))), validate = false)
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_needs_https)).assertExists()
        compose.onNodeWithText(c.getString(R.string.server_sync_waits_ok)).assertDoesNotExist()
    }

    @Test fun `the section says nothing about https for an https address`() {
        pair(secure)
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_needs_https)).assertDoesNotExist()
    }

    @Test fun `with sync off the https line stays while a server delete waits`() {
        pair(plain); queueDelete(plain)
        c.appPrefs().edit().putBoolean("voice_server_sync", false).commit()
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_needs_https)).assertExists()
    }

    @Test fun `with sync off and nothing waiting there is no https line`() {
        pair(plain)
        c.appPrefs().edit().putBoolean("voice_server_sync", false).commit()
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_needs_https)).assertDoesNotExist()
    }

    @Test fun `a delete held for an older http server is named beside an https server`() {
        queueDelete(plain)
        pair(secure)
        compose.setContent { ServerSyncSection(c) }
        compose.onNodeWithText(c.getString(R.string.server_sync_needs_https)).assertExists()
    }

    private fun dialog() = compose.setContent {
        NoteDeleteDialog(offerServer = true, alsoServer = true, refusal = null, enabled = true, onAlsoServer = {}, onConfirm = {}, onDismiss = {}, serverWaits = false)
    }

    @Test fun `deleting with an http address says the server copy waits for Sync now`() {
        pair(plain); dialog()
        compose.onNodeWithText(c.getString(R.string.delete_note_server_needs_https)).assertExists()
    }

    @Test fun `deleting with an https address says no such thing`() {
        pair(secure); dialog()
        assertTrue(compose.onAllNodesWithTag("delete-server-needs-https").fetchSemanticsNodes().isEmpty())
    }
}
