package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.io.File
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Deleting a generated clip also removes the plain copy that Share left in the cache. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeechJobsDeleteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val server = MockWebServer()
    @Volatile private var answer: (RecordedRequest) -> MockResponse = { MockResponse().setBody("{}") }

    @Before fun start() {
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
        server.start()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto", false)
    }

    @After fun stop() {
        server.shutdown(); File(c.noBackupFilesDir, "generated-speech").deleteRecursively(); File(c.cacheDir, "voice-exports").deleteRecursively()
        File(c.noBackupFilesDir, "voice-jobs").deleteRecursively()
        FakeAndroidKeyStore.remove()
    }

    private fun jobs() = VoiceRecordingStore(File(c.noBackupFilesDir, "voice-jobs"), AesHistoryCipher.android())

    /** A saved job as the screen stores it, shown through the screen's own loader. */
    private fun showSavedJob(url: String = VoiceServerClient(c).serverUrl) {
        val job = JSONObject().put("id", "job1").put("text", "hello").put("language", "en").put("status", "queued").put("created_at", 1L)
            .put("voice_id", "v").put("server", url)
        jobs().importMember("job1", "manifest", job.toString().toByteArray())
        compose.setContent { SpeechJobs(c, speechOn = false) }
        compose.waitUntilIdling { shown("hello") }
    }
    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun tap(id: Int) = compose.onNodeWithText(c.getString(id)).performClick()
    private fun gone() = jobs().ids().isEmpty()
    private fun generated() = VoiceRecordingStore(File(c.noBackupFilesDir, "generated-speech"), AesHistoryCipher.android())
    private fun sharedCopy() = File(c.cacheDir, "voice-exports/BabbleScribe-generated-job1.wav")

    private fun saveJob(id: String, createdAt: Long) {
        val job = JSONObject().put("id", id).put("text", id).put("language", "en").put("status", "complete").put("created_at", createdAt)
            .put("voice_id", "v").put("server", VoiceServerClient(c).serverUrl)
        jobs().importMember(id, "manifest", job.toString().toByteArray())
    }
    private fun saveAudio() = generated().run { create("job1", 16000); append("job1", ByteArray(3200) { 1 }); modify("job1") { it.copy(status = "synthetic") } }

    @Test fun `a Share still writing when Delete is tapped leaves no plain copy`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        // Holds the Share's background write at the moment it asks where to write.
        val held = object : android.content.ContextWrapper(c) {
            override fun getCacheDir(): File {
                if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper() && !finished.get()) {
                    entered.countDown(); release.await(20, java.util.concurrent.TimeUnit.SECONDS); finished.set(true)
                }
                return super.getCacheDir()
            }
        }
        saveJob("job1", 1); saveAudio()
        compose.setContent { SpeechJobs(held, speechOn = true) }
        compose.waitUntilIdling { shown(c.getString(R.string.l10n_st_sj_share)) }
        tap(R.string.l10n_st_sj_share)
        compose.waitUntilIdling { entered.count == 0L }
        tap(R.string.l10n_st_sj_delete)
        compose.waitUntilIdling { gone() }
        release.countDown()
        repeat(20) { Thread.sleep(50); compose.mainClock.advanceTimeBy(100); compose.waitForIdle() }
        assertTrue(finished.get())
        assertFalse(sharedCopy().exists())
    }

    @Test fun `a shared copy that cannot be removed is not reported as deleted, and Delete can be tapped again`() {
        answer = { r ->
            when {
                r.path!!.endsWith("/audio") -> MockResponse().setBody(wav())
                r.method == "GET" -> MockResponse().setBody("{\"status\":\"complete\"}")
                else -> MockResponse().setBody("{}")
            }
        }
        saveJob("job1", 1); saveAudio()
        // A folder with something in it, where the copy would be: it cannot be removed.
        val inside = File(sharedCopy(), "x").apply { parentFile!!.mkdirs(); writeText("x") }
        compose.setContent { SpeechJobs(c, speechOn = true) }
        compose.waitUntilIdling { shown("job1") }
        tap(R.string.l10n_st_sj_delete)
        compose.waitUntilIdling { shown(c.getString(R.string.recordings_action_failed)) }
        assertFalse("the job stays", gone())
        assertFalse(shown(c.getString(R.string.speech_server_copy_may_remain)))
        // Asked for again, the job is checked and downloaded as usual and stays.
        compose.waitUntilIdling { shown(c.getString(R.string.l10n_st_sj_check)) }
        tap(R.string.l10n_st_sj_check)
        compose.waitUntilIdling { shown(c.getString(R.string.l10n_st_sj_again)) }
        compose.waitForIdle()
        assertFalse(gone())
        assertEquals(listOf("job1"), generated().ids())
        inside.delete()
        tap(R.string.l10n_st_sj_delete)
        compose.waitUntilIdling { gone() }
        assertFalse(sharedCopy().exists())
    }

    @Test fun `deleting a second job keeps the notice of the first`() {
        answer = { r -> if (r.path!!.endsWith("/job1")) MockResponse().setResponseCode(500) else MockResponse().setBody("{}") }
        saveJob("job1", 2); saveJob("job2", 1)
        compose.setContent { SpeechJobs(c, speechOn = true) }
        compose.waitUntilIdling { shown("job2") }
        fun deleteFirst() = compose.onAllNodesWithText(c.getString(R.string.delete))[0].performClick()
        deleteFirst()
        compose.waitUntilIdling { shown(c.getString(R.string.speech_server_copy_may_remain)) && !shown("job1") }
        deleteFirst()
        compose.waitUntilIdling { gone() && !shown("job2") }
        compose.waitForIdle()
        assertTrue(shown(c.getString(R.string.speech_server_copy_may_remain)))
    }

    @Test fun `a job with no audio can be deleted when the server cannot be reached, and the screen says a copy may remain`() {
        answer = { MockResponse().setResponseCode(500) }
        showSavedJob()
        tap(R.string.delete)
        compose.waitUntilIdling { shown(c.getString(R.string.speech_server_copy_may_remain)) }
        assertTrue(gone())
    }

    @Test fun `a job made on another server is still deleted from this phone, with the same notice`() {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        answer = { asked.incrementAndGet(); MockResponse().setBody("{}") }
        showSavedJob("https://elsewhere.example")
        tap(R.string.delete)
        compose.waitUntilIdling { shown(c.getString(R.string.speech_server_copy_may_remain)) }
        assertTrue(gone())
        assertEquals("nothing is asked of a server that never had it", 0, asked.get())
    }

    @Test fun `a cancelled server delete shows no notice`() {
        showSavedJob()
        tap(R.string.delete)
        compose.waitUntilIdling { gone() && !shown("hello") }
        compose.waitForIdle()
        assertFalse(shown(c.getString(R.string.speech_server_copy_may_remain)))
    }

    private fun wav(): okio.Buffer = okio.Buffer().writeUtf8("RIFF").writeIntLe(36 + 3200).writeUtf8("WAVEfmt ").writeIntLe(16)
        .writeShortLe(1).writeShortLe(1).writeIntLe(16000).writeIntLe(32000).writeShortLe(2).writeShortLe(16)
        .writeUtf8("data").writeIntLe(3200).write(ByteArray(3200) { 1 })

    @Test fun `a check that is still running does not bring a deleted job back`() {
        // The server cannot be told to stop, and finishes the speech right after the delete.
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val polls = java.util.concurrent.atomic.AtomicInteger()
        answer = { r ->
            when {
                r.method == "DELETE" -> { finished.set(true); MockResponse().setResponseCode(500) }
                r.path!!.endsWith("/audio") -> MockResponse().setBody(wav())
                else -> { if (r.method == "GET") polls.incrementAndGet(); MockResponse().setBody("{\"status\":\"${if (finished.get()) "complete" else "running"}\"}") }
            }
        }
        showSavedJob()
        tap(R.string.l10n_st_sj_check)
        compose.waitUntilIdling { polls.get() > 0 }
        tap(R.string.delete)
        compose.waitUntilIdling { finished.get() && shown(c.getString(R.string.speech_server_copy_may_remain)) }
        repeat(30) { compose.mainClock.advanceTimeBy(500); Thread.sleep(50); compose.waitForIdle() }
        assertTrue(gone())
        assertTrue(VoiceRecordingStore(File(c.noBackupFilesDir, "generated-speech"), AesHistoryCipher.android()).ids().isEmpty())
    }

    @Test fun `a Cancel still waiting for the server does not bring a deleted job back`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val deletes = java.util.concurrent.atomic.AtomicInteger()
        val answered = java.util.concurrent.atomic.AtomicBoolean()
        answer = { r ->
            if (r.method == "DELETE" && deletes.incrementAndGet() == 1) { release.await(20, java.util.concurrent.TimeUnit.SECONDS); answered.set(true) }
            MockResponse().setBody("{}")
        }
        showSavedJob()
        tap(R.string.l10n_st_sj_cancel)
        compose.waitUntilIdling { deletes.get() == 1 }
        tap(R.string.delete)
        compose.waitUntilIdling { gone() }
        release.countDown()
        compose.waitUntilIdling { answered.get() && deletes.get() == 2 }
        Thread.sleep(300)
        compose.waitForIdle()
        assertTrue(gone())
    }

    @Test fun `Delete removes the shared plain copy and leaves another clip's`() {
        val generated = VoiceRecordingStore(File(c.noBackupFilesDir, "generated-speech"), AesHistoryCipher.android())
        generated.create("job1", 16000); generated.append("job1", ByteArray(3200) { 1 }); generated.modify("job1") { it.copy(status = "synthetic") }
        val exports = File(c.cacheDir, "voice-exports").apply { mkdirs() }
        val shared = File(exports, "BabbleScribe-generated-job1.wav").apply { writeBytes(ByteArray(10)) }
        val other = File(exports, "BabbleScribe-generated-job2.wav").apply { writeBytes(ByteArray(10)) }
        val job = JSONObject().put("id", "job1").put("text", "hello").put("language", "en").put("status", "complete").put("created_at", 1L)
            .put("voice_id", "v").put("server", VoiceServerClient(c).serverUrl)
        compose.setContent { SpeechJobs(c, speechOn = true, loadJobs = { listOf(job) }) }
        val delete = c.getString(R.string.l10n_st_sj_delete)
        compose.waitUntilIdling { compose.onAllNodesWithText(delete).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(delete).performClick()
        compose.waitUntilIdling { !shared.exists() }
        assertFalse(shared.exists())
        assertTrue(other.exists())
    }
}
