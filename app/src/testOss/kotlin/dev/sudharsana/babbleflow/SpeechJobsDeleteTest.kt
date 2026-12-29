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

    @Before fun start() {
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("{}")
        }
        server.start()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto", false)
    }

    @After fun stop() {
        server.shutdown(); File(c.noBackupFilesDir, "generated-speech").deleteRecursively(); File(c.cacheDir, "voice-exports").deleteRecursively()
        FakeAndroidKeyStore.remove()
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
