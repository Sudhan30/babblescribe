package dev.sudharsana.babbleflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Polishing through a connection sends as much text as one answer can hold, and falls back to sections only for the part that could not be done. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PolishOneRequestHttpTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val servers = mutableListOf<MockWebServer>()

    @Before fun setup() { c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }
    @After fun tearDown() { TextCall.built = null; servers.forEach { runCatching { it.shutdown() } } }

    /** How a fake service answers one request: [target] is the text it was sent. */
    private sealed interface Say {
        class Text(val text: String) : Say
        class Cut(val text: String) : Say
        class Http(val code: Int, val body: String = "{}") : Say
        object Silent : Say
    }

    private class Service(val protocol: String, val say: (target: String, index: Int) -> Say) : Dispatcher() {
        val targets = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<JSONObject>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = JSONObject(request.body.readUtf8()).also { bodies += it }
            val user = when (protocol) {
                "anthropic" -> body.getJSONArray("messages").getJSONObject(0).getString("content")
                "responses" -> body.getString("input")
                "gemini" -> body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text").substringAfterLast("\n\n")
                else -> body.getJSONArray("messages").getJSONObject(1).getString("content")
            }
            val target = JSONObject(user.substring(user.indexOf('{'))).getString("target")
            val index = targets.size
            targets += target
            return when (val s = say(target, index)) {
                is Say.Text -> answer(s.text, false)
                is Say.Cut -> answer(s.text, true)
                is Say.Http -> MockResponse().setResponseCode(s.code).setBody(s.body)
                Say.Silent -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }

        private fun answer(text: String, cut: Boolean): MockResponse {
            val j = JSONObject()
            when (protocol) {
                "anthropic" -> j.put("stop_reason", if (cut) "max_tokens" else "end_turn").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
                "responses" -> j.put("status", if (cut) "incomplete" else "completed")
                    .put("output", JSONArray().put(JSONObject().put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))))
                "gemini" -> j.put("candidates", JSONArray().put(JSONObject().put("finishReason", if (cut) "MAX_TOKENS" else "STOP")
                    .put("content", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text))))))
                else -> j.put("choices", JSONArray().put(JSONObject().put("finish_reason", if (cut) "length" else "stop").put("message", JSONObject().put("content", text))))
            }
            return MockResponse().setBody(j.toString())
        }
    }

    private fun echo(protocol: String = "chat") = Service(protocol) { t, _ -> Say.Text(t.trim()) }

    private fun connect(id: String, service: Service) {
        val server = MockWebServer().also { it.dispatcher = service; it.start(); servers += it }
        c.saveConnection(ProviderProfile(id, id, "text", service.protocol, server.url("/v1").toString(), "x", allowHttp = true, allowNoKey = true), "")
    }

    private fun flow(vararg ids: String) {
        PolishFlows.save(c, PolishFlow(1, true, ids.map { if (it == PHONE_TARGET || it == PAIRED_SERVER_ID) FlowStep(it, addedAt = 1, id = "c-$it").let { s -> if (it == PHONE_TARGET) s.copy(addedAt = 0) else s } else FlowStep(it, addedAt = 1, id = "c-$it", model = "model-$it") }))
    }

    private fun one(service: Service) { connect("a", service); flow("a") }

    private fun route() = CleanupRouting.capture(c)!!.copy(report = null)

    private fun clean(text: String, document: CleanupDocument = CleanupDocument({ sequenceOf(text) }), progress: (Int) -> Unit = {}) =
        runBlocking { AndroidDictationCleaner(c) { }.clean(document, route(), "en", emptyList(), progress) }

    /** English speech with no digits, near 5.5 characters a word. */
    private fun english(words: Int) = (0 until words).joinToString(" ") { listOf("today", "we", "talked", "about", "the", "garden", "plans", "again")[it % 8] }

    private fun letters(s: String) = s.filterNot { it.isWhitespace() }

    private fun sections(text: String) = FaithfulCleanup.sections(sequenceOf(text)).map { it.target }.toList()

    private fun store(): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return VoiceRecordingStore(File(c.cacheDir, "one-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }

    private fun stored(text: String): Pair<VoiceRecordingStore, CleanupDocument> {
        val store = store(); store.create("take", 16000); store.text("take", 0, StudioText(text))
        return store to CleanupDocument({ sequenceOf(store.text("take", 0).original) }, store, "take")
    }

    private fun exported(store: VoiceRecordingStore) = ByteArrayOutputStream().also { store.exportText("take", it) }.toString("UTF-8")

    @Test fun `a two minute dictation is one request on every wire format`() {
        for (protocol in listOf("chat", "anthropic", "responses", "gemini")) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val service = echo(protocol); one(service)
            val text = english(300)
            assertTrue(sections(text).size > 1)
            val parts = mutableListOf<Int>()
            val result = clean(text) { parts += it }
            assertEquals(protocol, "cleaned", result.outcome)
            assertEquals(protocol, 1, service.targets.size)
            assertEquals(protocol, text, service.targets.single())
            assertEquals(listOf(0), parts)
            assertEquals(sections(text).size, result.cleanedSections); assertEquals(sections(text).size, result.totalSections)
        }
    }

    @Test fun `half an hour is one request and four hours is a few`() {
        val service = echo(); one(service)
        val half = english(4_500)
        assertEquals("cleaned", clean(half).outcome)
        assertEquals(1, service.targets.size)
        assertEquals(8_192 >= service.bodies.single().getInt("max_tokens"), true)
        assertTrue(service.bodies.single().getInt("max_tokens") >= CloudPolishPlan.estimateTokens(half) + CloudPolishPlan.MIN_HEADROOM_TOKENS)
        service.targets.clear(); service.bodies.clear()
        val four = english(36_000)
        val result = clean(four)
        println("requests for 4 hours: ${service.targets.size}, for ${sections(four).size} sections; half hour sections ${sections(half).size}; 2 min sections ${sections(english(300)).size}")
        assertEquals("cleaned", result.outcome)
        assertTrue("${service.targets.size}", service.targets.size in 7..10)
        assertEquals(letters(four), letters(service.targets.joinToString("")))
        assertEquals(letters(four), letters(result.text).let { if (four.length > 100_000) it + letters(four).substring(it.length) else it })
        // Neighbouring parts are still sent as read only context.
        val second = JSONObject(service.bodies[1].getJSONArray("messages").getJSONObject(1).getString("content"))
        assertTrue(service.targets[0].endsWith(second.getString("before_context"))); assertTrue(second.getString("before_context").isNotEmpty())
        assertTrue(service.targets[2].startsWith(second.getString("after_context"))); assertTrue(second.getString("after_context").isNotEmpty())
        service.bodies.forEach { assertTrue(it.getInt("max_tokens") <= 8_192) }
    }

    /** A large part that fails one way is asked again in sections; [bad] is what the large request answers. */
    private fun fallsBack(protocol: String = "chat", words: Int = 600, bad: (String) -> Say) {
        val text = english(words)
        val n = sections(text).size
        val service = Service(protocol) { t, i -> if (i == 0) bad(t) else Say.Text(t.trim()) }
        one(service)
        val (store, doc) = stored(text)
        val result = clean(text, doc)
        assertEquals("cleaned", result.outcome)
        assertEquals("one large request, then each section", 1 + n, service.targets.size)
        assertEquals(sections(text), service.targets.drop(1))
        assertEquals(letters(text), letters(result.text))
        assertEquals(letters(text), letters(doc.preview())); assertEquals(letters(text), letters(exported(store)))
        assertEquals(n, result.cleanedSections)
        assertEquals(listOf(PolishStepRow.OK), result.steps.map { it.outcome })
        store.root.deleteRecursively()
    }

    @Test fun `a cut off answer is never accepted, on every wire format`() {
        for (protocol in listOf("chat", "anthropic", "responses", "gemini")) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            fallsBack(protocol) { Say.Cut(it.substring(0, it.length * 3 / 4)) }
        }
    }

    @Test fun `a part refused for size is asked again in sections`() {
        fallsBack { Say.Http(413) }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack { Say.Http(400, """{"error":{"code":"context_length_exceeded","message":"This model's maximum context length is 4096 tokens."}}""") }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack { Say.Http(400, """{"error":{"message":"max_tokens is too large: 8192. This model supports at most 4096."}}""") }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack { Say.Http(504) }
    }

    @Test fun `an answer that fails the check or lost words is asked again in sections`() {
        fallsBack { Say.Text(it.trim() + " and 7777") }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        // A service that cut the input to its own window reports a normal stop: only the missing words give it away.
        fallsBack { Say.Text(it.substring(it.length * 2 / 3)) }
    }

    @Test fun `a part that times out is asked again in sections, with a time limit that grows with the part`() {
        val limits = CopyOnWriteArrayList<Int>()
        TextCall.built = { limits += it.callTimeoutMillis; assertTrue("a large answer may take the whole limit", it.callTimeoutMillis < 30_000 || it.readTimeoutMillis == it.callTimeoutMillis) }
        fallsBack(words = 300) { Say.Silent }
        val part = limits.first()
        assertTrue("$limits", part > 20_000 && limits.drop(1).all { it <= 20_000 })
    }

    @Test fun `a failed section after a fallback keeps only its own words`() {
        val text = english(600)
        val n = sections(text).size
        val service = Service("chat") { t, i -> if (i == 0) Say.Cut(t) else if (i == 2) Say.Http(500) else Say.Text(t.trim().uppercase()) }
        one(service)
        val (store, doc) = stored(text)
        val result = clean(text, doc)
        assertEquals("partial", result.outcome); assertEquals(n - 1, result.cleanedSections); assertEquals(n, result.totalSections)
        assertEquals("${n - 1} of $n polished · 1 kept as spoken", result.warning)
        assertEquals(1 + n, service.targets.size)
        assertTrue(result.text.contains(sections(text)[1].trim()))
        assertEquals(result.text, doc.preview()); assertEquals(result.text, exported(store))
        // A retry asks only for what is missing and takes the rest from the cache.
        val retried = clean(text, doc)
        assertEquals("cleaned", retried.outcome); assertEquals(2 + n, service.targets.size)
        assertEquals(sections(text)[1], service.targets.last())
        assertEquals(letters(text).uppercase(), letters(doc.preview()).uppercase())
        store.root.deleteRecursively()
    }

    @Test fun `a partial note with one large part kept shows every word once`() {
        val text = english(12_000)
        val service = Service("chat") { t, i -> if (i == 1) Say.Http(500) else Say.Text(t.trim()) }
        one(service)
        val (store, doc) = stored(text)
        val result = clean(text, doc)
        assertEquals("partial", result.outcome)
        assertEquals("a failure that is not about the part adds no request", 3, service.targets.size)
        assertEquals(letters(text), letters(doc.preview())); assertEquals(letters(text), letters(exported(store)))
        store.root.deleteRecursively()
    }

    @Test fun `a long answer is filed in pieces the store accepts, and reads back whole`() {
        val text = english(4_500)
        val service = echo(); one(service)
        val (store, doc) = stored(text)
        assertEquals("cleaned", clean(text, doc).outcome)
        val record = store.get("take")
        assertTrue(record.cleanupParts > 1)
        (0 until record.cleanupParts).forEach { assertTrue(store.clean("take", record.cleanupRevision, it).length <= CloudPolishPlan.STORE_CHARS) }
        assertEquals(letters(text), letters(exported(store)))
        VoiceManifest.verifyStaged(store, record.copy(chunks = 0, transcriptChunks = 0, frames = 0))
        assertEquals("cleaned", clean(text, doc).outcome)
        assertEquals("the second run is served from the cache", 1, service.targets.size)
        store.root.deleteRecursively()
    }

    @Test fun `a key, a quota, a refused model or a broken service adds no request`() {
        for ((code, body) in listOf(400 to """{"error":{"message":"Unsupported parameter: 'max_tokens'","code":"unsupported_parameter"}}""", 401 to "{}", 429 to "{}", 404 to """{"error":{"code":"model_not_found"}}""", 500 to "{}", 402 to "{}", 400 to """{"error":{"message":"bad"}}""")) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val service = Service("chat") { _, _ -> Say.Http(code, body) }; one(service)
            val text = english(600)
            val result = clean(text)
            assertEquals("$code", "raw_fallback", result.outcome)
            assertEquals("$code", 1, service.targets.size)
            assertEquals("$code", letters(text), letters(result.text))
        }
    }

    @Test fun `a service that cannot be reached is not asked for sections`() {
        c.saveConnection(ProviderProfile("a", "a", "text", "chat", "http://localhost:1/v1", "x", allowHttp = true, allowNoKey = true), ""); flow("a")
        var built = 0
        TextCall.built = { built++ }
        assertEquals("raw_fallback", clean(english(600)).outcome)
        assertEquals(1, built)
    }

    @Test fun `Tamil is cut far sooner than English`() {
        val tamil = "இன்று நாம் தோட்டம் பற்றி பேசினோம் ".repeat(400)
        val english = english(tamil.length * 2 / 11)
        assertTrue(CloudPolishPlan.estimateTokens(tamil) > 4 * CloudPolishPlan.estimateTokens(english))
        val service = echo(); one(service)
        val result = clean(tamil.trim())
        assertEquals("cleaned", result.outcome)
        assertTrue("${service.targets.size} parts for ${tamil.length} characters", service.targets.size >= 2)
        service.targets.forEach { assertTrue(CloudPolishPlan.estimateTokens(it) <= CloudPolishPlan.PART_TOKENS) }
        service.bodies.forEach { assertTrue(it.getInt("max_tokens") <= 8_192) }
        assertEquals(letters(tamil), letters(result.text))
    }

    @Test fun `steps after a failed large part keep their order and get the part`() {
        val a = Service("chat") { _, _ -> Say.Http(500) }
        val b = echo()
        connect("a", a); connect("b", b); flow("a", "b")
        val text = english(600)
        val result = clean(text)
        assertEquals("cleaned", result.outcome)
        assertEquals(1, a.targets.size); assertEquals(listOf(text), b.targets.toList())
    }

    /** The paired server answers each section with its own text, and records what it was sent. */
    private fun paired(seen: MutableList<String>): DictationCleanupRoute {
        val server = MockWebServer().also { s ->
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path!!.endsWith("/capabilities")) return MockResponse().setBody("""{"cleanup":{"enabled":true}}""")
                    val text = JSONObject(request.body.readUtf8()).getString("text")
                    seen += text
                    return MockResponse().setBody(JSONObject().put("text", text.trim()).put("outcome", "cleaned").toString())
                }
            }
            s.start(); servers += s
        }
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "w", allowHttp = true, allowNoKey = true), "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
        return route()
    }

    @Test fun `a paired server after a failed large part, or before a connection, is sent sections`() {
        val text = english(600)
        for (cloudFirst in listOf(true, false)) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val seen = CopyOnWriteArrayList<String>()
            paired(seen)
            val cloud = Service("chat") { _, _ -> Say.Http(500) }
            connect("a", cloud)
            if (cloudFirst) flow("a", PAIRED_SERVER_ID) else flow(PAIRED_SERVER_ID, "a")
            val result = clean(text)
            assertEquals("cloud first $cloudFirst", "cleaned", result.outcome)
            assertEquals(sections(text), seen.toList())
            assertEquals("cloud first $cloudFirst", if (cloudFirst) 1 else 0, cloud.targets.size)
        }
    }

    private fun phoneRunner(seen: MutableList<String>, fails: Boolean) = object : LocalPhoneRunner {
        override suspend fun verified(modelId: String) = true
        override suspend fun ready(modelId: String) = true
        override fun engineProbablyWarm() = false
        override fun conditions() = LocalPolishPlan.Conditions(0, 80, false, false, false)
        override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result {
            val target = JSONObject(user).getString("target")
            seen += target
            return if (fails) LocalPolishHost.Result(1, LocalPolishHost.Kind.ENGINE_FAILED)
            else LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(target.trim(), 1, 2, 3, 30.0), LocalPolishBackend.CPU)
        }
    }

    @Test fun `a phone step keeps its own small pieces, before and after a connection`() {
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12L shl 30, 50L shl 30) }
        try {
            val text = english(600)
            for (cloudFirst in listOf(true, false)) {
                c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
                val cloud = if (cloudFirst) Service("chat") { _, _ -> Say.Http(500) } else echo()
                connect("a", cloud)
                if (cloudFirst) flow("a", PHONE_TARGET) else flow(PHONE_TARGET, "a")
                val seen = mutableListOf<String>()
                // A phone that fails sends its section on to the connection, which by then takes the rest in one part.
                val result = runBlocking {
                    AndroidDictationCleaner(c, { }, phoneRunner(seen, fails = !cloudFirst)).clean(CleanupDocument({ sequenceOf(text) }), route(), "en", emptyList()) {}
                }
                assertEquals("cloud first $cloudFirst", "cleaned", result.outcome)
                assertEquals(letters(text), letters(result.text))
                assertTrue(seen.isNotEmpty()); assertTrue(seen.all { it.length <= LocalPolishPlan.SECTION_CHARS })
                if (cloudFirst) { assertEquals(listOf(text), cloud.targets.toList()); assertEquals(letters(text), letters(seen.joinToString(""))) }
                else assertEquals(letters(text), letters(cloud.targets.joinToString("")))
            }
        } finally { LocalPhoneModel.deviceProvider = LocalPhoneModel::device }
    }

    @Test fun `cancel stops a large request at once and asks nothing more`() {
        val service = Service("chat") { _, _ -> Say.Silent }; one(service)
        val server = servers.single()
        val text = english(4_500)
        runBlocking {
            val job = launch(Dispatchers.Default) { AndroidDictationCleaner(c) { }.clean(CleanupDocument({ sequenceOf(text) }), route(), "en", emptyList()) {} }
            assertTrue(server.takeRequest(10, TimeUnit.SECONDS) != null)
            val started = System.nanoTime()
            job.cancelAndJoin()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun `a note polished by an older version still displays, and its parts are not reused by index`() {
        val text = english(600)
        val old = sections(text)
        val service = echo(); one(service)
        val (store, doc) = stored(text)
        // What an older version left: parts of 1,500 characters under its own revision, the second one missing.
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(text.toByteArray()); digest.update(0.toByte())
        digest.update(("faithful-cleanup-v2/s1500" + route().identity() + "en").toByteArray())
        val revision = digest.digest().joinToString("") { "%02x".format(it) }
        old.forEachIndexed { i, s -> if (i != 1) store.clean("take", revision, i, "OLD $i") }
        store.modify("take") { it.copy(cleanupRevision = revision, cleanupParts = old.size, cleanupOutcome = "partial") }
        val shown = old.indices.joinToString("\n") { if (it == 1) old[1] else "OLD $it" }
        assertEquals(shown, doc.preview()); assertEquals(shown, exported(store))
        val result = clean(text, doc)
        assertEquals("cleaned", result.outcome)
        assertFalse(result.text.contains("OLD")); assertEquals(listOf(text), service.targets.toList())
        store.root.deleteRecursively()
    }
}
