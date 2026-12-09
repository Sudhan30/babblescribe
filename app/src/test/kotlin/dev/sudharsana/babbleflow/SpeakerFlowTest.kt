package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The speaker flow model and store (ADR-011 section 2): round trip, defaults, consent on add, holds, and which connections can serve it. */
@RunWith(RobolectricTestRunner::class)
class SpeakerFlowTest {
    private val c: Context get() = ApplicationProvider.getApplicationContext()
    private fun eleven(id: String = "el", name: String = "ElevenLabs", host: String = "api.elevenlabs.io") =
        ProviderProfile(id, name, "speech", "elevenlabs", "https://$host/v1", "scribe_v2")
    private fun openAi(id: String = "oa") = ProviderProfile(id, "OpenAI", "speech", "transcription", "https://api.openai.com/v1", "m", allowNoKey = true)
    private fun scribe(target: String = "el", added: Long = 5) = FlowStep(target, addedAt = added, id = "k-$target", model = "scribe_v2")

    @Before fun clean() { c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    /** AndroidKeyStore does not exist under Robolectric, so a connection that needs a key is written straight into the store, as the connection list reads it. */
    private fun seed(vararg profiles: ProviderProfile) {
        Connections.all(c) // runs the routing migration first, which would otherwise replace what is written below
        c.appPrefs().edit().putString(Connections.KEY, Connection.encode(profiles.map { it.toConnection() })).commit()
    }

    // Which connections can serve speaker steps

    @Test fun `ElevenLabs and Deepgram can serve speaker steps and nothing else can`() {
        assertEquals(
            setOf(ConnectionKind.ELEVENLABS, ConnectionKind.DEEPGRAM),
            ConnectionKind.entries.filter { it.speakers }.toSet(),
        )
        assertTrue(ConnectionKind.DEEPGRAM.speech && ConnectionKind.ELEVENLABS.speech)
    }

    // Model and JSON

    @Test fun `json round trips every step field and drops the speech only language`() {
        val flow = SpeakerFlow(1, listOf(phoneSpeakerStep(), scribe().copy(held = true, enabled = false)))
        val back = SpeakerFlow.fromJson(JSONObject(flow.json().toString()))
        assertEquals(flow, back)
        assertFalse("a speaker step has no language", flow.json().getJSONArray("steps").getJSONObject(1).has("language"))
        assertEquals(1, flow.json().getInt("version"))
    }

    @Test fun `unknown fields are tolerated and an unknown version is refused`() {
        val text = """{"version":1,"future":{"x":1},"steps":[{"target":"el","id":"k","model":"scribe_v2","added_at":9,"enabled":true,"surprise":[1,2]}]}"""
        val flow = SpeakerFlow.fromJson(JSONObject(text))
        assertEquals("el", flow.steps.single().target); assertEquals(9L, flow.steps.single().addedAt)
        assertThrows(IllegalArgumentException::class.java) { SpeakerFlow.fromJson(JSONObject("""{"version":2,"steps":[]}""")) }
    }

    @Test fun `a stored value that cannot be read is an empty flow, never the defaults`() {
        c.appPrefs().edit().putString(SpeakerFlows.KEY, """{"version":9,"steps":[]}""").commit()
        assertTrue(SpeakerFlows.read(c.appPrefs()) { SpeakerFlow(1, listOf(scribe())) }.steps.isEmpty())
        c.appPrefs().edit().putString(SpeakerFlows.KEY, "nonsense").commit()
        assertTrue(SpeakerFlows.read(c.appPrefs()) { SpeakerFlow(1, listOf(scribe())) }.steps.isEmpty())
        c.appPrefs().edit().remove(SpeakerFlows.KEY).commit()
        assertEquals(1, SpeakerFlows.read(c.appPrefs()) { SpeakerFlow(1, listOf(scribe())) }.steps.size)
    }

    @Test fun `reorder, switch and remove touch only what they name`() {
        val flow = SpeakerFlow(1, listOf(phoneSpeakerStep(), scribe("a"), scribe("b")))
        assertEquals(listOf("a", "b", PHONE_TARGET), flow.moved(0, 5).steps.map { it.target })
        assertSame(flow, flow.moved(9, 0)); assertSame(flow, flow.moved(1, 1))
        assertEquals(listOf(true, false, true), flow.withEnabled(1, false).steps.map { it.enabled })
        assertEquals(listOf(PHONE_TARGET, "b"), flow.without(1).steps.map { it.target })
    }

    // Defaults and the last resort (owner decision: phone first)

    private fun speechWith(vararg steps: FlowStep) = SpeechFlow(2, steps.toList())
    private fun conns() = listOf(eleven().toConnection(), openAi().toConnection())

    @Test fun `no default ever contains a cloud step, whatever the speech flow holds`() {
        val speechFlows = listOf(
            speechWith(),
            speechWith(FlowStep("el", addedAt = 7, id = "s1", model = "scribe_v2")),
            speechWith(FlowStep("el", enabled = false, addedAt = 7, model = "scribe_v2")),
            speechWith(FlowStep("el", held = true, addedAt = 7, model = "scribe_v2")),
            speechWith(FlowStep("oa", addedAt = 7, model = "m"), FlowStep(PHONE_TARGET, addedAt = 0)),
            speechWith(FlowStep(PHONE_TARGET, addedAt = 0)),
        )
        speechFlows.forEach { speech ->
            listOf(true, false).forEach { pack ->
                val flow = defaultSpeakerFlow(pack)
                assertTrue("pack=$pack", flow.steps.all { it.isPhone })
                assertEquals("pack=$pack", if (pack) listOf(PHONE_TARGET) else emptyList<String>(), flow.steps.map { it.target })
            }
        }
    }

    @Test fun `a stored default carries no consent stamp copied from the speech flow`() {
        seed(eleven())
        // Every write path saves what load() returns, so nothing in it may be a cloud step, even with ElevenLabs set up for speech.
        SpeakerFlows.addPhone(c)
        assertTrue(SpeakerFlows.load(c).steps.none { !it.isPhone })
        assertTrue(SpeakerFlows.effective(c).steps.none { !it.isPhone })
    }

    @Test fun `the phone is added as the last resort only when the pack is downloaded`() {
        val flow = SpeakerFlow(1, listOf(scribe()))
        assertSame(flow, withSpeakerLastResort(flow, packReady = false))
        assertEquals(listOf("el", PHONE_TARGET), withSpeakerLastResort(flow, true).steps.map { it.target })
        assertEquals("an empty flow still gets the phone", listOf(PHONE_TARGET), withSpeakerLastResort(SpeakerFlow(), true).steps.map { it.target })
        val own = SpeakerFlow(1, listOf(phoneSpeakerStep().copy(enabled = false), scribe()))
        assertSame("a phone step the user switched off stays off", own, withSpeakerLastResort(own, true))
        assertTrue(SpeakerFlow().let { withSpeakerLastResort(it, false) }.steps.isEmpty())
    }

    @Test fun `the summary names the steps in order and the automatic last resort`() {
        val flow = SpeakerFlow(1, listOf(scribe()))
        assertEquals("Speakers · ElevenLabs", speakerFlowSummary(c, flow, conns(), packReady = false))
        assertEquals("Speakers · ElevenLabs, then this phone", speakerFlowSummary(c, flow, conns(), packReady = true))
        assertEquals("Speakers · This phone, then ElevenLabs", speakerFlowSummary(c, SpeakerFlow(1, listOf(phoneSpeakerStep(), scribe())), conns(), true))
        assertEquals("Speakers · Not set up yet", speakerFlowSummary(c, SpeakerFlow(), conns(), false))
        assertEquals("Speakers · Needs your OK", speakerFlowSummary(c, SpeakerFlow(1, listOf(scribe().copy(held = true))), conns(), false))
    }

    // The store: consent on add

    @Test fun `a cloud step cannot be saved without the consent tap`() {
        seed(eleven())
        val noConsent = SpeakerFlow(1, listOf(scribe(added = 0)))
        assertEquals("Add the connection to your speaker labels before using it", assertThrows(IllegalArgumentException::class.java) { SpeakerFlows.save(c, noConsent) }.message)
        assertEquals("nothing was written", null, c.appPrefs().getString(SpeakerFlows.KEY, null))
    }

    @Test fun `addToFlow is the consent tap, it stamps the time and goes last`() {
        seed(eleven())
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(phoneSpeakerStep())))
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 1234)
        val steps = SpeakerFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET, "el"), steps.map { it.target })
        assertEquals(1234L, steps[1].addedAt)
        // Adding it again moves it to the end with a fresh stamp and does not duplicate it.
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 9999)
        assertEquals(1, SpeakerFlows.load(c).steps.count { it.target == "el" }); assertEquals(9999L, SpeakerFlows.load(c).steps.last().addedAt)
    }

    @Test fun `a connection that cannot find speakers cannot be added, and a removed one is refused`() {
        seed(openAi())
        assertEquals("This connection cannot find speakers", assertThrows(IllegalArgumentException::class.java) { SpeakerFlows.addToFlow(c, "oa", "m") }.message)
        assertThrows(IllegalArgumentException::class.java) { SpeakerFlows.addToFlow(c, "nobody", "scribe_v2") }
        assertTrue("nothing joined", SpeakerFlows.load(c).steps.none { it.target == "oa" || it.target == "nobody" })
    }

    @Test fun `the phone joins without consent and only once, and a model change keeps place and consent`() {
        seed(eleven())
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 77)
        SpeakerFlows.addPhone(c); SpeakerFlows.addPhone(c)
        assertEquals(listOf("el", PHONE_TARGET), SpeakerFlows.load(c).steps.map { it.target })
        val id = SpeakerFlows.load(c).steps[0].id
        SpeakerFlows.updateStep(c, id, "scribe_v1")
        val step = SpeakerFlows.load(c).steps[0]
        assertEquals("scribe_v1", step.model); assertEquals(77L, step.addedAt); assertFalse(step.held)
        assertThrows(IllegalArgumentException::class.java) { SpeakerFlows.updateStep(c, "missing", "x") }
    }

    // Holds and removal

    @Test fun `a held step keeps its place and model, gets no engine, and comes back only with its own consent tap`() {
        seed(eleven())
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 10)
        SpeakerFlows.hold(c, "el")
        val held = SpeakerFlows.load(c).steps.single()
        assertTrue(held.held); assertEquals("its place and model stay", "scribe_v2", held.model)
        assertTrue("a held step gets no engine", SpeakerFlows.resolve(c, SpeakerFlows.load(c)) { _, _, _ -> FakeEngineForResolve }.isEmpty())
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 20)
        val back = SpeakerFlows.load(c).steps.single()
        assertFalse(back.held); assertEquals(20L, back.addedAt)
    }

    @Test fun `an address change holds the stored steps of that connection and no other`() {
        seed(eleven(), eleven("el2", "Other"))
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 10); SpeakerFlows.addToFlow(c, "el2", "scribe_v2", now = 11)
        val p = c.appPrefs()
        val edit = p.edit(); SpeakerFlows.holdInto(edit, p, "el"); edit.commit()
        assertEquals(listOf(true, false), SpeakerFlows.load(c).steps.map { it.held })
        // Nothing stored, nothing to hold: the call is a no-op rather than an error.
        p.edit().remove(SpeakerFlows.KEY).commit()
        val again = p.edit(); SpeakerFlows.holdInto(again, p, "el"); again.commit()
        assertNull(p.getString(SpeakerFlows.KEY, null))
    }

    @Test fun `removing a connection removes its speaker steps and the usage label shows while it is in use`() {
        val con = eleven().toConnection(); seed(eleven())
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 10)
        assertEquals(listOf("speaker labels"), connectionUsage(con, ConnectionRouting.load(c)))
        Connections.remove(c, con)
        assertTrue(SpeakerFlows.load(c).steps.none { it.target == "el" })
    }

    // Engines

    private object FakeEngineForResolve : SpeakerEngine {
        override val caps = SpeakerCaps(EngineNetwork.CLOUD, null, null, true)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline) = SpeakerOutcome.Failed(FailureKind.EMPTY, Delivery.NOT_SENT, "")
    }

    @Test fun `a step with no cloud engine is left out, and only the phone step is built from it`() {
        seed(eleven())
        SpeakerFlows.addToFlow(c, "el", "scribe_v2", now = 10); SpeakerFlows.addPhone(c)
        val flow = SpeakerFlows.load(c)
        assertEquals(listOf("This phone"), SpeakerFlows.resolve(c, flow, cloud = { _, _, _ -> null }).map { it.name })
        assertEquals("the phone step names the pack", listOf(SPEAKER_PACK_MODEL_ID), SpeakerFlows.resolve(c, flow, cloud = { _, _, _ -> null }).map { it.model })
    }

    @Test fun `ElevenLabs gets the Scribe engine, and no other connection kind has one`() {
        val con = eleven().toConnection()
        val step = scribe()
        val engine = cloudSpeakerEngine(con, step, "xi") as ScribeSpeakerEngine
        assertEquals(EngineNetwork.CLOUD, engine.caps.network); assertTrue(engine.caps.allInOne)
        assertNull(cloudSpeakerEngine(con.copy(kind = ConnectionKind.DEEPGRAM), step, "k"))
        assertNull(cloudSpeakerEngine(con.copy(kind = ConnectionKind.OPENAI_COMPATIBLE), step, "k"))
        assertTrue(CLOUD_SPEAKER_ENGINES)
    }

    @Test fun `the offer and the engine read one rule for every connection kind`() {
        val step = scribe()
        ConnectionKind.values().forEach { kind ->
            val con = eleven().toConnection().copy(kind = kind)
            assertEquals("$kind", cloudSpeakerEngine(con, step, "k") != null, hasSpeakerEngine(kind))
        }
        assertTrue(hasSpeakerEngine(ConnectionKind.ELEVENLABS))
        assertFalse(hasSpeakerEngine(ConnectionKind.DEEPGRAM))
        assertTrue("a Deepgram step somebody saved stays valid", ConnectionKind.DEEPGRAM.speakers)
    }

    // The screen's status words

    @Test fun `step status says what stops a step, in plain words`() {
        val con = eleven().toConnection()
        fun st(step: FlowStep = scribe(), key: String = "xi", cloud: Boolean = true, pack: Boolean = true, phoneOnly: Boolean = false, connection: Connection? = con) =
            speakerStepStatus(c, step, connection, key, cloud, pack, phoneOnly)
        assertEquals("Ready" to false, st(phoneSpeakerStep()))
        assertEquals("Speaker pack not downloaded" to true, st(phoneSpeakerStep(), pack = false))
        assertEquals("Off" to false, st(phoneSpeakerStep().copy(enabled = false)))
        assertEquals("Needs your OK" to true, st(scribe().copy(held = true)))
        assertEquals("Key missing" to true, st(key = ""))
        assertEquals("Connection removed" to true, st(connection = null))
        assertEquals("Skipped, private only" to false, st(cloud = false))
        assertEquals("Skipped, on this phone only" to false, st(phoneOnly = true))
        // M7: ElevenLabs has an engine, so a runnable step is Ready. A Deepgram step can label speakers but has no engine yet, and says so.
        assertEquals("Ready" to false, st())
        val deepgram = ProviderProfile("dg", "Deepgram", "speech", "deepgram", "https://api.deepgram.com/v1", "nova-3").toConnection()
        assertEquals(c.getString(R.string.speakerscr_status_pending) to false, st(step = scribe("dg").copy(model = "nova-3"), connection = deepgram))
    }

    @Test fun `the consent copy says the whole recording goes there`() {
        assertTrue(speakerConsentText(c, "ElevenLabs", "api.elevenlabs.io", stepAbove = false).contains("the whole recording of your meeting goes to ElevenLabs (api.elevenlabs.io)"))
        assertTrue(speakerConsentText(c, "ElevenLabs", "api.elevenlabs.io", stepAbove = true).startsWith("When the steps above can't find who spoke"))
    }

    @Test fun `the route and its titles exist`() {
        assertEquals("Speaker labels", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.SPEAKER_FLOW)); assertEquals("speaker labels", Routes.backLabel(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.SPEAKER_FLOW))
        assertEquals(Routes.SPEAKER_FLOW, Routes.resolveInternal("speaker-flow")); assertEquals(Routes.SPEECH, Routes.resolve("speaker-flow")); assertTrue(Routes.isKnown("speaker-flow"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.SPEAKER_FLOW))
    }

    // resolve(): the same checks as save, and the cloud network rule

    private fun cloudEngine(network: EngineNetwork = EngineNetwork.CLOUD) = object : SpeakerEngine {
        override val caps = SpeakerCaps(network, null, null, allInOne = true)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome = error("not called")
    }

    @Test fun `resolve refuses an engine of a third party kind that does not report the cloud`() {
        seed(eleven())
        val flow = SpeakerFlow(1, listOf(scribe()))
        listOf(EngineNetwork.NONE, EngineNetwork.PRIVATE).forEach { n ->
            assertTrue("$n", SpeakerFlows.resolve(c, flow, { "key" }, { _, _, _ -> cloudEngine(n) }).isEmpty())
        }
        assertEquals(listOf("ElevenLabs"), SpeakerFlows.resolve(c, flow, { "key" }, { _, _, _ -> cloudEngine() }).map { it.name })
    }

    @Test fun `resolve runs the save checks and leaves out a step that fails them`() {
        seed(eleven())
        val noConsent = SpeakerFlow(1, listOf(scribe(added = 0)))
        assertTrue(SpeakerFlows.resolve(c, noConsent, { "key" }, { _, _, _ -> cloudEngine() }).isEmpty())
        val gone = SpeakerFlow(1, listOf(scribe(target = "nobody")))
        assertTrue(SpeakerFlows.resolve(c, gone, { "key" }, { _, _, _ -> cloudEngine() }).isEmpty())
        val twice = SpeakerFlow(1, listOf(scribe(), scribe().copy(id = "other")))
        assertEquals("the second copy of a model is left out", 1, SpeakerFlows.resolve(c, twice, { "key" }, { _, _, _ -> cloudEngine() }).size)
    }

    @Test fun `stillActive follows the stored step and its connection`() {
        seed(eleven())
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe())))
        val rs = SpeakerFlows.resolve(c, SpeakerFlows.load(c), { "key" }, { _, _, _ -> cloudEngine() }).single()
        assertTrue(SpeakerFlows.stillActive(c, rs))
        SpeakerFlows.hold(c, "el")
        assertFalse("held", SpeakerFlows.stillActive(c, rs))
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe().copy(enabled = false))))
        assertFalse("off", SpeakerFlows.stillActive(c, rs))
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe())))
        assertTrue(SpeakerFlows.stillActive(c, rs))
        seed(eleven(host = "api.elsewhere.example"))
        assertFalse("address changed", SpeakerFlows.stillActive(c, rs))
        seed(openAi())
        assertFalse("connection deleted", SpeakerFlows.stillActive(c, rs))
    }

    // The live route reads the stores (re-audit N2, N3)

    private fun speechPref(json: String?) = c.appPrefs().edit().apply { if (json == null) remove(SpeechFlows.KEY) else putString(SpeechFlows.KEY, json) }.commit()
    private fun speechJson(version: Int, cloud: Boolean) = """{"version":$version,"cloud_allowed":$cloud,"steps":[{"target":"phone","added_at":0}]}"""

    @Test fun `Phone and my server only reads the stored flow, and a damaged or newer value keeps the cloud off`() {
        seed(eleven())
        Connections.all(c)
        speechPref(null)
        assertTrue("nothing stored is the default", SpeakerFlows.liveRoute(c).cloudAllowed())
        speechPref(speechJson(2, true)); assertTrue(SpeakerFlows.liveRoute(c).cloudAllowed())
        speechPref(speechJson(2, false)); assertFalse(SpeakerFlows.liveRoute(c).cloudAllowed())
        speechPref("not json"); assertFalse("unreadable", SpeakerFlows.liveRoute(c).cloudAllowed())
        speechPref(speechJson(3, true)); assertFalse("newer version", SpeakerFlows.liveRoute(c).cloudAllowed())
    }

    /** Runs a cloud step and a phone step through [SpeakerFlows.liveRoute] and returns the skip reason of each ("ran" when it was asked). */
    private fun liveReasons(cloudStep: SpeakerRouteStep, phoneStep: SpeakerRouteStep): List<String> {
        val audio = MeetingAudio(60_000) { }
        val r = kotlinx.coroutines.runBlocking { SpeakerFlowExecutor().execute(SpeakerFlows.liveRoute(c), listOf(cloudStep, phoneStep), audio, null) }
        return r.trace.map { if (it.outcome == SpeakerStepRow.SKIPPED) it.failure!! else "ran" }
    }

    private fun engine(network: EngineNetwork) = object : SpeakerEngine {
        override val caps = SpeakerCaps(network, null, null, allInOne = network != EngineNetwork.NONE)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome =
            SpeakerOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "x")
    }

    private fun installPack() {
        val dir = SpeakerPack.dir(c); dir.mkdirs()
        SpeakerPack.FILES.forEach { f -> java.io.RandomAccessFile(java.io.File(dir, f.name), "rw").use { it.setLength(f.bytes) } }
    }

    @Test fun `every stored switch is seen through the live route with its own skip reason`() {
        seed(eleven())
        speechPref(null)
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe(), phoneSpeakerStep())))
        fun steps(): Pair<SpeakerRouteStep, SpeakerRouteStep> {
            val rs = SpeakerRouteStep(scribe(), "ElevenLabs", "scribe_v2", engine(EngineNetwork.CLOUD), "https://api.elevenlabs.io/v1")
            return rs to SpeakerRouteStep(phoneSpeakerStep(), "This phone", SPEAKER_PACK_MODEL_ID, engine(EngineNetwork.NONE))
        }
        fun reasons() = steps().let { liveReasons(it.first, it.second) }
        // Nothing wrong: the cloud step runs; the phone step is skipped only because there is no pack.
        assertEquals(listOf("ran", "no_pack"), reasons())
        installPack()
        assertEquals("the pack is seen once it is there", listOf("ran", "ran"), reasons())
        speechPref(speechJson(2, false))
        assertEquals(listOf("cloud_off", "ran"), reasons())
        speechPref(speechJson(2, true))
        PhoneOnly.set(c, true)
        assertEquals(listOf("phone_only", "ran"), reasons())
        PhoneOnly.set(c, false)
        SpeakerFlows.hold(c, "el")
        assertEquals("held", listOf("changed", "ran"), reasons())
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe().copy(enabled = false), phoneSpeakerStep())))
        assertEquals("off", listOf("changed", "ran"), reasons())
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(phoneSpeakerStep())))
        assertEquals("deleted", listOf("changed", "ran"), reasons())
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe(), phoneSpeakerStep())))
        seed(eleven(host = "api.elsewhere.example"))
        assertEquals("address changed", listOf("changed", "ran"), reasons())
    }

    @Test fun `a stored step that now names another connection is no longer active`() {
        seed(eleven(), eleven("el2", "Other"))
        SpeakerFlows.save(c, SpeakerFlow(1, listOf(scribe())))
        val rs = SpeakerRouteStep(scribe().copy(target = "el2"), "Other", "scribe_v2", engine(EngineNetwork.CLOUD), "https://api.elevenlabs.io/v1")
        assertFalse(SpeakerFlows.stillActive(c, rs))
    }
}
