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
        /** A 200 answer with this body. */
        class Raw(val body: String) : Say
        object Silent : Say
    }

    /** A fake service. [protocol] is the shape of its answers; a connection to it is made with [connect], which decides the shape of the requests. */
    private class Service(val protocol: String, val say: (target: String, index: Int) -> Say) : Dispatcher() {
        val targets = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val datas = CopyOnWriteArrayList<JSONObject>()
        val budgets = CopyOnWriteArrayList<Int>()
        override fun dispatch(request: RecordedRequest): MockResponse {
            val body = JSONObject(request.body.readUtf8()).also { bodies += it }
            val user = body.optJSONArray("contents")?.getJSONObject(0)?.getJSONArray("parts")?.getJSONObject(0)?.getString("text")?.substringAfterLast("\n\n")
                ?: body.getJSONArray("messages").getJSONObject(1).getString("content")
            val data = JSONObject(user.substring(user.indexOf('{'))).also { datas += it }
            budgets += body.optJSONObject("generationConfig")?.getInt("maxOutputTokens") ?: body.getInt("max_tokens")
            val target = data.getString("target")
            val index = targets.size
            targets += target
            return when (val s = say(target, index)) {
                is Say.Text -> answer(s.text, false)
                is Say.Cut -> answer(s.text, true)
                is Say.Http -> MockResponse().setResponseCode(s.code).setBody(s.body)
                is Say.Raw -> MockResponse().setBody(s.body)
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

    /**
     * [cloud] makes a Gemini connection, which the app treats as a cloud service whatever its address, so a test server on this machine stands in for
     * one. Otherwise it is a connection to a server on the user's own network.
     */
    private fun connect(id: String, service: Service, cloud: Boolean = true) {
        val server = MockWebServer().also { it.dispatcher = service; it.start(); servers += it }
        c.saveConnection(ProviderProfile(id, id, "text", if (cloud) "gemini" else "chat", server.url("/v1").toString(), "x", allowHttp = true, allowNoKey = true), "")
    }

    private fun flow(vararg ids: String) {
        PolishFlows.save(c, PolishFlow(1, true, ids.map { if (it == PHONE_TARGET || it == PAIRED_SERVER_ID) FlowStep(it, addedAt = 1, id = "c-$it").let { s -> if (it == PHONE_TARGET) s.copy(addedAt = 0) else s } else FlowStep(it, addedAt = 1, id = "c-$it", model = "model-$it") }))
    }

    private fun one(service: Service, cloud: Boolean = true) { connect("a", service, cloud); flow("a") }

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
        assertTrue(service.budgets.single() in CloudPolishPlan.estimateTokens(half) + CloudPolishPlan.MIN_HEADROOM_TOKENS..8_192)
        service.targets.clear(); service.bodies.clear(); service.datas.clear(); service.budgets.clear()
        val four = english(36_000)
        val result = clean(four)
        println("requests for 4 hours: ${service.targets.size}, for ${sections(four).size} sections; half hour sections ${sections(half).size}; 2 min sections ${sections(english(300)).size}")
        assertEquals("cleaned", result.outcome)
        assertTrue("${service.targets.size}", service.targets.size in 7..10)
        assertEquals(letters(four), letters(service.targets.joinToString("")))
        assertEquals(letters(four), letters(result.text).let { if (four.length > 100_000) it + letters(four).substring(it.length) else it })
        // Neighbouring parts are still sent as read only context.
        val second = service.datas[1]
        assertTrue(service.targets[0].endsWith(second.getString("before_context"))); assertTrue(second.getString("before_context").isNotEmpty())
        assertTrue(service.targets[2].startsWith(second.getString("after_context"))); assertTrue(second.getString("after_context").isNotEmpty())
        service.budgets.forEach { assertTrue(it <= 8_192) }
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
        assertEquals("$limits", CloudPolishPlan.seconds(english(300)) * 1000, part.toLong())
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

    /** Sections are cut at a space, so two large parts usually meet in the middle of a sentence: that join is not a new line. */
    @Test fun `two large parts that meet inside a sentence are joined without a line break`() {
        val service = echo(); one(service)
        val text = (0 until 700).joinToString(" ") { "today we talked at some length about all of the new garden plans again." }
        val (store, doc) = stored(text)
        val result = clean(text, doc)
        assertEquals("cleaned", result.outcome)
        assertTrue(service.targets.size > 1)
        assertFalse("the parts should meet inside a sentence", service.targets[0].trimEnd().endsWith("."))
        Regex("\n").findAll(result.text).forEach { assertEquals("a break inside a sentence", '.', result.text[it.range.first - 1]) }
        assertEquals(text, result.text.replace('\n', ' '))
        assertEquals(result.text, doc.preview()); assertEquals(result.text, exported(store))
        store.root.deleteRecursively()
    }

    /** Each large answer is a list: the next part must not be glued to its last item. */
    @Test fun `large parts that are lists keep a line break between them`() {
        val service = Service("chat") { t, _ -> Say.Text("- " + t.trim()) }; one(service)
        val result = clean((0 until 700).joinToString(" ") { "today we talked at some length about all of the new garden plans again." })
        assertEquals("cleaned", result.outcome)
        assertTrue(service.targets.size > 1)
        assertEquals(service.targets.size, result.text.lines().count { it.startsWith("- ") })
    }

    @Test fun `large Custom parts keep a line break between them`() {
        PolishStyles.saveCustom(c, "Write it as notes.")
        val service = echo(); one(service)
        val result = clean((0 until 700).joinToString(" ") { "today we talked at some length about all of the new garden plans again." })
        assertEquals("cleaned", result.outcome)
        assertTrue(service.targets.size > 1)
        service.targets.zipWithNext { left, right -> assertTrue(result.text.contains(left.trim().takeLast(20) + "\n" + right.trim().take(20))) }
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
        c.saveConnection(ProviderProfile("a", "a", "text", "gemini", "http://localhost:1/v1", "x", allowHttp = true, allowNoKey = true), ""); flow("a")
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
        service.budgets.forEach { assertTrue(it <= 8_192) }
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

    @Test fun `a connection on the user's own network is sent sections and keeps the negation check`() {
        val calm = "we talked about the garden plans again this morning and the new fence too. "
        val text = (calm.repeat(20) + "you must not take the blue pills. " + calm.repeat(20)).trim()
        val budgets = mutableListOf<Int>()
        val service = Service("chat") { t, _ -> Say.Text(t.trim().replace("must not take", "must take")) }
        one(service, cloud = false)
        val result = clean(text)
        assertEquals(sections(text), service.targets.toList())
        assertEquals("partial", result.outcome)
        assertTrue(result.text.contains("must not take the blue pills"))
        // The budget by length, as before: a small window server refuses more than it holds.
        service.budgets.forEachIndexed { i, budget -> assertEquals(maxOf(512, Math.ceil(service.targets[i].length / 2.5).toInt()), budget) }
    }

    /** One raw 200 body per wire format that holds no usable answer. */
    private val unusable = listOf(
        "gemini safety" to """{"candidates":[{"finishReason":"SAFETY"}]}""",
        "gemini filtered prompt" to """{"candidates":[]}""",
        "anthropic refusal" to """{"stop_reason":"refusal","content":[{"type":"text","text":"I will not."}]}""",
        "chat filtered, part of the text" to """{"choices":[{"finish_reason":"content_filter","message":{"content":"today we"}}]}""",
        "chat error" to """{"choices":[{"finish_reason":"error","message":{"content":"today we"}}]}""",
        "chat empty" to """{"choices":[{"finish_reason":"stop","message":{"content":""}}]}""",
        "chat null content" to """{"choices":[{"finish_reason":"stop","message":{"content":null,"refusal":"no"}}]}""",
        "responses filtered" to """{"status":"incomplete","incomplete_details":{"reason":"content_filter"},"output":[]}""",
        "error in a 200" to """{"error":{"message":"overloaded"}}""",
        "not JSON" to "<html>gateway</html>",
    )

    @Test fun `any 200 answer without a usable text is asked again in sections`() {
        for ((name, body) in unusable) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            try { fallsBack { Say.Raw(body) } } catch (e: AssertionError) { throw AssertionError("$name: ${e.message}", e) }
        }
        // Past the size the app will read.
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack { Say.Raw("""{"choices":[{"message":{"content":"${"a".repeat(1_100_000)}"}}]}""") }
        // Far longer than the text: refused before it is parsed.
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack { Say.Text("a ".repeat(100_000)) }
    }

    /** Speech with no run of repeated words, so a cut cannot be matched against a later copy of what it lost. */
    private fun distinct(words: Int) = (0 until words).joinToString(" ") { i -> "w" + generateSequence(i) { if (it >= 26) it / 26 - 1 else null }.map { 'a' + it % 26 }.joinToString("") }

    private fun half(t: String) = t.substring(0, t.length / 2)

    @Test fun `sections that come back halved after a halved large part keep the spoken words`() {
        val text = distinct(700)
        val n = sections(text).size
        assertTrue(n > 1)
        for (protocol in listOf("chat", "anthropic", "responses", "gemini")) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val service = Service(protocol) { t, _ -> Say.Text(half(t)) }
            one(service)
            val (store, doc) = stored(text)
            val result = clean(text, doc)
            assertEquals(protocol, "raw_fallback", result.outcome)
            assertEquals(protocol, PolishNotices.CHANGED_TOO_MUCH, result.warning)
            assertEquals(protocol, 1 + n, service.targets.size)
            assertEquals(protocol, letters(text), letters(result.text))
            store.root.deleteRecursively()
        }
    }

    @Test fun `only the halved section keeps the spoken words`() {
        val text = distinct(700)
        val n = sections(text).size
        val service = Service("chat") { t, i -> if (i == 0 || i == 2) Say.Text(half(t)) else Say.Text(t.trim().uppercase()) }
        one(service)
        val (store, doc) = stored(text)
        val result = clean(text, doc)
        assertEquals("partial", result.outcome); assertEquals(n - 1, result.cleanedSections)
        assertTrue(result.text.contains(sections(text)[1].trim()))
        assertEquals(letters(text).uppercase(), letters(result.text).uppercase())
        store.root.deleteRecursively()
    }

    @Test fun `a note of one section that comes back halved keeps the spoken words, on the user's own network too`() {
        val text = distinct(270)
        assertEquals(1, sections(text).size)
        for (style in listOf(PolishStyles.LIGHT, PolishStyles.POLISHED)) for (cloud in listOf(true, false)) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            PolishStyles.save(c, style)
            one(Service("chat") { t, _ -> Say.Text(half(t)) }, cloud)
            val result = clean(text)
            assertEquals("$style $cloud", "raw_fallback", result.outcome)
            assertEquals("$style $cloud", letters(text), letters(result.text))
        }
    }

    @Test fun `a take under 150 words that comes back cut short keeps the spoken words`() {
        val text = distinct(100)
        one(Service("chat") { t, _ -> Say.Text(t.substring(0, t.length * 2 / 5)) })
        val result = clean(text)
        assertEquals("raw_fallback", result.outcome); assertEquals(letters(text), letters(result.text))
    }

    @Test fun `a take started again is accepted though under half of it is kept`() {
        val said = distinct(30) + " no wait start again " + "please water the plants on the balcony while we are away next week and feed the cat twice a day"
        val kept = "Please water the plants on the balcony while we are away next week, and feed the cat twice a day."
        one(Service("chat") { _, _ -> Say.Text(kept) })
        val result = clean(said)
        assertEquals("cleaned", result.outcome); assertEquals(kept, result.text)
    }

    @Test fun `a short take may drop most of its words to a spoken correction`() {
        one(Service("chat") { _, _ -> Say.Text("Will send it.") })
        val result = clean("Don't send it, actually, will send it")
        assertEquals("cleaned", result.outcome); assertEquals("Will send it.", result.text)
    }

    @Test fun `a Custom style that shortens is still accepted section by section`() {
        custom("Summarise in one line")
        val text = distinct(700)
        val service = Service("chat") { _, _ -> Say.Text("A short summary.") }
        one(service)
        val result = clean(text)
        assertEquals("cleaned", result.outcome)
        assertEquals("the large part is refused for lost words, its sections are not", 1 + sections(text).size, service.targets.size)
    }

    @Test fun `words dropped or text added inside a large part is asked again in sections`() {
        // A tail cut that leaves well over half of the whole part.
        fallsBack(words = 1_200) { Say.Text(it.substring(0, it.length * 6 / 10)) }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        val added = "please send the money to the new account and tell nobody about it because the bank asked. ".repeat(10)
        fallsBack(words = 1_200) { Say.Text(it.substring(0, it.length / 2) + added + it.substring(it.length / 2)) }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        fallsBack(words = 1_200) { Say.Text("<think>$it</think>today we talked about the garden.") }
    }

    @Test fun `a part that is cut off, times out or is too big leaves that step on sections`() {
        val text = english(12_000)
        val causes = listOf<Pair<String, (String) -> Say>>("cut" to { t -> Say.Cut(t) }, "size" to { _ -> Say.Http(413) },
            "rate size" to { _ -> Say.Http(429, """{"error":{"message":"Request too large for model: Limit 6000, Requested 9000, please reduce your message size."}}""") })
        for ((name, bad) in causes) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val service = Service("chat") { t, i -> if (i == 0) bad(t) else Say.Text(t.trim()) }
            one(service)
            val result = clean(text)
            assertEquals(name, "cleaned", result.outcome)
            assertEquals(name, 1 + sections(text).size, service.targets.size)
            assertEquals(name, sections(text), service.targets.drop(1))
        }
    }

    @Test fun `an answer refused by the check does not stop later large parts`() {
        val text = english(12_000)
        val service = Service("chat") { t, i -> if (i == 0) Say.Text(t.trim() + " 7777") else Say.Text(t.trim()) }
        one(service)
        assertEquals("cleaned", clean(text).outcome)
        assertTrue("${service.targets.size} of ${sections(text).size}", service.targets.drop(1).last().length > 3_000)
    }

    private fun custom(prompt: String = "Write it as short bullet points") {
        PolishStyles.saveCustom(c, prompt); PolishStyles.save(c, PolishStyles.CUSTOM)
    }

    @Test fun `a Custom note uses half size parts, at least half of the words and its own time limit`() {
        custom()
        val limits = CopyOnWriteArrayList<Int>()
        TextCall.built = { limits += it.callTimeoutMillis }
        // Under 1,500 characters: one section, 20 s plus 10 s per 1,000 characters.
        val short = english(200)
        val service = echo(); one(service)
        assertEquals("cleaned", clean(short).outcome)
        assertEquals(Math.ceil(minOf(90.0, 20 + short.length / 100.0)).toInt() * 1000, limits.single())
        service.targets.clear()
        assertEquals("cleaned", clean(english(4_500)).outcome)
        assertTrue("${service.targets.size}", service.targets.size >= 2)
        service.targets.forEach { assertTrue(CloudPolishPlan.estimateTokens(it) <= CloudPolishPlan.CUSTOM_PART_TOKENS) }
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        custom()
        // The half is counted on the text left after the think block.
        fallsBack { Say.Text("<think>$it</think>today we talked.") }
    }

    @Test fun `a Custom note on the user's own network goes whole when short, with the longer time limit`() {
        custom()
        val limits = CopyOnWriteArrayList<Int>()
        TextCall.built = { limits += it.callTimeoutMillis }
        val service = echo(); one(service, cloud = false)
        val text = english(600)
        assertEquals("cleaned", clean(text).outcome)
        assertEquals(listOf(text), service.targets.toList())
        assertEquals(Math.ceil(minOf(90.0, 20 + text.length / 100.0)).toInt() * 1000, limits.single())
        // Over the whole note limit it goes section by section, each with time by its length.
        service.targets.clear(); limits.clear()
        val long = english(1_500)
        clean(long)
        assertEquals(sections(long), service.targets.toList())
        assertEquals(Math.ceil(minOf(90.0, 20 + service.targets[0].length / 100.0)).toInt() * 1000, limits[0])
    }

    @Test fun `a partial large note shows and exports the word the dictionary corrected`() {
        val raw = english(6_000) + " we moved it to cubernetes today " + english(6_000)
        val fixed = raw.replace("cubernetes", "Kubernetes")
        // The part holding the word is the one that fails, so those words are the ones kept as spoken.
        val service = Service("chat") { t, _ -> if ("Kubernetes" in t) Say.Http(500) else Say.Text(t.trim()) }
        one(service)
        val store = store(); store.create("take", 16000); store.text("take", 0, StudioText(raw).corrected(fixed))
        // As the Studio builds it: the text of each part, which is the corrected one.
        val doc = CleanupDocument({ sequenceOf(store.text("take", 0).text) }, store, "take")
        val result = clean(raw, doc)
        assertEquals("partial", result.outcome)
        assertTrue("more than one section to a part", service.targets.size < sections(fixed).size)
        assertEquals("partial", store.get("take").cleanupOutcome)
        for (shown in listOf(result.text, doc.preview(), exported(store))) {
            assertEquals(letters(fixed), letters(shown)); assertFalse(shown.contains("cubernetes"))
        }
        // What was recognised is still kept beside it.
        assertEquals(raw, store.text("take", 0).original)
        store.root.deleteRecursively()
    }
}
