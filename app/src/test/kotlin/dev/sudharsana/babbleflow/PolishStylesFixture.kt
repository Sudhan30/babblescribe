package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator

/** Shared fixtures for the ADR-009 S3 tests: usage sink, styles, mock servers and paired capability answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class PolishStylesFixture {
    protected val c get() = RuntimeEnvironment.getApplication()
    protected val secret = "SECRET-STYLE-TEXT-7731 make it bullet points"

    class FakeSink : UsageSink {
        val rows = mutableListOf<UsageCall>()
        val privates = mutableListOf<PrivateUsage>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) { privates += usage }
    }
    protected val sink = FakeSink()
    protected var clientsBuilt = 0
    protected lateinit var oldSink: (android.content.Context) -> UsageSink
    protected lateinit var oldPrices: (android.content.Context) -> (() -> PriceTable?)

    @Before fun setup() {
        PhoneOnly.install(c) // the gate refuses every request until it is bound
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldSink = TextUsage.sinkFor; oldPrices = TextUsage.pricesFor
        TextUsage.sinkFor = { sink }; TextUsage.pricesFor = { { null } }
        TextCall.built = { clientsBuilt++ }
        // Eviction passes run at once on the test's own thread: no stray thread can close a pooled connection under another test.
        TextCall.evictOn = { _, pass -> pass.run() }
        // A delayed pass another test class left behind holds the old pools: fresh pools mean it can only reach those.
        TextCall.resetForTest()
    }
    @After fun teardown() { TextUsage.sinkFor = oldSink; TextUsage.pricesFor = oldPrices; TextCall.built = null; TextCall.evictOn = TextCall.defaultEvictOn }

    // Fixtures

    protected fun style(id: String, prompt: String? = null) {
        c.appPrefs().edit().putString(PolishStyles.PREF_STYLE, id).apply { if (prompt != null) putString(PolishStyles.PREF_CUSTOM_PROMPT, prompt) }.commit()
    }
    protected fun chat(content: String) = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString()
    protected fun profile(server: MockWebServer) = ProviderProfile("cleanup", "Polishing fixture", "text", "chat", server.url("/v1").toString(), "fixture-model", allowHttp = true, allowNoKey = true)
    protected fun route(server: MockWebServer, report: CleanupReport? = CleanupReport("run-1", false)): DictationCleanupRoute {
        val p = profile(server); c.saveConnection(p, ""); PolishFlows.choose(c, true, p.id, p.model)
        return CleanupRouting.capture(c)!!.copy(report = report)
    }
    protected fun pair(server: MockWebServer) {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
    }
    protected fun userJson(r: RecordedRequest) = JSONObject(r.body.readUtf8()).getJSONArray("messages")
    /** A chat dispatcher that answers with the request's own target, and keeps every request body. */
    class Echo(val reply: (String) -> String = { it }) : Dispatcher() {
        val bodies = mutableListOf<String>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = request.body.readUtf8(); bodies += body
            val messages = JSONObject(body).getJSONArray("messages")
            val target = JSONObject(messages.getJSONObject(1).getString("content")).getString("target")
            return MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", reply(target))))).toString())
        }
        fun system(i: Int) = JSONObject(bodies[i]).getJSONArray("messages").getJSONObject(0).getString("content")
        fun user(i: Int) = JSONObject(JSONObject(bodies[i]).getJSONArray("messages").getJSONObject(1).getString("content"))
    }
    /** A paired server: capabilities are [caps], every cleanup answer is built by [answer] from the request JSON. */
    class Paired(val caps: String, val answer: (JSONObject) -> MockResponse) : Dispatcher() {
        val cleanup = mutableListOf<JSONObject>()
        var capabilityRequests = 0
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path!!.endsWith("/capabilities")) { capabilityRequests++; return MockResponse().setBody(caps) }
            val json = JSONObject(request.body.readUtf8()); cleanup += json
            return answer(json)
        }
    }
    protected val oldCaps = """{"cleanup":{"enabled":true}}"""
    protected val newCaps = """{"cleanup":{"enabled":true,"styles":["light","polished","custom"],"custom":{"max_prompt_chars":4000,"max_chars":4000,"generation_base_seconds":10,"generation_seconds_per_kchar":20,"generation_seconds_max":60}}}"""
    protected fun ok(text: String, style: String? = null) = MockResponse().setBody(JSONObject().put("text", text).put("outcome", if (text.isEmpty()) "empty" else "cleaned").apply { style?.let { put("style", it) } }.toString())
    protected fun rejected(kind: String) = MockResponse().setResponseCode(422).setBody(
        """{"error":{"code":"cleanup_rejected","message":{"outcome":"rejected","reason":"Refused","kind":"$kind"}}}""")
    protected fun clean(route: DictationCleanupRoute, text: String = "hello there", document: CleanupDocument = CleanupDocument({ sequenceOf(text) }), progress: (Int) -> Unit = {}) =
        runBlocking { AndroidDictationCleaner(c).clean(document, route, "en", listOf("BabbleScribe"), progress) }
    protected fun store(): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return VoiceRecordingStore(File(c.cacheDir, "styles-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }
    protected fun words(chars: Int) = "abcde ".repeat(chars / 6 + 1).take(chars)
}
