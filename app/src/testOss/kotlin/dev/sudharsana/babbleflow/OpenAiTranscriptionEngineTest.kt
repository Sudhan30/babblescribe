package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class OpenAiTranscriptionEngineTest {
    private val request=SpeechRequest(ByteArray(3200) {if(it%2==0)0 else 8},setOf("en"),listOf("BabbleScribe"))

    private fun engine(server:MockWebServer,key:String="secret-key")=
        OpenAiTranscriptionEngine(ServerConfig(server.url("/v1").toString(),"whisper-large-v3","auto",true,true,true),key)

    private fun run(server:MockWebServer,key:String="secret-key")=runBlocking {engine(server,key).transcribe(request,StepDeadline.SINGLE_STEP)}

    private fun failed(response:MockResponse):SpeechOutcome.Failed=MockWebServer().use {server->
        server.enqueue(response);server.start()
        run(server) as SpeechOutcome.Failed
    }

    @Test fun `sends multipart with Bearer header and keeps the key out of the URL`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hello"}"""));server.start()
            run(server)
            val sent=server.takeRequest()
            assertEquals("POST",sent.method);assertEquals("/v1/audio/transcriptions",sent.path)
            assertTrue(sent.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            assertEquals("Bearer secret-key",sent.getHeader("Authorization"))
            assertFalse(sent.requestUrl.toString().contains("secret-key"))
            val body=sent.body.readUtf8()
            assertTrue(body.contains("audio.wav"));assertTrue(body.contains("RIFF"));assertTrue(body.contains("whisper-large-v3"))
            assertTrue(body.contains("BabbleScribe"))
        }
    }

    @Test fun `200 returns the text and detected language`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"Hello வணக்கம்","language":"ta"}"""));server.start()
            val outcome=run(server) as SpeechOutcome.Text
            assertEquals("Hello வணக்கம்",outcome.text);assertEquals("ta",outcome.language)
        }
    }

    @Test fun `blank text is EMPTY`() {
        val outcome=failed(MockResponse().setBody("""{"text":"  "}"""))
        assertEquals(FailureKind.EMPTY,outcome.kind)
    }

    @Test fun `401 is KEY_REJECTED with the legacy message`() {
        val outcome=failed(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key","code":"invalid_api_key"}}"""))
        assertEquals(FailureKind.KEY_REJECTED,outcome.kind);assertEquals(Delivery.NOT_SENT,outcome.delivery)
        assertEquals(401,outcome.status);assertEquals("Server rejected the pairing token",outcome.note)
    }

    @Test fun `a 404 counts as a refused model only when it names the engine's own model`() {
        // The engine of this test asks for whisper-large-v3 and passes that id to the check.
        assertTrue(failed(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"No endpoints found for whisper-large-v3."}}""")).modelHint)
        assertFalse(failed(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"No endpoints found for whisper-large-v3-turbo."}}""")).modelHint)
        assertFalse(failed(MockResponse().setResponseCode(404).setBody("""{"error":{"message":"No endpoints found matching your data policy for this model"}}""")).modelHint)
        assertFalse(failed(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"This model's maximum context length is 1000 tokens","param":"model"}}""")).modelHint)
        assertTrue(failed(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad","param":"model"}}""")).modelHint)
    }

    @Test fun `402 is QUOTA_EXHAUSTED`() {
        val outcome=failed(MockResponse().setResponseCode(402))
        assertEquals(FailureKind.QUOTA_EXHAUSTED,outcome.kind);assertEquals(402,outcome.status)
    }

    @Test fun `413 is TOO_LONG`() {
        val outcome=failed(MockResponse().setResponseCode(413))
        assertEquals(FailureKind.TOO_LONG,outcome.kind);assertEquals("Recording is too long",outcome.note)
    }

    @Test fun `429 is RATE_LIMITED with Retry-After and the GPU busy message`() {
        val outcome=failed(MockResponse().setResponseCode(429).setHeader("Retry-After","2"))
        assertEquals(FailureKind.RATE_LIMITED,outcome.kind);assertEquals(2000L,outcome.retryAfterMs)
        assertEquals("GPU busy. Try again in a moment",outcome.note)
    }

    @Test fun `500 is SERVER_ERROR and maybe processed`() {
        val outcome=failed(MockResponse().setResponseCode(500))
        assertEquals(FailureKind.SERVER_ERROR,outcome.kind);assertEquals(Delivery.MAYBE_PROCESSED,outcome.delivery)
        assertEquals("Transcription server returned HTTP 500",outcome.note)
    }

    @Test fun `connection dropped after the body arrives sends exactly one request and may have been processed`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(MockResponse().setBody("""{"text":"a hidden duplicate"}"""));server.start()
            val outcome=run(server) as SpeechOutcome.Failed
            assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,outcome.kind);assertEquals(Delivery.MAYBE_PROCESSED,outcome.delivery)
            assertEquals(1,server.requestCount)
        }
    }

    @Test fun `a refused connection is OFFLINE and not sent`() {
        val server=MockWebServer();server.start();val config=ServerConfig(server.url("/v1").toString(),"whisper-large-v3","auto",true,true,true);server.shutdown()
        val outcome=runBlocking {OpenAiTranscriptionEngine(config,"k").transcribe(request,StepDeadline.SINGLE_STEP)} as SpeechOutcome.Failed
        assertEquals(FailureKind.OFFLINE,outcome.kind);assertEquals(Delivery.NOT_SENT,outcome.delivery)
    }

    @Test fun `redirects are refused`() {
        val outcome=failed(MockResponse().setResponseCode(302).setHeader("Location","http://127.0.0.1:1/"))
        assertEquals(302,outcome.status)
    }

    @Test fun `quota defaults to null`() {
        assertNull(runBlocking {OpenAiTranscriptionEngine(null,"").quota()})
    }
}
