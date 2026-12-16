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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.IOException

/** The Play flavor is HTTPS only and hides personal voice (ADR-007 owner decisions). Runs only under `testPlayDebugUnitTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PlayFlavorTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val context get() = RuntimeEnvironment.getApplication()
    private val httpConnection = Connection("c1", "Home server", ConnectionKind.OPENAI_COMPATIBLE, "http://192.168.1.20:8000/v1", allowHttp = true, allowNoKey = true)

    @Test fun `the gates read the play values`() {
        assertFalse(BuildConfig.ALLOW_PLAIN_HTTP)
        assertFalse(BuildConfig.PERSONAL_VOICE)
        assertFalse(Distribution.allowPlainHttp)
        assertFalse(Distribution.personalVoice)
    }

    // HTTPS only.

    @Test fun `a saved http server is refused at request time with a clear message`() {
        val e = runCatching { ServerConfig("http://192.168.1.20:8000", allowHttp = true).endpoint() }.exceptionOrNull()
        assertEquals(Distribution.HTTPS_ONLY, e?.message)
        assertTrue(Distribution.HTTPS_ONLY.contains("HTTPS"))
    }

    @Test fun `https still works`() {
        assertEquals("https://dictation.example.com/v1/audio/transcriptions", ServerConfig("https://dictation.example.com").endpoint())
    }

    @Test fun `every profile and connection path refuses http`() {
        val profile = httpConnection.asProfile(Task.POLISH, "m")
        assertEquals(Distribution.HTTPS_ONLY, runCatching { profile.endpoint() }.exceptionOrNull()?.message)
        assertEquals(Distribution.HTTPS_ONLY, runCatching { httpConnection.validate("") }.exceptionOrNull()?.message)
        assertEquals(Distribution.HTTPS_ONLY, runCatching { httpConnection.asProfile(Task.SPEECH, "m").endpoint() }.exceptionOrNull()?.message)
    }

    @Test fun `the editor shows the HTTPS only note in the phone's language, whatever the opt in`() {
        val p = runCatching { httpConnection.validate("") }.exceptionOrNull() as ConnectionProblem
        assertEquals(ConnectionNote.HTTPS_ONLY, p.note)
        assertEquals(context.getString(R.string.cm_https_only), p.userProblem(context))
        val cfg = CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, "http://192.168.1.20:8000/v1", "m", allowHttp = true)
        assertEquals(ConnectionNote.HTTPS_ONLY, (runCatching { cfg.endpoint() }.exceptionOrNull() as ConnectionProblem).note)
    }

    @Test fun `a plain http request never leaves a client even with the opt in and a private host`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("secret"))
            server.start()
            val client = OkHttpClient.Builder().privateHttpOnly().build()
            val e = runCatching { client.newCall(Request.Builder().url(server.url("/")).build()).execute().close() }.exceptionOrNull()
            assertTrue(e is IOException)
            assertEquals(Distribution.HTTPS_ONLY, e?.message)
            assertEquals("no request reached the server", 0, server.requestCount)
        }
    }

    @Test fun `a restored http connection is kept and marked as needing https`() {
        val restored = Connection.fromJson(JSONObject(httpConnection.json().toString()))
        assertTrue(restored.allowHttp)
        assertEquals("http://192.168.1.20:8000/v1", restored.baseUrl)
        assertTrue(connectionSummary(context, restored, emptyList()).endsWith(needsHttpsSuffix(context)))
        val https = restored.copy(baseUrl = "https://home.example.com/v1")
        assertFalse(connectionSummary(context, https, emptyList()).contains("Needs HTTPS"))
    }

    @Test fun `the plain http preset is not offered`() {
        assertTrue(CONNECTION_PRESETS.any { it.title.startsWith("Ollama") })
        assertTrue(offeredPresets.none { it.baseUrl.startsWith("http://") })
        assertTrue(offeredPresets.any { it.title == "OpenAI" })
        assertTrue(CONNECTION_PRESETS.any { it.title == "Local Whisper server" })
        assertTrue("the plain HTTP Whisper preset is the GitHub build only", offeredPresets.none { it.title == "Local Whisper server" })
        assertTrue(offeredPresets.any { it.title == "Together" && it.baseUrl == "https://api.together.ai/v1" })
    }

    @Test fun `the merged network security config forbids cleartext`() {
        val parser = context.resources.getXml(R.xml.network_security_config)
        var base: Boolean? = null
        var anyTrue = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            val value = parser.getAttributeValue(null, "cleartextTrafficPermitted")
            if (parser.name == "base-config") base = value.toBoolean()
            if (value == "true") anyTrue = true
        }
        assertEquals(false, base)
        assertFalse(anyTrue)
    }

    // Personal voice hidden.

    @Test fun `the speech feature never renders`() {
        compose.setContent { SpeechFeature(true) { Text("Speak in my voice") } }
        compose.onNodeWithText("Speak in my voice").assertDoesNotExist()
    }

    @Test fun `every personal voice call refuses before any network`() {
        val client = VoiceServerClient(context, ServerConfig("https://voice.example.com", allowHttp = false), "fixture-token")
        val calls: List<suspend () -> Unit> = listOf(
            { client.voices() },
            { client.consentChallenge("en") },
            { client.deleteVoice("v1") },
            { client.submit("speech", "hello", "en", "v1") },
            { client.downloadSpeech("j1") },
            { client.approveVoice(VoiceRecording("r1", 0L, 16000), 0, 1000, "en", "hi", "ch", ByteArray(0)) },
        )
        for (call in calls) {
            val e = runCatching { runBlocking { call() } }.exceptionOrNull()
            assertEquals(Distribution.PERSONAL_VOICE_OFF, e?.message)
        }
        assertFalse(runBlocking { client.speechEnabled() })
    }

    @Test fun `no release override can bring cleartext back into the play variant`() {
        // Unit tests run from app/. AGP merges playRelease, release, play, main (highest first).
        for (dir in listOf("playRelease", "release", "play", "main")) {
            val file = java.io.File("src/$dir/res/xml/network_security_config.xml")
            if (!file.isFile) continue
            assertFalse("$dir config must not permit cleartext", file.readText().contains(Regex("""cleartextTrafficPermitted\s*=\s*"true"""")))
        }
        assertTrue(java.io.File("src/play/res/xml/network_security_config.xml").isFile)
    }
}
