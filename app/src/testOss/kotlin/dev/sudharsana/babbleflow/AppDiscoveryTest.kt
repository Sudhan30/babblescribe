package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class AppDiscoveryTest {
    @org.junit.Before fun bind() {bindPhoneOnlyOff()}
    @Test fun `speech discovery sends bearer key only to selected endpoint and deduplicates models`()=runBlocking {
        MockWebServer().use { server->
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"b"},{"id":"a"},{"id":"a"}]}"""));server.start()
            val p=ProviderProfile(name="Local speech",role="speech",protocol="transcription",baseUrl=server.url("/v1").toString(),model="a",allowHttp=true)
            assertEquals(listOf("a","b"),discoverModels(p,"test-key").map {it.id})
            val request=server.takeRequest();assertEquals("/v1/models",request.path);assertEquals("Bearer test-key",request.getHeader("Authorization"))
            assertNull(request.getHeader("x-api-key"))
        }
    }
    @Test fun `anthropic discovery uses native authentication headers`()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"claude-test"}]}"""));server.start()
            val p=ProviderProfile(name="Claude",role="text",protocol="anthropic",baseUrl=server.url("/v1").toString(),model="claude-test",allowHttp=true)
            assertEquals(listOf("claude-test"),discoverModels(p,"test-anthropic-key").map {it.id})
            val request=server.takeRequest();assertEquals("test-anthropic-key",request.getHeader("x-api-key"))
            assertEquals("2023-06-01",request.getHeader("anthropic-version"));assertNull(request.getHeader("Authorization"))
        }
    }
    @Test fun `model discovery never follows redirects with credentials`()=runBlocking {
        MockWebServer().use {server->MockWebServer().use {other->
            other.start();server.enqueue(MockResponse().setResponseCode(302).addHeader("Location",other.url("/steal")));server.start()
            val p=ProviderProfile(name="Speech",role="speech",protocol="transcription",baseUrl=server.url("/v1").toString(),model="m",allowHttp=true)
            val result=runCatching {discoverModels(p,"private-test-key")}
            assertTrue(result.isFailure);assertTrue(result.exceptionOrNull()!!.message!!.contains("302"));assertEquals(0,other.requestCount)
        }}
    }
    @Test fun `model list size is bounded before parsing`()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("x".repeat(2_000_001)));server.start()
            val p=ProviderProfile(name="Speech",role="speech",protocol="transcription",baseUrl=server.url("/v1").toString(),model="m",allowHttp=true)
            val result=runCatching {discoverModels(p,"")}
            assertTrue(result.isFailure);assertEquals("Model list is too large",result.exceptionOrNull()!!.message)
        }
    }
    private val geminiShape="""{"models":[
        {"name":"models/text-embedding-004","supportedGenerationMethods":["embedContent"]},
        {"name":"models/imagen-4","supportedGenerationMethods":["predict"]},
        {"name":"models/gemini-2.5-flash-preview-tts","supportedGenerationMethods":["generateContent"]},
        {"name":"models/gemini-3.5-flash-lite","supportedGenerationMethods":["generateContent"]},
        {"name":"models/gemma-3-27b-it","supportedGenerationMethods":["generateContent"]}]}"""
    private val mixedSpeech="""{"data":[{"id":"whisper-large-v3"},{"id":"llama-3.3-70b-versatile"},{"id":"voice-a"},{"id":"voice-b"},{"id":"openai/gpt-oss-120b"}]}"""

    @Test fun `the Gemini list is filtered for the gemini protocol only`()=runBlocking {
        fun ids(protocol:String,role:String,body:String):List<String> = runBlocking {
            MockWebServer().use {server->
                server.enqueue(MockResponse().setBody(body));server.start()
                val p=ProviderProfile(name="p",role=role,protocol=protocol,baseUrl=server.url("/v1beta").toString(),model="m",allowHttp=true,allowNoKey=true)
                discoverModels(p,"").map {it.id}
            }
        }
        assertEquals(listOf("gemini-3.5-flash-lite","gemma-3-27b-it"),ids("gemini","text",geminiShape))
        assertEquals(5,ids("chat","text",geminiShape).size)
        assertEquals(5,ids("transcription","speech",geminiShape).size)
    }

    @Test fun `a speech list on a custom host keeps every model`()=runBlocking {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody(mixedSpeech));server.start()
            val p=ProviderProfile(name="Local speech",role="speech",protocol="transcription",baseUrl=server.url("/v1").toString(),model="m",allowHttp=true,allowNoKey=true)
            assertEquals(5,discoverModels(p,"").size)
        }
    }
}
