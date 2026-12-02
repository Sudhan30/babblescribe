package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import okhttp3.Headers
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InterruptedIOException

/** Every row of the text failure table, from the exception mapper and from real responses through the cleaner. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class TextFailureTest {
    private val c get()=RuntimeEnvironment.getApplication()
    @Before fun setup() {c.appPrefs().edit().clear().commit()}

    private fun profileRoute(server:MockWebServer):DictationCleanupRoute {
        val p=ProviderProfile("cleanup","Polishing fixture","text","chat",server.url("/v1").toString(),"fixture-model",allowHttp=true,allowNoKey=true)
        c.saveConnection(p,"")
        PolishFlows.choose(c,true,p.id,p.model)
        return CleanupRouting.capture(c)!!
    }
    private fun pairedRoute(server:MockWebServer):DictationCleanupRoute {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID,"Paired","speech","transcription",server.url("/v1").toString(),"whisper-large-v3",allowHttp=true,allowNoKey=true),"")
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
        return CleanupRouting.capture(c)!!
    }
    private fun run(route:DictationCleanupRoute)=runBlocking {
        AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("hello there")}),route,"en",emptyList()) {}
    }
    private fun failureOf(response:MockResponse):TextFailure=MockWebServer().use {server->
        server.enqueue(response)
        val result=run(profileRoute(server))
        assertEquals("raw_fallback",result.outcome)
        result.failures.single()
    }

    @Test fun `exceptions map to their kinds`() {
        assertEquals(FailureKind.OFFLINE,TextFailure.of(IOException("down")).kind)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,TextFailure.of(InterruptedIOException("slow")).kind)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,TextFailure.of(java.net.SocketTimeoutException()).kind)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE,TextFailure.of(IllegalStateException("Incomplete polishing")).kind)
        assertEquals(FailureKind.REJECTED,TextFailure.of(IllegalArgumentException("changed too much")).kind)
        val unconfigured=TextFailure.of(CleanupFailure("unconfigured"))
        assertEquals(FailureKind.BAD_REQUEST,unconfigured.kind);assertEquals("unconfigured",unconfigured.reason)
    }

    @Test fun `http failures map by status`() {
        fun of(code:Int,quota:Boolean=false,retry:Long?=null,outcome:String="")=TextFailure.of(CleanupHttpException(code,outcome,"",retry,quota))
        assertEquals(FailureKind.REJECTED,of(422).kind)
        assertEquals(FailureKind.BAD_REQUEST,of(503,outcome="unconfigured").kind)
        assertEquals("unconfigured",of(503,outcome="unconfigured").reason)
        assertEquals(FailureKind.SERVER_ERROR,of(503).kind)
        assertEquals(FailureKind.KEY_REJECTED,of(401).kind);assertEquals(FailureKind.KEY_REJECTED,of(403).kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,of(402).kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,of(401,quota=true).kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,of(429,quota=true).kind)
        val limited=of(429,retry=7000)
        assertEquals(FailureKind.RATE_LIMITED,limited.kind);assertEquals(7000L,limited.retryAfterMs)
        assertNull(of(500,retry=7000).retryAfterMs)
        assertEquals(FailureKind.SERVER_ERROR,of(500).kind);assertEquals(FailureKind.SERVER_ERROR,of(408).kind)
        assertEquals(504,of(504).status)
    }

    @Test fun `the shared table gives speech and text the same answers`() {
        val now=1_700_000_000_000L
        val (kind,retry)=ProviderFailures.kind(429,Headers.headersOf("Retry-After","3"),"",now)
        assertEquals(FailureKind.RATE_LIMITED,kind);assertEquals(3000L,retry)
        assertEquals(FailureKind.QUOTA_EXHAUSTED to null,ProviderFailures.kind(402,Headers.headersOf("Retry-After","3"),"",now))
    }

    @Test fun `a 429 response carries Retry-After and stays rate limited`() {
        val f=failureOf(MockResponse().setResponseCode(429).setHeader("Retry-After","12").setBody("""{"error":{"code":"rate_limit_exceeded"}}"""))
        assertEquals(FailureKind.RATE_LIMITED,f.kind);assertEquals(12_000L,f.retryAfterMs);assertEquals(429,f.status)
    }
    @Test fun `a quota code in the body wins over 401 and 429`() {
        val body="""{"error":{"code":"insufficient_quota"}}"""
        assertEquals(FailureKind.QUOTA_EXHAUSTED,failureOf(MockResponse().setResponseCode(401).setBody(body)).kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,failureOf(MockResponse().setResponseCode(429).setBody(body)).kind)
    }
    @Test fun `status driven responses map through the cleaner`() {
        assertEquals(FailureKind.KEY_REJECTED,failureOf(MockResponse().setResponseCode(401)).kind)
        assertEquals(FailureKind.KEY_REJECTED,failureOf(MockResponse().setResponseCode(403)).kind)
        assertEquals(FailureKind.QUOTA_EXHAUSTED,failureOf(MockResponse().setResponseCode(402)).kind)
        assertEquals(FailureKind.SERVER_ERROR,failureOf(MockResponse().setResponseCode(500)).kind)
        assertEquals(FailureKind.REJECTED,failureOf(MockResponse().setResponseCode(422)).kind)
    }
    @Test fun `a dropped connection is offline`() {
        assertEquals(FailureKind.OFFLINE,failureOf(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)).kind)
    }
    @Test fun `a validator rejection is REJECTED`() {
        val body=org.json.JSONObject().put("choices",org.json.JSONArray().put(org.json.JSONObject().put("finish_reason","stop")
            .put("message",org.json.JSONObject().put("content","hello there 8"))))
        assertEquals(FailureKind.REJECTED,failureOf(MockResponse().setBody(body.toString())).kind)
    }
    @Test fun `a paired 503 unconfigured is BAD_REQUEST unconfigured`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":{"outcome":"unconfigured","reason":"no model"}}}"""))
            val f=run(pairedRoute(server)).failures.single()
            assertEquals(FailureKind.BAD_REQUEST,f.kind);assertEquals("unconfigured",f.reason);assertEquals(503,f.status)
        }
    }
    @Test fun `a paired capability that is off is BAD_REQUEST unconfigured`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":false}}"""))
            val f=run(pairedRoute(server)).failures.single()
            assertEquals(FailureKind.BAD_REQUEST,f.kind);assertEquals("unconfigured",f.reason)
        }
    }
}
