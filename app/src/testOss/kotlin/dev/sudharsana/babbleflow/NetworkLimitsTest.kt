package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The bounds on what a server may send, one send for each text request, HTTP/1.1, and the plain HTTP warning for a setup code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NetworkLimitsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val server = MockWebServer()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        server.start()
    }

    @After fun teardown() {
        server.shutdown()
        FakeAndroidKeyStore.remove()
    }

    private fun post() = Request.Builder().url(server.url("/v1/x")).post("words".toRequestBody()).build()

    private fun speech(text: String, words: List<TimedWord>? = null): SpeechOutcome = runBlocking {
        server.enqueue(MockResponse().setBody(text))
        SpeechHttp.execute(SpeechHttp.SHARED_CLIENT, post(), StepDeadline.SINGLE_STEP) {
            SpeechOutcome.Text(SpeechHttp.cappedBody(it)!!, null, words = words)
        }
    }

    @Test fun `an answer with more words than a minute of speech can hold is refused whole`() {
        val outcome = speech("a ".repeat(500_000))
        assertTrue(outcome is SpeechOutcome.Failed)
        assertEquals(SpeechHttp.TOO_LARGE, (outcome as SpeechOutcome.Failed).note)
        assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
    }

    @Test fun `the longest allowed answer keeps every word, also in Japanese`() {
        val japanese = "こ".repeat(SpeechHttp.MAX_PART_CHARS)
        assertEquals(japanese, (speech(japanese) as SpeechOutcome.Text).text)
        assertTrue(speech(japanese + "こ") is SpeechOutcome.Failed)
    }

    @Test fun `word times that carry more words than the limit are dropped and the text is kept`() {
        val many = List(2 * SpeechHttp.MAX_PART_CHARS / 100 + 1) { TimedWord("w".repeat(100), 0, 1) }
        val outcome = speech("hello", many) as SpeechOutcome.Text
        assertEquals("hello", outcome.text)
        assertNull(outcome.words)
        assertEquals(1, (speech("hello", listOf(TimedWord("hello", 0, 1))) as SpeechOutcome.Text).words?.size)
    }

    /** The server answers [first] and then a success: the client must not ask a second time by itself. */
    private fun sends(client: OkHttpClient, first: MockResponse): Int {
        val before = server.requestCount
        server.enqueue(first)
        server.enqueue(MockResponse().setBody("{}"))
        client.newCall(post()).execute().use { }
        val sent = server.requestCount - before
        // The unused answer must not be left for the next case.
        if (sent == 1) client.newCall(Request.Builder().url(server.url("/drain")).build()).execute().use { }
        return sent
    }

    @Test fun `no text or speech client sends a body twice after a 503 or a 408`() {
        val clients = listOf(TextCall.client(10), TextCall.client(10, ownNetworkOnly = true), SpeechHttp.SHARED_CLIENT)
        for (client in clients) {
            assertEquals(1, sends(client, MockResponse().setResponseCode(503).setHeader("Retry-After", "0")))
            assertEquals(1, sends(client, MockResponse().setResponseCode(408)))
        }
    }

    @Test fun `a request to the paired server is not sent twice`() {
        val client = VoiceServerClient(c, ServerConfig(server.url("/").toString(), allowHttp = true), "fixture-token")
        for (first in listOf(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"), MockResponse().setResponseCode(408))) {
            val before = server.requestCount
            server.enqueue(first)
            server.enqueue(MockResponse().setBody("""{"text":"again"}"""))
            runCatching { runBlocking { client.rewrite("words", "clean", "note", "", false) } }
            assertEquals(1, server.requestCount - before)
            client.let { TextCall.client(5).newCall(Request.Builder().url(server.url("/drain")).build()).execute().use { } }
        }
    }

    @Test fun `every client of the shared gate speaks HTTP 1_1 only`() {
        for (client in listOf(OkHttpClient.Builder().privateHttpOnly().build(), TextCall.client(5), SpeechHttp.SHARED_CLIENT)) {
            assertEquals(listOf(okhttp3.Protocol.HTTP_1_1), client.protocols)
        }
    }

    private val httpCode = """{"version":1,"base_url":"http://192.168.1.5:8000","api_key":"tok-1","model":"whisper-large-v3","language":"auto","allow_http":true}"""
    private val warning get() = c.getString(R.string.l10n_srv_allow_http_sub)

    @Test fun `the guided confirm says when a setup code turns plain HTTP on`() {
        compose.setContent { BabbleFlowTheme(false) { GuidedServerPath(c, c.appPrefs(), onByHand = {}, onConfirmed = {}, onClose = {}) } }
        compose.onNodeWithTag("guided-server-code-field").performTextInput(httpCode)
        compose.onNodeWithText("Import code").performClick()
        compose.onNodeWithText(warning).assertIsDisplayed()
    }

    @Test fun `the guided confirm warns for every spelling of an unencrypted address`() {
        compose.setContent { BabbleFlowTheme(false) { GuidedServerPath(c, c.appPrefs(), onByHand = {}, onConfirmed = {}, onClose = {}) } }
        compose.onNodeWithTag("guided-server-code-field").performTextInput(httpCode.replace("http://", "http:/"))
        compose.onNodeWithText("Import code").performClick()
        compose.onNodeWithText(warning).assertIsDisplayed()
    }

    @Test fun `the server screen opens the HTTP switch and its warning when a code turns it on`() {
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(c, 0) {} } }
        compose.onNodeWithText(warning).assertDoesNotExist()
        compose.onNodeWithText(c.getString(R.string.l10n_srv_paste_button)).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextInput(httpCode)
        compose.onNodeWithText(c.getString(R.string.l10n_srv_import_code)).performClick()
        compose.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
    }
}
