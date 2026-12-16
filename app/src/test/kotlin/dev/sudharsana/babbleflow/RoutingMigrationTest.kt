package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class RoutingMigrationTest {
    private val now = 1_000_000L
    private val or = "https://openrouter.ai/api/v1"
    private fun speech(id: String, name: String, base: String = or, model: String = "openai/whisper-large-v3", noKey: Boolean = false) =
        ProviderProfile(id, name, "speech", "transcription", base, model, allowNoKey = noKey)
    private fun text(id: String, name: String, base: String = or, model: String = "meta-llama/llama-3.3-70b-instruct", protocol: String = "chat", noKey: Boolean = false) =
        ProviderProfile(id, name, "text", protocol, base, model, allowNoKey = noKey)
    private val paired = ProviderProfile(PAIRED_SERVER_ID, "My GPU server", "speech", "transcription", "https://voice.example.com", "whisper-large-v3")
    private fun profilesJson(vararg p: ProviderProfile) = JSONArray().apply { p.forEach { put(it.json()) } }.toString()
    private fun flowJson(vararg s: FlowStep) = SpeechFlow(steps = s.toList()).json().toString()
    private fun step(target: String, enabled: Boolean = true, held: Boolean = false) = FlowStep(target, enabled = enabled, held = held, addedAt = 5)
    private fun state(
        profiles: String? = "[]", flow: String? = null, useLocal: Boolean = true, selected: String? = null, post: Boolean = false,
        route: String? = "paired", cleanupId: String? = null, textId: String? = null,
    ) = LegacyState(profiles, flow, useLocal, selected, post, route, cleanupId, textId)
    private val sharedKey: (String) -> String = { "K" }
    private fun plan(s: LegacyState, keyOf: (String) -> String = sharedKey) = RoutingMigration.plan(s, keyOf, now)

    private val trio get() = profilesJson(paired, speech("or-s", "OpenRouter speech"), text("or-t", "OpenRouter"))

    @Test fun `paired, OpenRouter speech and OpenRouter text with one key become two connections`() {
        val p = plan(state(trio, flowJson(step(PAIRED_SERVER_ID), step("or-s")), useLocal = false, selected = PAIRED_SERVER_ID, post = true, route = "profile", cleanupId = "or-t"))
        assertEquals(setOf(PAIRED_SERVER_ID, "or-s"), p.connections.map { it.id }.toSet())
        val router = p.connections.single { it.id == "or-s" }
        assertEquals("OpenRouter", router.name);assertEquals(ConnectionKind.OPENAI_COMPATIBLE, router.kind);assertEquals(or, router.baseUrl)
        assertEquals(ConnectionKind.PAIRED, p.connections.single { it.id == PAIRED_SERVER_ID }.kind)
        assertEquals(mapOf(PAIRED_SERVER_ID to PAIRED_SERVER_ID, "or-s" to "or-s", "or-t" to "or-s"), p.aliases)
        assertEquals(2, p.speech.version)
        assertEquals(listOf(PAIRED_SERVER_ID to "whisper-large-v3", "or-s" to "openai/whisper-large-v3"), p.speech.steps.map { it.target to it.model })
        assertEquals(listOf("or-s" to "meta-llama/llama-3.3-70b-instruct"), p.polish.steps.map { it.target to it.model })
        assertTrue(p.polish.enabled);assertEquals(now, p.polish.steps[0].addedAt)
        assertTrue(p.dropped.isEmpty());assertTrue(p.renamed.isEmpty())
    }

    @Test fun `a version 1 step with no consent time that is the old selection migrates stamped and not held`() {
        val bare = FlowStep("or-s", addedAt = 0)
        val p = plan(state(trio, flowJson(bare), useLocal = false, selected = "or-s"))
        val migrated = p.speech.steps.single { it.target == "or-s" }
        assertEquals(now, migrated.addedAt)
        assertFalse(migrated.held)
        assertTrue(migrated.active)
    }

    @Test fun `a version 1 step with no consent time and an explicit hold stays held`() {
        val p = plan(state(trio, flowJson(FlowStep("or-s", addedAt = 0, held = true)), useLocal = false, selected = "or-s"))
        val migrated = p.speech.steps.single { it.target == "or-s" }
        assertTrue(migrated.held)
        assertFalse(migrated.active)
        assertEquals(0L, migrated.addedAt)
    }

    @Test fun `a version 1 step with a consent time and an explicit hold stays held`() {
        val p = plan(state(trio, flowJson(FlowStep("or-s", addedAt = 5, held = true)), useLocal = false, selected = "or-s"))
        val migrated = p.speech.steps.single { it.target == "or-s" }
        assertTrue(migrated.held)
        assertEquals(5L, migrated.addedAt)
    }

    @Test fun `an unstamped step that is not the old selection stays held and does not replace the phone choice`() {
        val p = plan(state(trio, flowJson(FlowStep("or-s", addedAt = 0)), useLocal = true))
        assertTrue(p.speech.steps.single().isPhone)
    }

    @Test fun `the same host with different keys stays two connections`() {
        val p = plan(state(trio), keyOf = { if (it == "or-t") "OTHER" else "K" })
        assertEquals(3, p.connections.size)
        assertEquals("or-t", p.aliases["or-t"])
        assertEquals(p.connections.size, p.connections.map { it.name.lowercase() }.toSet().size)
    }

    @Test fun `an empty key never merges, keyless or not`() {
        val two = profilesJson(speech("a", "Fast"), text("b", "Smart"))
        assertEquals(2, plan(state(two), keyOf = { "" }).connections.size)
        assertEquals(2, plan(state(profilesJson(speech("a", "Fast"), text("b", "Smart"))), keyOf = { if (it == "a") "" else "K" }).connections.size)
        val keyless = profilesJson(speech("a", "Fast", noKey = true), text("b", "Smart", noKey = true))
        assertEquals(2, plan(state(keyless), keyOf = { "" }).connections.size)
    }

    @Test fun `two Home profiles at different addresses become Home and Home 2`() {
        val p = plan(state(profilesJson(speech("s", "Home", base = "https://a.example.com"), text("t", "Home", base = "https://b.example.com/v1"))))
        assertEquals(listOf("Home", "Home 2"), p.connections.map { it.name })
        assertEquals(mapOf("t" to "Home"), p.renamed)
    }

    @Test fun `the paired server is named first, so a clashing name moves the other connection`() {
        val p = plan(state(profilesJson(speech("s", "my gpu server", base = "https://a.example.com"), paired)))
        assertEquals("My GPU server", p.connections.single { it.id == PAIRED_SERVER_ID }.name)
        assertEquals("my gpu server 2", p.connections.single { it.id == "s" }.name)
    }

    @Test fun `a merged group takes the name no preset gave, else the host name, else the first name`() {
        assertEquals("Work Router", plan(state(profilesJson(speech("s", "OpenRouter speech"), text("t", "Work Router")))).connections.single().name)
        assertEquals("Groq", plan(state(profilesJson(speech("s", "Groq speech", base = "https://api.groq.com/openai/v1"), text("t", "Groq text", base = "https://api.groq.com/openai/v1")))).connections.single().name)
        assertEquals("Fast", plan(state(profilesJson(speech("s", "Fast", base = "https://x.example.com"), text("t", "Fast", base = "https://x.example.com")))).connections.single().name)
        assertEquals("Ollama / Local Llama", plan(state(profilesJson(text("t", "Ollama / Local Llama", base = "https://x.example.com")))).connections.single().name)
    }

    @Test fun `the legacy preset titles are pinned, in order`() {
        assertEquals(
            listOf(
                "Google Gemini", "Groq Llama (Ultra fast)", "Ollama / Local Llama", "OpenRouter Llama", "My GPU / compatible speech server",
                "OpenAI speech", "Groq speech", "ElevenLabs speech to text", "OpenRouter speech", "Custom speech API", "Anthropic / Claude",
                "OpenAI / Codex API models", "OpenRouter", "Groq text", "Local / open-source text server", "Custom Chat Completions API",
                "Custom Responses API", "Custom Anthropic Messages API",
            ),
            LEGACY_PRESET_TITLES,
        )
    }

    @Test fun `a merged group of generic legacy names is renamed by host and a name the user typed is kept`() {
        val groq = "https://api.groq.com/openai/v1"
        assertEquals("Groq", plan(state(profilesJson(speech("s", "Groq speech", base = groq), text("t", "Groq Llama (Ultra fast)", base = groq)))).connections.single().name)
        assertEquals("OpenRouter", plan(state(profilesJson(speech("s", "OpenRouter speech"), text("t", "OpenRouter Llama")))).connections.single().name)
        assertEquals("My Groq", plan(state(profilesJson(speech("s", "Groq speech", base = groq), text("t", "My Groq", base = groq)))).connections.single().name)
    }

    @Test fun `equal bases merge whatever the spelling, and every member rebuilds its own address`() {
        val p = plan(state(profilesJson(speech("s", "A", base = "https://OpenRouter.ai/api/v1/"), text("t", "B", base = or))))
        assertEquals(1, p.connections.size)
        val conn = p.connections.single()
        for (old in listOf(speech("s", "A", base = "https://OpenRouter.ai/api/v1/"), text("t", "B", base = or))) {
            val task = if (old.role == "speech") Task.SPEECH else Task.POLISH
            assertEquals(old.endpoint(), conn.asProfile(task, old.model).endpoint())
        }
    }

    @Test fun `a member that cannot rebuild its address stays its own connection`() {
        // Corrupt data: a text profile that speaks the transcription protocol. The connection would rebuild it as chat.
        val odd = ProviderProfile("odd", "Odd", "text", "transcription", or, "m")
        val p = plan(state(profilesJson(speech("s", "OpenRouter speech"), odd)))
        assertEquals(2, p.connections.size)
        assertEquals("odd", p.aliases["odd"])
        // A blank speech model has no endpoint, so it cannot anchor a group or join one.
        val blank = plan(state(profilesJson(speech("a", "One", model = ""), speech("b", "Two", model = ""))))
        assertEquals(2, blank.connections.size)
    }

    @Test fun `address difference blocks the merge but a base without v1 still merges with itself`() {
        // https://h without /v1: speech joins /v1 itself, chat also does; the two endpoints are what they were before.
        val base = "https://h.example.com"
        val p = plan(state(profilesJson(speech("s", "Same", base = base), text("t", "Same", base = base))))
        assertEquals(1, p.connections.size)
        assertEquals("https://h.example.com/v1/audio/transcriptions", p.connections[0].asProfile(Task.SPEECH, "openai/whisper-large-v3").endpoint())
        assertEquals("https://h.example.com/v1/chat/completions", p.connections[0].asProfile(Task.POLISH, "m").endpoint())
        // A base with /api: speech gains /v1, text does not. Each keeps exactly its old address.
        val api = "https://h.example.com/api"
        val q = plan(state(profilesJson(speech("s", "Same", base = api), text("t", "Same", base = api))))
        assertEquals(1, q.connections.size)
        assertEquals(speech("s", "x", base = api).endpoint(), q.connections[0].asProfile(Task.SPEECH, "openai/whisper-large-v3").endpoint())
        assertEquals(text("t", "x", base = api).endpoint(), q.connections[0].asProfile(Task.POLISH, "meta-llama/llama-3.3-70b-instruct").endpoint())
    }

    @Test fun `different protocol families never merge even at one address`() {
        val p = plan(state(profilesJson(text("a", "Claude", base = "https://api.example.com/v1", protocol = "anthropic"), text("b", "GPT", base = "https://api.example.com/v1", protocol = "responses"), text("c", "Chat", base = "https://api.example.com/v1"))))
        assertEquals(listOf(ConnectionKind.ANTHROPIC, ConnectionKind.OPENAI_RESPONSES, ConnectionKind.OPENAI_COMPATIBLE), p.connections.map { it.kind })
    }

    @Test fun `a corrupt profile entry is skipped and the rest survive`() {
        val array = JSONArray(profilesJson(speech("a", "Good"))).put(org.json.JSONObject().put("id", "junk")).put("stray text").put(org.json.JSONObject(text("t", "T").json().toString()).put("protocol", "mystery"))
        val p = plan(state(array.toString()))
        assertEquals(listOf("a"), p.connections.map { it.id })
        assertEquals(listOf("profile:junk", "profile:stray text", "profile:t"), p.dropped)
    }

    @Test fun `a held step and a switched off step keep their flags`() {
        val a = speech("a", "A", base = "https://a.example.com");val b = speech("b", "B", base = "https://b.example.com");val c = speech("c", "C", base = "https://c.example.com")
        val p = plan(state(profilesJson(a, b, c), flowJson(step("a", held = true), step("b"), step("c", enabled = false)), useLocal = false, selected = "b"))
        assertEquals(listOf("a", "b", "c"), p.speech.steps.map { it.target })
        assertEquals(listOf(true, false, false), p.speech.steps.map { it.held })
        assertEquals(listOf(true, true, false), p.speech.steps.map { it.enabled })
        assertTrue(p.speech.steps.all { it.addedAt == 5L })
    }

    @Test fun `a stale stored flow loses to the legacy selection`() {
        val a = speech("a", "A", base = "https://a.example.com");val b = speech("b", "B", base = "https://b.example.com")
        val p = plan(state(profilesJson(a, b), flowJson(step("a")), useLocal = false, selected = "b"))
        assertEquals(listOf("b"), p.speech.steps.map { it.target })
        assertEquals(now, p.speech.steps[0].addedAt)
        val phone = plan(state(profilesJson(a), flowJson(step("a")), useLocal = true))
        assertEquals(listOf(PHONE_TARGET), phone.speech.steps.map { it.target });assertEquals("", phone.speech.steps[0].model)
    }

    @Test fun `a step whose profile is gone is kept as it was`() {
        val p = plan(state("[]", flowJson(step("ghost")), useLocal = false, selected = "ghost"))
        assertEquals(listOf("ghost" to ""), p.speech.steps.map { it.target to it.model })
    }

    @Test fun `a later duplicate of the same connection, model and language is dropped`() {
        val p = plan(state(profilesJson(speech("s1", "A"), speech("s2", "B")), flowJson(step("s1"), step("s2")), useLocal = false, selected = "s1"))
        assertEquals(1, p.connections.size)
        assertEquals(listOf("s1"), p.speech.steps.map { it.target })
        assertEquals(listOf("step:s2"), p.dropped)
        // A different model on the same connection is a second step, not a duplicate.
        val q = plan(state(profilesJson(speech("s1", "A"), speech("s2", "B", model = "whisper-1")), flowJson(step("s1"), step("s2")), useLocal = false, selected = "s1"))
        assertEquals(listOf("openai/whisper-large-v3", "whisper-1"), q.speech.steps.map { it.model })
        assertEquals(2, q.speech.steps.map { it.id }.toSet().size)
    }

    @Test fun `cleanup through the paired server`() {
        val withPaired = plan(state(profilesJson(paired), post = true, route = "paired"))
        assertEquals(listOf(PAIRED_SERVER_ID to ""), withPaired.polish.steps.map { it.target to it.model })
        assertTrue(withPaired.polish.enabled)
        assertTrue(plan(state("[]", post = true, route = "paired")).polish.steps.isEmpty())
        assertTrue(plan(state(profilesJson(paired), post = true, route = null)).polish.steps.size == 1)
        assertFalse(plan(state(profilesJson(paired), post = false)).polish.enabled)
    }

    @Test fun `cleanup through a profile uses the merged connection and that profile's model`() {
        val p = plan(state(trio, post = true, route = "profile", cleanupId = "or-t"))
        assertEquals(listOf("or-s" to "meta-llama/llama-3.3-70b-instruct"), p.polish.steps.map { it.target to it.model })
        assertTrue(plan(state(trio, post = true, route = "profile", cleanupId = "ghost")).polish.steps.isEmpty())
        assertTrue(plan(state(trio, post = true, route = "profile", cleanupId = "or-s")).polish.steps.isEmpty()) // a speech profile cannot polish
        assertTrue(plan(state(trio, post = true, route = "profile", cleanupId = null)).polish.steps.isEmpty())
    }

    @Test fun `the writing profile becomes a writing choice`() {
        assertEquals(WritingChoice(1, "or-s", "meta-llama/llama-3.3-70b-instruct"), plan(state(trio, textId = "or-t")).writing)
        assertNull(plan(state(trio, textId = "ghost")).writing)
        assertNull(plan(state(trio, textId = "or-s")).writing)
        assertNull(plan(state(trio)).writing)
    }

    @Test fun `plan never throws on garbage`() {
        val garbage = listOf(null, "", "not json", "{}", "[1,2,null]", """[{"id":5}]""", "[[[[", "[" + "{\"id\":\"x\"},".repeat(3) + "]")
        for (g in garbage) {
            val p = plan(state(g, flow = g, useLocal = false, selected = g, route = g, cleanupId = g, textId = g))
            assertEquals(2, p.speech.version)
        }
        val throwingKey = RoutingMigration.plan(state(trio), { error("keystore locked") }, now)
        assertEquals(3, throwingKey.connections.size) // an unreadable key reads as empty, so nothing merges
    }

    @Test fun `the plan is stable when run twice`() {
        val s = state(trio, flowJson(step(PAIRED_SERVER_ID), step("or-s")), useLocal = false, selected = PAIRED_SERVER_ID, post = true, route = "profile", cleanupId = "or-t", textId = "or-t")
        assertEquals(plan(s), plan(s))
    }
}

/** `ensure` against a captured 0.14 install: what the planner decides is written once, atomically, and the old keys stay as they were. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RoutingMigrationEnsureTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val p get() = c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)

    /** The Android Keystore is absent under Robolectric, so keys come from a fake: OpenRouter speech and text share one. */
    private val keys = mapOf(
        PAIRED_SERVER_ID to "paired-token", "or-speech" to "shared-or-key", "or-text" to "shared-or-key", "groq-speech" to "groq-key",
        "home-speech" to "", "home-text" to "", "gemini-text" to "gemini-key",
    )
    private val keyOf: (String) -> String = { keys[it].orEmpty() }
    private val newKeys = listOf("connections", "speech_flow_v2", "polish_flow", "writing_choice", "connection_aliases", "routing_version")

    /** Loads the captured fixture into the prefs file: `<string>`, `<boolean>`, `<int>` and `<long>` entries. */
    private fun loadFixture(prefs: SharedPreferences, name: String = "prefs/v0_14_mix.xml") {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(javaClass.classLoader!!.getResourceAsStream(name)!!)
        val edit = prefs.edit().clear()
        val nodes = doc.documentElement.childNodes
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? org.w3c.dom.Element ?: continue
            val key = e.getAttribute("name")
            when (e.tagName) {
                "string" -> edit.putString(key, e.textContent)
                "boolean" -> edit.putBoolean(key, e.getAttribute("value").toBoolean())
                "int" -> edit.putInt(key, e.getAttribute("value").toInt())
                "long" -> edit.putLong(key, e.getAttribute("value").toLong())
                else -> error("unexpected ${e.tagName}")
            }
        }
        assertTrue(edit.commit())
    }

    private fun legacyProfiles() = JSONArray(p.getString("provider_profiles", null)!!).let { a -> (0 until a.length()).map { ProviderProfile.fromJson(a.getJSONObject(it)) } }.associateBy { it.id }

    @Before fun fixture() { awaitStartupStamp(c); loadFixture(p) }

    @Test fun `the fixture is what a realistic 0_14 install looks like`() {
        assertEquals(7, legacyProfiles().size)
        assertFalse(p.contains("routing_version"))
        assertTrue(newKeys.none { p.contains(it) })
        assertEquals(listOf("configured-server", "or-speech", "groq-speech", "home-speech"), JSONObject(p.getString("speech_flow", null)!!).getJSONArray("steps").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("target") } })
    }

    @Test fun `every step keeps its endpoint, protocol, model, flags and key`() {
        assertTrue(RoutingMigration.ensure(c, keyOf))
        val old = legacyProfiles()
        val connections = Connections.all(c).associateBy { it.id }
        val speech = SpeechFlows.load(c).steps
        val legacyOrder = listOf("configured-server", "or-speech", "groq-speech", "home-speech")
        assertEquals(legacyOrder.size, speech.size)
        for ((step, oldId) in speech.zip(legacyOrder)) {
            val was = old.getValue(oldId)
            val now = connections.getValue(step.target).asProfile(Task.SPEECH, step.model, step.language)
            assertEquals(oldId, was.endpoint(), now.endpoint())
            assertEquals(oldId, was.protocol, now.protocol)
            assertEquals(oldId, was.model, now.model)
            assertEquals(oldId, was.language, now.language)
            assertEquals(oldId, was.allowHttp, now.allowHttp);assertEquals(oldId, was.allowNoKey, now.allowNoKey)
            assertEquals(oldId, keyOf(oldId), keyOf(step.target)) // the key already sits at the connection's slot
        }
        val polish = PolishFlows.load(c)
        val cleanup = old.getValue("or-text")
        val cleanupNow = connections.getValue(polish.steps.single().target).asProfile(Task.POLISH, polish.steps.single().model)
        assertEquals(cleanup.endpoint(), cleanupNow.endpoint());assertEquals(cleanup.protocol, cleanupNow.protocol);assertEquals(cleanup.model, cleanupNow.model)
        assertEquals(keyOf("or-text"), keyOf(polish.steps.single().target))
        val writing = WritingChoices.load(c)!!
        val writingNow = connections.getValue(writing.target).asProfile(Task.WRITING, writing.model)
        assertEquals(old.getValue("gemini-text").endpoint(), writingNow.endpoint());assertEquals("gemini", writingNow.protocol);assertEquals("gemini-2.5-flash", writing.model)
    }

    @Test fun `OpenRouter appears once, the two Homes stay apart and flags survive`() {
        RoutingMigration.ensure(c, keyOf)
        val connections = Connections.all(c)
        assertEquals(listOf("Google Gemini", "Groq speech", "Home", "Home 2", "My GPU server", "OpenRouter"), connections.map { it.name }.sorted())
        val router = connections.single { it.id == "or-speech" }
        assertEquals("OpenRouter", router.name)
        assertEquals(1, SpeechFlows.load(c).steps.count { it.target == "or-speech" }) // one OpenRouter step in speech, one in polishing
        assertEquals("or-speech", PolishFlows.load(c).steps.single().target) // polishing joins the same connection
        assertEquals(mapOf("or-speech" to "or-speech", "or-text" to "or-speech"), JSONObject(p.getString("connection_aliases", null)!!).let { j -> listOf("or-speech", "or-text").associateWith { j.getString(it) } })
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(true, true, false, true), steps.map { it.enabled })
        assertEquals(listOf(false, false, false, true), steps.map { it.held })
        assertEquals(listOf("auto", "auto", "ta", "en"), steps.map { it.language })
    }

    @Test fun `ensure writes every new key together and sets the version`() {
        RoutingMigration.ensure(c, keyOf)
        assertTrue(newKeys.all { p.contains(it) })
        assertEquals(2, p.getInt("routing_version", 0))
        assertTrue(PolishFlows.load(c).enabled)
    }

    @Test fun `every legacy key is byte identical afterwards`() {
        val before = p.all.toMap()
        RoutingMigration.ensure(c, keyOf)
        val after = p.all
        for ((k, v) in before) assertEquals("legacy key $k changed", v, after[k])
        assertEquals(before.keys + newKeys.toSet(), after.keys)
    }

    @Test fun `running ensure twice gives identical prefs`() {
        RoutingMigration.ensure(c, keyOf)
        val first = p.all.toMap()
        RoutingMigration.ensure(c, keyOf)
        assertEquals(first, p.all.toMap())
        // Even planning again from the same legacy keys writes the same bytes.
        val again = RoutingMigration.ensureOn(p.also { it.edit().remove("routing_version").commit() }, keyOf, 5L) {}
        assertTrue(again)
        val second = p.all.toMap()
        p.edit().remove("routing_version").commit()
        RoutingMigration.ensureOn(p, keyOf, 5L) {}
        assertEquals(second, p.all.toMap())
    }

    @Test fun `once the version is 2 nothing else is read or written`() {
        RoutingMigration.ensure(c, keyOf)
        val failing = FailingPrefs(p)
        assertTrue(RoutingMigration.ensureOn(failing, keyOf, 1L) { error("must not run") })
        assertEquals(0, failing.commits)
    }

    @Test fun `the legacy mirrors are still written after migration`() {
        RoutingMigration.ensure(c, keyOf)
        // The keystore is absent here, so only the keyless Home connection can lead the flow; its step was held and is now agreed to.
        val flow = SpeechFlow(2, SpeechFlows.load(c).steps.filter { it.target == "home-speech" }.map { it.copy(held = false) })
        SpeechFlows.save(c, flow)
        assertEquals("home-speech", p.getString("selected_speech_profile", null));assertFalse(p.getBoolean("use_local", true))
        assertEquals("m-home", p.getString("server_model", null));assertEquals("en", p.getString("server_language", null))
        assertEquals("https://home-a.example.com/v1", p.getString("server_url", null))
        PolishFlows.save(c, PolishFlows.load(c).copy(enabled = false))
        assertFalse(p.getBoolean("use_post_processing", true))
        // Nothing writes the v1 flow or the old cleanup and writing keys again.
        assertEquals(JSONObject(loadedLegacyFlow).toString(), JSONObject(p.getString("speech_flow", null)!!).toString())
        assertEquals("or-text", p.getString("selected_cleanup_profile", null));assertEquals("gemini-text", p.getString("selected_text_profile", null))
    }
    private val loadedLegacyFlow get() = javaClass.classLoader!!.getResourceAsStream("prefs/v0_14_mix.xml")!!.bufferedReader().readText().let { xml ->
        Regex("""<string name="speech_flow">(.*?)</string>""").find(xml)!!.groupValues[1].replace("&quot;", "\"").replace("&amp;", "&")
    }

    @Test fun `a failing commit leaves the version unset and the next call plans again`() {
        val failing = FailingPrefs(p)
        assertFalse(RoutingMigration.ensureOn(failing, keyOf, 1L) {})
        assertEquals(1, failing.commits)
        assertFalse(p.contains("routing_version"));assertTrue(newKeys.none { p.contains(it) })
        assertTrue(RoutingMigration.ensureOn(p, keyOf, 1L) {})
        assertEquals(2, p.getInt("routing_version", 0))
    }

    @Test fun `a loader called without the activity runs the migration`() {
        assertFalse(p.contains("routing_version"))
        val flow = SpeechFlows.load(c) // the keyboard, overlay and recording service start here
        assertEquals(2, p.getInt("routing_version", 0))
        assertEquals(4, flow.steps.size)
        assertEquals("openai/whisper-large-v3", flow.steps[1].model)
    }

    @Test fun `every loader triggers the migration on its own`() {
        val loaders: List<() -> Unit> = listOf(
            { Connections.all(c) }, { SpeechFlows.load(c) }, { PolishFlows.load(c) }, { WritingChoices.load(c) },
            { WritingChoices.profile(c) }, { CleanupProviderConfig.load(c) }, { runCatching { CleanupRouting.capture(c) } },
            { SpeechFlows.primaryProfile(c) }, { runCatching { PairedServer.capture(c) } },
        )
        for (load in loaders) {
            loadFixture(p)
            load()
            assertEquals(2, p.getInt("routing_version", 0))
        }
    }

    @Test fun `an install with nothing set up migrates to the phone and no connections`() {
        p.edit().clear().commit()
        RoutingMigration.ensure(c, keyOf)
        assertTrue(Connections.all(c).isEmpty())
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        assertFalse(PolishFlows.load(c).enabled);assertNull(WritingChoices.load(c))
    }

    @Test fun `a planner failure writes nothing and the next call retries`() {
        assertFalse(RoutingMigration.ensureOn(p, keyOf, 1L, planner = { _, _, _ -> null }) {})
        assertFalse(p.contains("routing_version"));assertTrue(newKeys.none { p.contains(it) })
        // The loaders still behave: empty stores, audio on the phone.
        assertTrue(RoutingMigration.ensureOn(p, keyOf, 1L) {})
        assertEquals(2, p.getInt("routing_version", 0))
    }

    @Test fun `ensure never throws and a pref of the wrong type leaves the version unset`() {
        p.edit().putString("use_local", "not a boolean").commit()
        assertFalse(RoutingMigration.ensure(c, keyOf))
        assertFalse(p.contains("routing_version"))
        assertTrue(Connections.all(c).isEmpty())
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        assertFalse(PolishFlows.load(c).enabled);assertNull(WritingChoices.load(c))
        p.edit().putBoolean("use_local", false).commit()
        assertTrue(RoutingMigration.ensure(c, keyOf))
    }

    @Test fun `a legacy migration that throws does not stop the plan`() {
        assertTrue(RoutingMigration.ensureOn(p, keyOf, 1L) { error("old install is odd") })
        assertEquals(2, p.getInt("routing_version", 0))
        assertEquals(4, SpeechFlows.load(c).steps.size)
    }

    /** Prefs whose writes never land: `commit()` reports failure, as a full disk would. */
    private class FailingPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        var commits = 0
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            override fun putString(key: String?, value: String?) = this.also { }
            override fun putInt(key: String?, value: Int) = this.also { }
            override fun putBoolean(key: String?, value: Boolean) = this.also { }
            override fun commit(): Boolean { commits++; return false }
            override fun apply() {}
        }
    }
}
