package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ElevenLabsSpeechEngineTest {
    private fun request(languages:Set<String> = emptySet()):SpeechRequest = SpeechRequest(ByteArray(3200) { if(it%2==0) 0 else 8 },languages,listOf("BabbleScribe"))

    private fun run(server:MockWebServer,language:String="auto",languages:Set<String> = emptySet(),key:String="el-secret"):SpeechOutcome {
        val config=ServerConfig(server.url("/v1").toString(),"scribe_v2",language,true,true)
        return runBlocking {ElevenLabsSpeechEngine(config,key).transcribe(request(languages),StepDeadline.SINGLE_STEP)}
    }

    private fun failed(response:MockResponse):SpeechOutcome.Failed=MockWebServer().use {server->
        server.enqueue(response);server.start()
        run(server) as SpeechOutcome.Failed
    }

    @Test fun `sends xi-api-key and model_id with the wav and no Authorization or keyterms`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hello","language_code":"eng"}"""));server.start()
            run(server)
            val sent=server.takeRequest()
            assertEquals("POST",sent.method);assertEquals("/v1/speech-to-text",sent.path)
            assertEquals("el-secret",sent.getHeader("xi-api-key"));assertNull(sent.getHeader("Authorization"))
            assertFalse(sent.requestUrl.toString().contains("el-secret"))
            val body=sent.body.readUtf8()
            assertTrue(body.contains("name=\"model_id\""));assertTrue(body.contains("scribe_v2"))
            assertTrue(body.contains("name=\"file\"; filename=\"audio.wav\""));assertTrue(body.contains("RIFF"))
            assertFalse(body.contains("keyterms"));assertFalse(body.contains("language_code"));assertFalse(body.contains("BabbleScribe"))
        }
    }

    @Test fun `language_code is sent only when one language is forced`() {
        fun sentBody(language:String,languages:Set<String>)=MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"x"}"""));server.start()
            run(server,language,languages);server.takeRequest().body.readUtf8()
        }
        assertTrue(sentBody("ta",emptySet()).contains(Regex("name=\"language_code\"\\r\\n(Content-Length: \\d+\\r\\n)?\\r\\nta")))
        assertTrue(sentBody("auto",setOf("en")).contains(Regex("name=\"language_code\"\\r\\n(Content-Length: \\d+\\r\\n)?\\r\\nen")))
        assertFalse(sentBody("auto",setOf("en","ta")).contains("language_code"))
    }

    @Test fun `200 returns the text with the language mapped to two letters`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"வணக்கம்","language_code":"tam","language_probability":0.9,"words":[]}"""));server.start()
            val outcome=run(server) as SpeechOutcome.Text
            assertEquals("வணக்கம்",outcome.text);assertEquals("ta",outcome.language)
        }
    }

    @Test fun `language mapping covers two letter, three letter and unknown codes`() {
        assertEquals("en",ElevenLabsSpeechEngine.appLanguage("eng"));assertEquals("hi",ElevenLabsSpeechEngine.appLanguage("hin"))
        assertEquals("en",ElevenLabsSpeechEngine.appLanguage("en"));assertEquals("yue",ElevenLabsSpeechEngine.appLanguage("yue"))
        assertNull(ElevenLabsSpeechEngine.appLanguage("xyz"));assertNull(ElevenLabsSpeechEngine.appLanguage(""));assertNull(ElevenLabsSpeechEngine.appLanguage(null))
    }

    @Test fun `blank text is EMPTY`() {
        assertEquals(FailureKind.EMPTY,failed(MockResponse().setBody("""{"text":"  ","language_code":"eng"}""")).kind)
    }

    @Test fun `a body without text is a bad response`() {
        val outcome=failed(MockResponse().setBody("""{"nope":1}"""))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,outcome.kind);assertEquals(Delivery.MAYBE_PROCESSED,outcome.delivery)
    }

    @Test fun `a response over the cap is a bad response`() {
        val outcome=failed(MockResponse().setBody("""{"text":"${"a".repeat(2_100_000)}"}"""))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,outcome.kind);assertEquals("Transcription response is too large",outcome.note)
    }

    @Test fun `202 is a bad response because async is never requested`() {
        val outcome=failed(MockResponse().setResponseCode(202).setBody("""{"text":"x"}"""))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,outcome.kind);assertEquals(202,outcome.status)
    }

    @Test fun `401 invalid_api_key is KEY_REJECTED`() {
        val outcome=failed(MockResponse().setResponseCode(401).setBody("""{"detail":{"status":"invalid_api_key","message":"Invalid API key"}}"""))
        assertEquals(FailureKind.KEY_REJECTED,outcome.kind);assertEquals(Delivery.NOT_SENT,outcome.delivery)
        assertEquals("ElevenLabs rejected the API key",outcome.note)
    }

    @Test fun `401 and 429 with quota_exceeded are QUOTA_EXHAUSTED`() {
        for(code in listOf(401,429)) {
            val outcome=failed(MockResponse().setResponseCode(code).setBody("""{"detail":{"status":"quota_exceeded","message":"x"}}"""))
            assertEquals(FailureKind.QUOTA_EXHAUSTED,outcome.kind);assertEquals("ElevenLabs free allowance is used up",outcome.note)
        }
    }

    @Test fun `429 is RATE_LIMITED with Retry-After`() {
        val outcome=failed(MockResponse().setResponseCode(429).setHeader("Retry-After","3").setBody("""{"detail":{"status":"too_many_concurrent_requests"}}"""))
        assertEquals(FailureKind.RATE_LIMITED,outcome.kind);assertEquals(3000L,outcome.retryAfterMs)
        assertEquals("ElevenLabs is busy. Try again in a moment",outcome.note)
    }

    @Test fun `422 with a list detail shows a short cleaned message`() {
        val outcome=failed(MockResponse().setResponseCode(422).setBody("""{"detail":[{"loc":["body","model_id"],"msg":"Input should be a valid string","type":"string_type"}]}"""))
        assertEquals(FailureKind.BAD_REQUEST,outcome.kind);assertEquals("Server says: Input should be a valid string",outcome.note)
    }

    @Test fun `422 without a readable detail falls back`() {
        assertEquals("Check the selected model and language",ElevenLabsSpeechEngine.classify(422,Headers.headersOf(),"not json").note)
    }

    @Test fun `a 404 that names the step's own model is a refused model, and one that names another model is not`() {
        val named = """{"detail":{"message":"Model scribe_v1 was not found"}}"""
        assertTrue(ElevenLabsSpeechEngine.classify(404, Headers.headersOf(), named, model = "scribe_v1").modelHint)
        assertFalse("no model id given: nothing is named", ElevenLabsSpeechEngine.classify(404, Headers.headersOf(), named).modelHint)
        assertFalse(ElevenLabsSpeechEngine.classify(404, Headers.headersOf(), named, model = "scribe_v2").modelHint)
    }

    @Test fun `500 is SERVER_ERROR and maybe processed`() {
        val outcome=failed(MockResponse().setResponseCode(500))
        assertEquals(FailureKind.SERVER_ERROR,outcome.kind);assertEquals(Delivery.MAYBE_PROCESSED,outcome.delivery)
        assertEquals("ElevenLabs returned HTTP 500",outcome.note)
    }

    @Test fun `caps are cloud with no vocabulary`() {
        val caps=ElevenLabsSpeechEngine(ServerConfig(ElevenLabsSpeechEngine.DEFAULT_URL,"scribe_v2"),"k").caps
        assertEquals(EngineNetwork.CLOUD,caps.network);assertFalse(caps.vocabulary);assertTrue(caps.forcedLanguage)
    }

    // Profile and routing.
    private val c get()=RuntimeEnvironment.getApplication()
    private fun profile(role:String="speech",base:String="https://api.elevenlabs.io/v1",noKey:Boolean=false)=
        ProviderProfile("el","ElevenLabs",role,"elevenlabs",base,"scribe_v2",allowNoKey=noKey)

    @Test fun `endpoint is the base plus speech-to-text`() {
        assertEquals("https://api.elevenlabs.io/v1/speech-to-text",profile().endpoint())
        assertEquals("https://api.elevenlabs.io/v1/speech-to-text",ElevenLabsSpeechEngine.endpoint("https://api.elevenlabs.io"))
        assertThrows(IllegalArgumentException::class.java) {ElevenLabsSpeechEngine.endpoint("http://api.elevenlabs.io/v1")}
    }

    @Test fun `validate accepts elevenlabs for speech only and needs a key`() {
        profile().validate("key")
        assertThrows(IllegalArgumentException::class.java) {profile(role="text").validate("key")}
        assertThrows(IllegalArgumentException::class.java) {profile().validate("")}
        assertThrows(IllegalArgumentException::class.java) {profile(noKey=true).validate("")}
    }

    @Test fun `routeStep dispatches on the elevenlabs protocol and needs a key`() {
        val p=profile()
        // A key cannot be seeded under Robolectric (no Android Keystore), so the missing key proves the elevenlabs rules ran.
        val e=assertThrows(IllegalArgumentException::class.java) {SpeechFlows.routeStep(c,FlowStep(p.id,addedAt=1,model=p.model),listOf(p.toConnection()))}
        assertEquals("Enter an ElevenLabs API key",e.message)
    }

    @Test fun `the step is an ElevenLabs engine on the cloud network`() {
        val p=profile()
        val step=SpeechFlows.elevenLabsStep(FlowStep(p.id,addedAt=1),p,"key")
        assertTrue(step.engine is ElevenLabsSpeechEngine);assertEquals(EngineNetwork.CLOUD,step.engine.caps.network)
    }

    @Test fun `the preset sits after Groq and OpenAI and carries the Scribe default`() {
        val titles=CONNECTION_PRESETS.map {it.title}
        assertEquals(titles.indexOf("OpenAI")+1,titles.indexOf("ElevenLabs"))
        CONNECTION_PRESETS.first {it.title=="ElevenLabs"}.let {assertEquals(ConnectionKind.ELEVENLABS,it.kind);assertEquals("scribe_v2",it.speechModel);assertEquals("",it.textModel)}
    }

    // Hardening.
    @Test fun `validate rejects a bad language code for elevenlabs`() {
        profile().copy(language="ta").validate("key");profile().copy(language="en-US").validate("key")
        assertThrows(IllegalArgumentException::class.java) {profile().copy(language="english please").validate("key")}
    }

    @Test fun `an elevenlabs profile is cloud even on a private address`() {
        val p=profile(base="https://192.168.1.10/v1")
        assertFalse(p.isPrivateStep());assertEquals("Terms unknown",DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), p.toConnection()))
        assertEquals("Skipped, private only",stepStatus(androidx.test.core.app.ApplicationProvider.getApplicationContext(), FlowStep(p.id,addedAt=1),p,"key",false,true).first)
        assertEquals(EngineNetwork.CLOUD,SpeechFlows.elevenLabsStep(FlowStep(p.id,addedAt=1),p,"key").engine.caps.network)
        assertTrue(ProviderProfile("x","X","speech","transcription","https://192.168.1.10","m",allowNoKey=true).isPrivateStep())
    }

    @Test fun `a key with control characters is refused before anything is sent`() {
        MockWebServer().use {server->
            server.start()
            val outcome=run(server,key="bad\nkey") as SpeechOutcome.Failed
            assertEquals(Delivery.NOT_SENT,outcome.delivery);assertEquals("Invalid API key characters",outcome.note)
            assertEquals(0,server.requestCount)
        }
    }

    @Test fun `text null is EMPTY and not the word null`() {
        assertEquals(FailureKind.EMPTY,failed(MockResponse().setBody("""{"text":null,"language_code":"eng"}""")).kind)
    }

    @Test fun `a 503 with Retry-After 0 is sent once by both engines`() {
        fun count(engine:(MockWebServer)->SpeechEngine)=MockWebServer().use {server->
            repeat(2) {server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","0"))};server.start()
            val outcome=runBlocking {engine(server).transcribe(request(),StepDeadline.SINGLE_STEP)} as SpeechOutcome.Failed
            assertEquals(FailureKind.SERVER_ERROR,outcome.kind)
            server.requestCount
        }
        assertEquals(1,count {ElevenLabsSpeechEngine(ServerConfig(it.url("/v1").toString(),"scribe_v2","auto",true,true),"k")})
        assertEquals(1,count {OpenAiTranscriptionEngine(ServerConfig(it.url("/v1").toString(),"m","auto",true,true,true),"k")})
    }
}
