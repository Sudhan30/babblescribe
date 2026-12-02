package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Every HTTP client factory and the gates that survived mutation in the first audit. Play only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PlayClientsTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val context get() = RuntimeEnvironment.getApplication()

    private fun refusesPlainHttp(client: OkHttpClient) {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("secret"))
            server.start()
            val e = runCatching { client.newCall(Request.Builder().url(server.url("/")).header("Authorization", "Bearer k").build()).execute().close() }.exceptionOrNull()
            assertTrue("expected IOException, got $e", e is IOException)
            assertEquals(Distribution.HTTPS_ONLY, e?.message)
            assertEquals("nothing may reach the server", 0, server.requestCount)
        }
    }

    @Test fun `TextCall client refuses plain http`() = refusesPlainHttp(TextCall.client(10))
    @Test fun `TextCall own network client refuses plain http`() = refusesPlainHttp(TextCall.client(10, ownNetworkOnly = true))
    @Test fun `BalanceClient client refuses plain http`() = refusesPlainHttp(BalanceClient.client())
    @Test fun `SpeechHttp shared client refuses plain http`() = refusesPlainHttp(SpeechHttp.SHARED_CLIENT)

    @Test fun `the VoiceServerClient client refuses plain http`() {
        val field = VoiceServerClient::class.java.getDeclaredField("client").apply { isAccessible = true }
        refusesPlainHttp(field.get(null) as OkHttpClient)
    }

    @Test fun `model discovery refuses an http profile before any request`() {
        MockWebServer().use { server ->
            server.start()
            val profile = ProviderProfile("p", "Home", "text", "chat", server.url("/v1").toString(), "m", allowHttp = true, allowNoKey = true)
            val e = runCatching { runBlocking { discoverModels(profile, "key") } }.exceptionOrNull()
            assertEquals(Distribution.HTTPS_ONLY, e?.message)
            assertEquals(0, server.requestCount)
        }
    }

    // Gates that must not be removable without a test failing.

    @Test fun `rememberSpeechEnabled never asks the server in a build without personal voice`() {
        val asked = AtomicInteger()
        var enabled = true
        compose.setContent {
            enabled = rememberSpeechEnabled(context) { asked.incrementAndGet(); true }
            Text("probe done")
        }
        compose.onNodeWithText("probe done").assertExists()
        compose.waitForIdle()
        assertEquals(0, asked.get())
        assertEquals(false, enabled)
    }

    @Test fun `generated speech stays hidden even when a job is stored on the phone`() {
        val stored = JSONObject().put("id", "job1").put("text", "hello there").put("language", "en").put("status", "complete").put("created_at", 1L)
        compose.setContent { SpeechJobs(context, speechOn = true, loadJobs = { listOf(stored) }) }
        compose.waitForIdle()
        compose.onNodeWithText("Generated speech").assertDoesNotExist()
        compose.onNodeWithText("hello there").assertDoesNotExist()
    }
}
