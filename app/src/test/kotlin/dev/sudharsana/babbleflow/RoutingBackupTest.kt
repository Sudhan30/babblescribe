package dev.sudharsana.babbleflow

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Connections and flows without keys (ADR-008 G10): what leaves the phone is an allowlist, and what comes back is untrusted and can only add held steps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoutingBackupTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val secrets = listOf("sk-" + "LEAKED-profile-key-1234567890", "xi-" + "LEAKED-eleven-key-abcdef", "pairing-token-LEAKED-0987654321")

    private val openRouter = Connection("c-open", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "OpenRouter")
    private val eleven = Connection("c-eleven", "ElevenLabs", ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1", preset = "ElevenLabs")
    private val claude = Connection("c-claude", "Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
    private val paired = Connection(PAIRED_SERVER_ID, "My server", ConnectionKind.PAIRED, "http://192.168.1.5:8000", allowHttp = true, allowNoKey = true)
    private val local = Connection("c-local", "Ollama", ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:11434/v1", allowHttp = true, allowNoKey = true)

    @Before fun clean() {
        app.appPrefs().edit().clear().commit()
        app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun speechFlow() = SpeechFlow(2, listOf(
        FlowStep(PHONE_TARGET, addedAt = 0),
        FlowStep("c-open", addedAt = 5, id = "s1", model = "whisper-large-v3", language = "ta", skipInPrivate = true, languages = setOf("ta", "en")),
        FlowStep("c-eleven", addedAt = 6, id = "s2", model = "scribe_v2"),
        FlowStep(PAIRED_SERVER_ID, addedAt = 7, id = "s3", model = "whisper"),
        FlowStep("c-local", addedAt = 8, id = "s4", model = "m"),
    ), OnEmpty.TRY_NEXT, cloudAllowed = false)
    private val polishFlow = PolishFlow(1, true, listOf(FlowStep("c-claude", addedAt = 9, id = "c-1", model = "claude-sonnet"), FlowStep(PAIRED_SERVER_ID, addedAt = 9, id = "c-2", model = "x")))

    private fun encode() = RoutingBackup.encode(listOf(openRouter, eleven, claude, paired, local), speechFlow(), polishFlow)

    // --- What is saved ---

    private fun keysOf(value: Any?, out: MutableSet<String>) {
        when (value) {
            is JSONObject -> value.keys().forEach { k -> out += k; keysOf(value.get(k), out) }
            is JSONArray -> for (i in 0 until value.length()) keysOf(value.get(i), out)
        }
    }

    @Test fun `the document holds only allowlisted fields and no secret-looking field or value, whatever is stored`() {
        // Keys and a token sit in the secure store; extra fields sit in the stored JSON of a connection and a flow step.
        Connections.all(app) // the routing migration runs before the stored state is set up, as on a real phone
        val secure = app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE).edit()
        secure.putString("profile_c-open", secrets[0]).putString("profile_c-eleven", secrets[1]).putString("profile_" + PAIRED_SERVER_ID, secrets[2]).putString("server_api_key", secrets[2]).commit()
        val stored = JSONObject(Connection.encode(listOf(openRouter, paired))).apply {
            getJSONArray("connections").getJSONObject(0).put("api_key", secrets[0]).put("token", secrets[2])
        }
        app.appPrefs().edit().putString("connections", stored.toString())
            .putString("speech_flow_v2", JSONObject(speechFlow().json(2).toString()).apply { getJSONArray("steps").getJSONObject(1).put("authorization", "Bearer " + secrets[0]) }.toString())
            .putString("server_token", secrets[2]).commit()
        val doc = RoutingBackup.encode(app)
        val text = String(doc)
        assertTrue("the test is not vacuous: the stored connection and its step are in the document", text.contains("c-open") && text.contains("whisper-large-v3"))
        for (secret in secrets) assertFalse("a secret value is in the document", text.contains(secret))
        for (word in listOf("api_key", "apikey", "token", "secret", "password", "authorization", "bearer", "allow_http", "allow_no_key", "cloud_allowed", "held", "added_at", "writing", "http://", "192.168", "localhost"))
            assertFalse("`$word` is in the document", text.contains(word, ignoreCase = true))
        val keys = mutableSetOf<String>()
        keysOf(JSONObject(text), keys)
        assertTrue("only allowlisted keys: ${keys - RoutingBackup.DOCUMENT_KEYS - RoutingBackup.CONNECTION_KEYS - RoutingBackup.SPEECH_STEP_KEYS - RoutingBackup.POLISH_STEP_KEYS}",
            keys.all { it in RoutingBackup.DOCUMENT_KEYS + RoutingBackup.CONNECTION_KEYS + RoutingBackup.SPEECH_STEP_KEYS + RoutingBackup.POLISH_STEP_KEYS })
    }

    @Test fun `the paired server, plain http connections, the phone step and the writing choice are not in it`() {
        val root = JSONObject(String(encode()))
        val ids = (0 until root.getJSONArray("connections").length()).map { root.getJSONArray("connections").getJSONObject(it).getString("id") }
        assertEquals(listOf("c-claude", "c-eleven", "c-open"), ids)
        val speech = root.getJSONArray("speech_steps")
        assertEquals(listOf("c-open", "c-eleven"), (0 until speech.length()).map { speech.getJSONObject(it).getString("target") })
        assertEquals(listOf("c-claude"), (0 until root.getJSONArray("polish_steps").length()).map { root.getJSONArray("polish_steps").getJSONObject(it).getString("target") })
        assertEquals(setOf("v", "connections", "speech_steps", "polish_steps"), root.keys().asSequence().toSet())
        val first = speech.getJSONObject(0)
        assertEquals("whisper-large-v3", first.getString("model")); assertEquals("ta", first.getString("language")); assertTrue(first.getBoolean("skip_in_private"))
        assertEquals(listOf("en", "ta"), (0 until first.getJSONArray("languages").length()).map { first.getJSONArray("languages").getString(it) })
    }

    @Test fun `the same state gives the same bytes whatever order it is stored in, so an unchanged set uploads nothing`() {
        val a = RoutingBackup.encode(listOf(openRouter, eleven, claude), speechFlow(), polishFlow)
        val b = RoutingBackup.encode(listOf(claude, openRouter, eleven), speechFlow(), polishFlow)
        assertArrayEquals(a, b)
    }

    @Test fun `an empty phone gives a valid empty document`() {
        val snapshot = RoutingBackup.parse(RoutingBackup.encode(emptyList(), SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0))), PolishFlow(1, false, emptyList())))
        assertTrue(snapshot.connections.isEmpty() && snapshot.speech.isEmpty() && snapshot.polish.isEmpty()); assertEquals(0, snapshot.dropped)
    }

    // --- What is believed ---

    private fun doc(connections: List<JSONObject> = emptyList(), speech: List<JSONObject> = emptyList(), polish: List<JSONObject> = emptyList()) =
        JSONObject().put("v", 1).put("connections", JSONArray(connections)).put("speech_steps", JSONArray(speech)).put("polish_steps", JSONArray(polish)).toString().toByteArray()

    private fun conn(id: String = "c-x", name: String = "X", kind: String = "openai_compatible", url: String = "https://example.com/v1") =
        JSONObject().put("id", id).put("name", name).put("kind", kind).put("base_url", url)

    @Test fun `the round trip keeps what was saved, with http and no-key switches off`() {
        val snapshot = RoutingBackup.parse(encode())
        assertEquals(listOf("c-claude", "c-eleven", "c-open"), snapshot.connections.map { it.id })
        assertTrue(snapshot.connections.all { !it.allowHttp && !it.allowNoKey })
        assertEquals("OpenRouter", snapshot.connections.first { it.id == "c-open" }.preset)
        assertEquals(0, snapshot.dropped)
    }

    @Test fun `an address that is not a plain https address is refused`() {
        val bad = listOf(
            "http://example.com/v1", "ftp://example.com", "file:///etc/passwd", "javascript:alert(1)", "https://user:pass@example.com/v1", "https://example.com/v1?key=abc",
            "https://example.com/v1#frag", "https://", "https:///v1", "https://exa mple.com", " https://example.com\n/v1", "https://example.com/" + "a".repeat(400), "", "example.com", "https://[::1",
        )
        for (url in bad) {
            val snapshot = RoutingBackup.parse(doc(listOf(conn(url = url))))
            assertTrue("accepted `$url`", snapshot.connections.isEmpty()); assertEquals(1, snapshot.dropped)
        }
        assertEquals("a plain address passes", 1, RoutingBackup.parse(doc(listOf(conn(url = "  https://example.com/v1  ")))).connections.size)
        assertEquals("https://example.com/v1", RoutingBackup.parse(doc(listOf(conn(url = "  https://example.com/v1  ")))).connections.single().baseUrl)
    }

    @Test fun `ids, names, kinds and presets outside the rules are refused, and switches in the document are ignored`() {
        val refused = listOf(
            conn(id = "../x"), conn(id = ""), conn(id = "a".repeat(65)), conn(id = PHONE_TARGET), conn(id = PAIRED_SERVER_ID), conn(kind = "paired"), conn(kind = "nope"),
            conn(name = ""), conn(name = "   "), conn(name = "n".repeat(81)), conn(name = "bad\u0007name"), conn().put("preset", "Not a preset"),
        )
        for (c in refused) assertTrue("accepted $c", RoutingBackup.parse(doc(listOf(c))).connections.isEmpty())
        val hostile = conn().put("allow_http", true).put("allow_no_key", true).put("api_key", "sk-x").put("held", false).put("cloud_allowed", true)
        val read = RoutingBackup.parse(doc(listOf(hostile))).connections.single()
        assertFalse(read.allowHttp); assertFalse(read.allowNoKey)
        assertEquals("a duplicate id is dropped", 1, RoutingBackup.parse(doc(listOf(conn(), conn(name = "Other")))).connections.size)
    }

    @Test fun `steps need a model, a clean language, no phone or paired target, and bounded lists`() {
        fun step(target: String = "c-x", model: String = "m", language: String = "auto") = JSONObject().put("target", target).put("model", model).put("language", language)
        val ok = RoutingBackup.parse(doc(speech = listOf(step()), polish = listOf(step())))
        assertEquals(1, ok.speech.size); assertEquals(1, ok.polish.size)
        for (bad in listOf(step(target = PHONE_TARGET), step(target = PAIRED_SERVER_ID), step(target = "../"), step(model = ""), step(model = " "), step(model = "m\n"), step(model = "x".repeat(201)), step(language = "ta en"), step(language = "x".repeat(17)))) {
            assertTrue("accepted $bad", RoutingBackup.parse(doc(speech = listOf(bad))).speech.isEmpty())
        }
        assertTrue(RoutingBackup.parse(doc(speech = listOf(step().put("languages", JSONArray((0..20).map { "l$it" }))))).speech.isEmpty())
        assertTrue(RoutingBackup.parse(doc(speech = listOf(step().put("languages", JSONArray(listOf("ok", "bad lang")))))).speech.isEmpty())
        assertEquals(setOf("ta"), RoutingBackup.parse(doc(speech = listOf(step().put("languages", JSONArray(listOf("ta")))))).speech.single().languages)
    }

    @Test fun `a document that is not one of these, or is too big, is refused whole`() {
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse("not json".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse("[]".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse("""{"v":2}""".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse("""{"v":1,"connections":${"[".repeat(500)}${"]".repeat(500)}}""".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse(ByteArray(RoutingBackup.MAX_BYTES + 1) { 'a'.code.toByte() }) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse(doc(connections = (0..RoutingBackup.MAX_CONNECTIONS).map { conn(id = "c$it", name = "n$it") })) }
        assertThrows(IllegalArgumentException::class.java) { RoutingBackup.parse(doc(speech = (0..RoutingBackup.MAX_STEPS).map { JSONObject().put("target", "c").put("model", "m$it") })) }
    }

    // --- What is added ---

    private fun addLocal(vararg c: Connection) { Connections.all(app) /* the routing migration runs first */; app.appPrefs().edit().putString("connections", Connection.encode(c.toList())).commit() }

    @Test fun `restoring adds connections without keys, every step held, and changes nothing about how audio is routed`() {
        // The phone already routes to the phone only, and has chosen "Phone and my server only".
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)), OnEmpty.STOP)); assertTrue(SpeechFlows.setCloudAllowed(app, false))
        PolishFlows.save(app, PolishFlow(1, false, emptyList()))
        val before = app.appPrefs().all.filterKeys { it in setOf("speech_flow_v2", "polish_flow", "use_local", "selected_speech_profile", "use_post_processing") }
        val result = RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        assertEquals(3, result.added); assertEquals(2, result.speechHeld); assertEquals(1, result.polishHeld)
        val connections = Connections.all(app)
        assertEquals(setOf("c-open", "c-eleven", "c-claude"), connections.map { it.id }.toSet())
        for (c in connections) { assertEquals("", SecureKeyStorage.profileApiKey(app, c.id)); assertFalse(c.allowHttp); assertFalse(c.allowNoKey) }
        val flow = SpeechFlows.load(app)
        assertFalse("Phone and my server only is never relaxed", flow.cloudAllowed); assertEquals(OnEmpty.STOP, flow.onEmpty)
        assertEquals(listOf(PHONE_TARGET), flow.steps.filter { it.active }.map { it.target })
        val restored = flow.steps.filter { !it.isPhone }
        assertTrue(restored.all { it.held && it.enabled && it.addedAt == 1L })
        assertEquals(setOf("c-open", "c-eleven"), restored.map { it.target }.toSet())
        assertTrue("no active polishing step", PolishFlows.load(app).steps.none { it.active }); assertFalse(PolishFlows.load(app).enabled)
        assertNull(WritingChoices.load(app))
        assertEquals("what routes audio is as it was", before.filterKeys { it != "speech_flow_v2" && it != "polish_flow" }, app.appPrefs().all.filterKeys { it in before.keys && it != "speech_flow_v2" && it != "polish_flow" })
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.effective(app).steps.filter { it.active }.map { it.target })
    }

    @Test fun `even a snapshot built by hand cannot add a connection that allows http or no key`() {
        val risky = Connection("c-hand", "Hand", ConnectionKind.OPENAI_COMPATIBLE, "https://example.com/v1", allowHttp = true, allowNoKey = true)
        RoutingBackup.apply(app, RoutingBackup.Snapshot(listOf(risky), emptyList(), emptyList(), 0))
        val stored = Connections.get(app, "c-hand")!!
        assertFalse(stored.allowHttp); assertFalse(stored.allowNoKey)
    }

    @Test fun `one consent tap releases only the step it names, not every held step of that connection`() {
        val twoModels = SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0),
            FlowStep("c-open", addedAt = 5, id = "s1", model = "whisper-large-v3"), FlowStep("c-open", addedAt = 6, id = "s2", model = "whisper-large-v3-turbo")))
        val bytes = RoutingBackup.encode(listOf(openRouter), twoModels, PolishFlow(1, false, emptyList()))
        assertEquals(2, RoutingBackup.apply(app, RoutingBackup.parse(bytes)).speechHeld)
        SpeechFlows.addToFlow(app, "c-open", "whisper-large-v3", now = 77)
        val flow = SpeechFlows.load(app)
        assertTrue(flow.steps.first { it.model == "whisper-large-v3" }.active)
        assertTrue("the other restored step is still held", flow.steps.first { it.model == "whisper-large-v3-turbo" }.held)
        assertEquals(listOf(PHONE_TARGET, "c-open"), flow.steps.filter { it.active }.map { it.target })
    }

    @Test fun `a restore adds no step, not even a held one, to a connection the phone already had`() {
        addLocal(Connection("c-open", "Mine", ConnectionKind.OPENAI_COMPATIBLE, "https://my.example.org/v1", allowNoKey = true))
        val result = RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        assertEquals(1, result.kept)
        assertTrue(SpeechFlows.load(app).steps.none { it.target == "c-open" })
        assertEquals("only the step of the connection this restore brought", 1, result.speechHeld)
    }

    @Test fun `an address whose path looks like it carries a token is neither saved nor restored`() {
        val bots = listOf(
            "https://api.example.com/bot123456789:" + "AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw/v1", "https://api.example.com/sk-" + "abcdefghijklmnop1234/v1",
            "https://api.example.com/v1/xi-" + "abcdefghij0123456789klmn", "https://api.example.com/aB3dE5gH7jK9mN1pQ3sT5vX7zA9/v1", "https://api.example.com/" + "xQ7p".repeat(10),
        )
        for (url in bots) {
            assertNull(url, RoutingBackup.restorableAddress(url))
            assertTrue(RoutingBackup.parse(doc(listOf(conn(url = url)))).connections.isEmpty())
            val stored = Connection("c-tok", "Tok", ConnectionKind.OPENAI_COMPATIBLE, url)
            val out = String(RoutingBackup.encode(listOf(stored), SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0))), PolishFlow(1, false, emptyList())))
            assertFalse("the address was written", out.contains("c-tok"))
        }
        for (ok in listOf("https://openrouter.ai/api/v1", "https://generativelanguage.googleapis.com/v1beta", "https://x.openai.azure.com/openai/deployments/gpt-4o-mini", "https://api.elevenlabs.io/v1"))
            assertNotNull(ok, RoutingBackup.restorableAddress(ok))
    }

    @Test fun `real provider addresses are kept, whatever their path looks like`() {
        val real = listOf(
            "https://openrouter.ai/api/v1", "https://api.groq.com/openai/v1", "https://api.openai.com/v1", "https://api.anthropic.com/v1", "https://api.elevenlabs.io/v1",
            "https://generativelanguage.googleapis.com/v1beta", "https://generativelanguage.googleapis.com/v1beta/openai", "https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent",
            "https://api-inference.huggingface.co/models/openai/whisper-large-v3", "https://router.huggingface.co/v1", "https://api.deepseek.com/v1", "https://api.mistral.ai/v1",
            "https://api.together.xyz/v1", "https://api.fireworks.ai/inference/v1", "https://api.x.ai/v1", "https://api.perplexity.ai", "https://api.cohere.com/v2",
            "https://myres.openai.azure.com/openai/deployments/gpt-4o-transcribe-2025-03-20", "https://myres.openai.azure.com/openai/deployments/gpt-4o-mini", "https://myres.cognitiveservices.azure.com/openai/v1",
            "https://us-central1-aiplatform.googleapis.com/v1/projects/my-project-123456/locations/us-central1/endpoints/openapi",
            "https://gateway.ai.cloudflare.com/v1/0123456789abcdef0123456789abcdef/my-gateway/openai", "https://api.cloudflare.com/client/v4/accounts/0123456789abcdef0123456789abcdef/ai/v1",
            "https://example.com/key-management-service/v1", "https://example.com/token_exchange/v1", "https://example.com/v1/auth/token-service", "https://my.server.example.org:8443/v1",
            "https://localhost.example.org/api/v1/speech/transcriptions", "https://ollama.example.org/v1", "https://llm.example.org/openai/v1/", "https://api.sarvam.ai/speech-to-text", "https://api.deepgram.com/v1/listen",
            "https://api.assemblyai.com/v2",
        )
        assertEquals(33, real.size)
        for (url in real) assertNotNull("refused a real address: $url", RoutingBackup.restorableAddress(url))
    }

    @Test fun `the credential shapes of common providers are refused wherever they sit in the path`() {
        val keys = listOf(
            "sk-" + "proj-Ab3dEf5hIj7kLm9nOp1qRs3tUv5wXy7zA9bC1dE3", "sk-" + "ant-api03-AbCdEfGh1jKlMnOpQrStUvWxYz_-abc123", "sk_" + "live_Ab3dEf5hIj7kLm9nOp1qRs3t",
            "AIza" + "SyA-1234567890abcdefghijklmnopqrstu_v", "AIza" + "SyB_1234567890-abcdefghijklmnopqrstuv", "0123456789abcdef0123456789abcdef01234567",
            "dGhpcyBpcyBhIHNlY3JldCB0b2tlbg==", "ab+cdEfGh1JkLmNoPqRsTuVw", "eyJhbGciOiJIUzI1NiJ9." + "eyJzdWIiOiIxMjM0NTY3ODkwIn0." + "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c",
            "xi-" + "AbCdEf1234567890GhIjKlMn", "ghp-" + "AbCdEf1234567890GhIjKlMnOp",
        )
        for (key in keys) {
            assertTrue("not refused: $key", RoutingBackup.looksLikeSecret(key))
            assertNull(RoutingBackup.restorableAddress("https://api.example.com/v1/$key"))
            assertTrue(RoutingBackup.parse(doc(listOf(conn(url = "https://api.example.com/$key/v1")))).connections.isEmpty())
        }
        for (name in listOf("0123456789abcdef0123456789abcdef", "key-management-service-account-prod", "token_exchange", "gpt-4o-transcribe-2025-03-20", "us-central1", "sk-learn-docs", "key-vault-2024-01-01-preview", "tok-2024-12-17-preview-model", "key-2024-12-preview-ab12"))
            assertFalse("a name was refused: $name", RoutingBackup.looksLikeSecret(name))
    }

    @Test fun `a connection left out is named with the reason, and a clean set says nothing`() {
        val keyed = Connection("c-k", "My bot", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.com/sk-" + "abcdefghijklmnop1234/v1")
        val plain = Connection("c-p", "Plain", ConnectionKind.OPENAI_COMPATIBLE, "http://insecure.example.com/v1", allowHttp = true)
        val fine = Connection("c-f", "Fine", ConnectionKind.OPENAI_COMPATIBLE, "https://fine.example.org/v1")
        val paired = Connection(PAIRED_SERVER_ID, "Server", ConnectionKind.PAIRED, "http://192.168.1.5:8000", allowHttp = true)
        val line = RoutingBackup.leftOutLine(RoutingBackup.leftOut(listOf(keyed, plain, fine, paired)))!!
        assertTrue(line, line.contains("looks like it contains a key: My bot") && line.contains("not a plain https address: Plain"))
        assertFalse(line.contains("Fine") || line.contains("Server") || line.contains("sk-"))
        assertNull(RoutingBackup.leftOutLine(RoutingBackup.leftOut(listOf(fine, paired))))
    }

    @Test fun `a paired server with an https address is left out whether it is found by its id or by its kind`() {
        val byId = Connection(PAIRED_SERVER_ID, "Server", ConnectionKind.OPENAI_COMPATIBLE, "https://server.example.org/v1")
        val byKind = Connection("c-pair2", "Server two", ConnectionKind.PAIRED, "https://server2.example.org")
        val out = JSONObject(String(RoutingBackup.encode(listOf(openRouter, byId, byKind), SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0),
            FlowStep(PAIRED_SERVER_ID, addedAt = 3, id = "p1", model = "m"), FlowStep("c-pair2", addedAt = 4, id = "p2", model = "m"))), PolishFlow(1, false, emptyList()))))
        assertEquals(listOf("c-open"), (0 until out.getJSONArray("connections").length()).map { out.getJSONArray("connections").getJSONObject(it).getString("id") })
        assertEquals(0, out.getJSONArray("speech_steps").length())
        assertFalse(out.toString().contains("server"))
    }

    @Test fun `a key left in the store under a restored id never meets the new address`() {
        app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE).edit().putString("profile_c-open", "leftover-ciphertext-of-a-removed-connection").commit()
        RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        assertFalse(app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE).contains("profile_c-open"))
        assertEquals("", SecureKeyStorage.profileApiKey(app, "c-open"))
    }

    @Test fun `a connection the phone already has is kept as it is, even when the backup says another address`() {
        addLocal(Connection("c-open", "Mine", ConnectionKind.OPENAI_COMPATIBLE, "https://my.example.org/v1"))
        val result = RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        assertEquals(1, result.kept); assertEquals(2, result.added)
        val mine = Connections.get(app, "c-open")!!
        assertEquals("Mine", mine.name); assertEquals("https://my.example.org/v1", mine.baseUrl)
    }

    @Test fun `names that clash get a number, and a repeat restore adds nothing`() {
        addLocal(Connection("other", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://other.example.org/v1"))
        val snapshot = RoutingBackup.parse(encode())
        val first = RoutingBackup.apply(app, snapshot)
        assertEquals(3, first.added)
        assertEquals("OpenRouter (2)", Connections.get(app, "c-open")!!.name)
        val flowBefore = app.appPrefs().getString("speech_flow_v2", null); val polishBefore = app.appPrefs().getString("polish_flow", null)
        val again = RoutingBackup.apply(app, snapshot)
        assertEquals(0, again.added); assertEquals(3, again.kept); assertEquals(0, again.speechHeld); assertEquals(0, again.polishHeld)
        assertEquals(flowBefore, app.appPrefs().getString("speech_flow_v2", null)); assertEquals(polishBefore, app.appPrefs().getString("polish_flow", null))
    }

    @Test fun `the user's own flow keeps its order, switches and consent, and restored steps come after it`() {
        addLocal(Connection("mine", "Mine", ConnectionKind.OPENAI_COMPATIBLE, "https://mine.example.org/v1", allowNoKey = true))
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("mine", addedAt = 123, id = "keep", model = "whisper-1"), FlowStep(PHONE_TARGET, addedAt = 0)), OnEmpty.TRY_NEXT, true))
        RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        val flow = SpeechFlows.load(app)
        assertEquals("keep", flow.steps.first().id); assertEquals(123L, flow.steps.first().addedAt); assertTrue(flow.steps.first().active)
        assertEquals(OnEmpty.TRY_NEXT, flow.onEmpty); assertTrue(flow.cloudAllowed)
        assertEquals(listOf("keep"), flow.steps.filter { it.active && !it.isPhone }.map { it.id })
    }

    @Test fun `steps of a connection that was refused, or of a kind that cannot do the task, are not added`() {
        val bytes = doc(
            connections = listOf(conn(id = "c-claude", name = "Claude", kind = "anthropic", url = "https://api.anthropic.com/v1"), conn(id = "c-bad", url = "http://insecure.example.com")),
            speech = listOf(JSONObject().put("target", "c-claude").put("model", "m"), JSONObject().put("target", "c-bad").put("model", "m"), JSONObject().put("target", "nobody").put("model", "m")),
            polish = listOf(JSONObject().put("target", "c-bad").put("model", "m")),
        )
        val result = RoutingBackup.apply(app, RoutingBackup.parse(bytes))
        assertEquals(1, result.added); assertEquals(0, result.speechHeld); assertEquals(0, result.polishHeld)
        assertTrue(SpeechFlows.load(app).steps.none { it.target == "c-claude" || it.target == "c-bad" })
        assertEquals(1, result.skipped)
    }

    @Test fun `the sentence for the user names no connection and no address, and says keys and consent are still needed`() {
        val r = RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        val sentence = RoutingBackup.describe(r)
        assertTrue(sentence, sentence.startsWith("3 connections restored"))
        assertTrue(sentence.contains("needs its API key") && sentence.contains("wait for your OK"))
        for (word in listOf("OpenRouter", "openrouter", "https", "Claude", "ElevenLabs")) assertFalse(sentence.contains(word))
        assertEquals("1 connection restored", RoutingBackup.describe(RoutingBackup.Result(1, 0, 0, 0, 0)).substringBefore('.'))
        assertEquals("0 connections restored · 2 kept as on this phone", RoutingBackup.describe(RoutingBackup.Result(0, 2, 0, 0, 0)))
    }

    @Test fun `a connection shows no key and a held step cannot run until the user agrees`() {
        RoutingBackup.apply(app, RoutingBackup.parse(encode()))
        val step = SpeechFlows.load(app).steps.first { it.target == "c-open" }
        assertFalse(step.active)
        // Agreeing is the existing consent tap, which stamps a real time; the key is still missing.
        SpeechFlows.addToFlow(app, "c-open", "whisper-large-v3", "ta", now = 99)
        val agreed = SpeechFlows.load(app).steps.first { it.target == "c-open" && it.model == "whisper-large-v3" }
        assertTrue(agreed.active); assertEquals(99L, agreed.addedAt)
    }
}
