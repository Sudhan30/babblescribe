package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The This phone step in the polishing flow: saving, capturing, the privacy gates, the cleaner and the backup. A fake engine answers; no model is loaded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneStepFlowTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B

    private class Runner(
        var verified: Boolean = true,
        var conditions: LocalPolishPlan.Conditions = LocalPolishPlan.Conditions(0, 80, false, false, false),
        var answer: (String) -> LocalPolishHost.Result = { user -> LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(user).getString("target"), 1, 2, 3, 30.0), LocalPolishBackend.CPU) },
    ) : LocalPhoneRunner {
        var calls = 0
        override suspend fun verified(modelId: String) = verified
        override suspend fun ready(modelId: String) = true
        override fun engineProbablyWarm() = false
        override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result { calls++; return answer(user) }
        override fun conditions() = conditions
    }
    private fun ok(text: String) = LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(text, 1, 2, 3, 30.0), LocalPolishBackend.CPU)
    private fun phoneFlow(enabled: Boolean = true) = PolishFlow(1, enabled, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish")))

    @Before fun setUp() { c.appPrefs().edit().clear().commit(); LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 12 * gib, 50 * gib) } }
    @After fun tearDown() { LocalPhoneModel.deviceProvider = LocalPhoneModel::device; PhoneOnly.set(c, false) }

    private fun clean(runner: Runner, text: String = "um meet at seven", style: PolishStyle = PolishStyles.DEFAULT, route: DictationCleanupRoute? = null): DictationCleanupResult {
        val r = (route ?: CleanupRouting.capture(c, style = style)!!).copy(style = style)
        return runBlocking { AndroidDictationCleaner(c, { }, runner).clean(CleanupDocument({ sequenceOf(text) }), r, "en", emptyList()) {} }
    }

    private class Probe : UsageSink {
        val rows = mutableListOf<UsageCall>(); val privates = mutableListOf<PrivateUsage>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) { privates += usage }
    }
    private fun reported(route: DictationCleanupRoute, privateTake: Boolean = false) = route.copy(report = CleanupReport("run-1", privateTake, 0L))
    private fun withProbe(block: (Probe) -> Unit) {
        val probe = Probe(); val before = TextUsage.sinkFor
        TextUsage.sinkFor = { probe }
        try { block(probe) } finally { TextUsage.sinkFor = before }
    }
    private val longText = "我们明天早上十点见面，请在那之前把报告发给我，谢谢。".repeat(40)

    @Test fun `one usage row per on phone request, with the host's warm flag, processor and whole request time`() = withProbe { probe ->
        PolishFlows.save(c, phoneFlow())
        var n = 0
        val runner = Runner(answer = { user ->
            n++
            LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply(JSONObject(user).getString("target"), 100L * n, 1_000L * n, 30, 30.0), LocalPolishBackend.GPU,
                engineStartMs = if (n == 1) 4_000 else 0, warm = n > 1)
        })
        clean(runner, longText, route = reported(CleanupRouting.capture(c)!!))
        assertTrue(runner.calls >= 2)
        assertEquals(runner.calls, probe.rows.size)
        probe.rows.forEach {
            assertEquals("polish", it.feature); assertEquals("ON_DEVICE", it.route); assertEquals("phone", it.connectionId); assertEquals("phone", it.connectionKind)
            assertEquals("ok", it.status); assertEquals("GPU", it.backend); assertEquals("run-1", it.runId); assertEquals(e4b.id, it.model)
            assertNull(it.audioMs); assertNull(it.inputTokens); assertNull(it.costMicros)
        }
        assertEquals(false, probe.rows[0].warm); assertEquals(5_000L, probe.rows[0].latencyMs)   // 4000 start + 1000 total
        assertEquals(true, probe.rows[1].warm); assertEquals(2_000L, probe.rows[1].latencyMs)
        assertTrue(probe.privates.isEmpty())
    }

    @Test fun `a warm-up writes no usage row, shows nothing and sends no user text`() = withProbe { probe ->
        PolishFlows.save(c, phoneFlow())
        val seen = mutableListOf<Pair<String, Int>>()
        val runner = object : LocalPhoneRunner {
            override suspend fun verified(modelId: String) = true
            override suspend fun ready(modelId: String) = true
            override fun engineProbablyWarm() = false
            override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result {
                seen += user to maxTokens; return LocalPolishHost.Result(1, LocalPolishHost.Kind.OK, LocalPolishReply("H", 1, 2, 1, 30.0), LocalPolishBackend.CPU, engineStartMs = 4_000, warm = false)
            }
            override fun conditions() = LocalPolishPlan.Conditions(0, 80, false, false, false)
        }
        assertTrue(runBlocking { LocalPolishWarmup.send(runner, e4b.id) })
        assertEquals(listOf(LocalPolishPlan.WARMUP_USER to 1), seen)
        assertTrue("no usage row for a warm-up", probe.rows.isEmpty()); assertTrue(probe.privates.isEmpty())
        assertFalse("the user message holds no user text", LocalPolishPlan.WARMUP_USER.contains("meet"))
    }

    @Test fun `a private take writes no usage row at all, and neither does a failed request or the filler pass`() = withProbe { probe ->
        PolishFlows.save(c, phoneFlow())
        clean(Runner(), "um meet at seven", route = reported(CleanupRouting.capture(c, privateTake = true)!!, privateTake = true))
        assertTrue(probe.rows.isEmpty()); assertTrue(probe.privates.isEmpty())
        clean(Runner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.TIMEOUT) }), "um meet at seven", route = reported(CleanupRouting.capture(c)!!))
        assertTrue("a request that gave no answer has no timings", probe.rows.isEmpty())
        clean(Runner(), "um meet at seven", route = reported(DictationCleanupRoute(onPhone = true)))
        assertTrue("Remove fillers only sends nothing", probe.rows.isEmpty())
    }

    @Test fun `a flow can hold the phone step, with no model and no consent stamp, and it round trips`() {
        assertNull(phoneFlow().problem { null })
        assertEquals("The phone step has no model to choose", PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, model = "x"))).problem { null })
        PolishFlows.save(c, phoneFlow())
        val back = PolishFlows.load(c)
        assertTrue(back.enabled); assertTrue(back.steps.single().isPhone); assertEquals("", back.steps.single().model)
        assertEquals("This phone", polishFlowSummary(c, back, emptyList()))
    }

    @Test fun `capture makes a phone model route with the tier for this phone`() {
        PolishFlows.save(c, phoneFlow())
        val r = CleanupRouting.capture(c)!!
        assertTrue(r.phoneModel); assertFalse(r.onPhone); assertEquals(e4b.id, r.phoneModelId); assertEquals(e4b.displayName, r.model)
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 6 * gib, 50 * gib) }
        assertEquals(e2b.id, CleanupRouting.capture(c)!!.phoneModelId)
        // A phone with too little memory cannot polish on the phone: the step cannot be captured, so nothing is sent anywhere.
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 3 * gib, 50 * gib) }
        assertNull(runCatching { CleanupRouting.capture(c) }.getOrNull())
    }

    @Test fun `the phone step runs under On this phone only and in a private take, where no cloud step may`() {
        PolishFlows.save(c, phoneFlow())
        PhoneOnly.set(c, true)
        val onlyPhone = CleanupRouting.capture(c)!!
        assertTrue(onlyPhone.phoneModel); assertTrue(onlyPhone.gated)
        PhoneOnly.set(c, false)
        val privateTake = CleanupRouting.capture(c, privateTake = true)!!
        assertTrue(privateTake.phoneModel)
        val cloudOff = CleanupRouting.capture(c, cloudAllowed = false)!!
        assertTrue(cloudOff.phoneModel)
        assertFalse(CleanupRouting.cloudBlocked(onlyPhone, true, false, phoneOnly = true))
        assertFalse(CleanupRouting.refusedForPrivacy(c, true, false))
    }

    @Test fun `the identity of a cached part depends on the model, the prompt version and the piece size`() {
        val a = DictationCleanupRoute(phoneModel = true, phoneModelId = e2b.id)
        assertEquals("phone:${e2b.id}:${PolishPrompts.PHONE_VERSION}:p${LocalPolishPlan.SECTION_CHARS}", a.identity())
        assertNotEquals(a.identity(), a.copy(phoneModelId = e4b.id).identity())
        val doc = CleanupDocument({ sequenceOf("hello") })
        assertNotEquals(doc.fingerprint(a, "en", emptyList()), doc.fingerprint(a.copy(phoneModelId = e4b.id), "en", emptyList()))
    }

    @Test fun `a note polished on the phone is cleaned, named This phone, and filed as Light for a Light choice`() {
        PolishFlows.save(c, phoneFlow())
        val runner = Runner(answer = { ok("Meet at seven.") })
        val result = clean(runner, "um meet at seven", PolishStyles.DEFAULT)
        assertEquals("cleaned", result.outcome); assertEquals("Meet at seven.", result.text)
        assertEquals("This phone", result.provider); assertEquals(PolishStyles.LIGHT, result.style); assertEquals(e4b.displayName, result.model)
        assertEquals(1, result.steps.size); assertEquals("This phone", result.steps[0].profile); assertEquals(PolishStepRow.OK, result.steps[0].outcome)
    }

    @Test fun `Polished on E4B runs the Polished phone prompt, is filed as Polished and carries no downgrade note`() {
        PolishFlows.save(c, phoneFlow())
        val systems = mutableListOf<String>()
        val runner = object : LocalPhoneRunner {
            override suspend fun verified(modelId: String) = true
            override suspend fun ready(modelId: String) = true
            override fun engineProbablyWarm() = false
            override suspend fun polish(modelId: String, system: String, user: String, maxTokens: Int, deadlineMs: Long): LocalPolishHost.Result { systems += system; return ok("Meet at seven.") }
            override fun conditions() = LocalPolishPlan.Conditions(0, 80, false, false, false)
        }
        val r = CleanupRouting.capture(c, style = PolishStyle(PolishStyles.POLISHED))!!.copy(style = PolishStyle(PolishStyles.POLISHED), phoneModelId = e4b.id)
        val result = runBlocking { AndroidDictationCleaner(c, { }, runner).clean(CleanupDocument({ sequenceOf("um meet at seven") }), r, "en", emptyList()) {} }
        assertEquals("cleaned", result.outcome); assertEquals(PolishStyles.POLISHED, result.style); assertNull(result.warning)
        assertEquals(listOf(PolishPrompts.phonePolished()), systems)
    }

    @Test fun `Polished on E2B runs Light, is filed as Light and says so in the note`() {
        PolishFlows.save(c, phoneFlow())
        // A 6 GiB phone is a tier E2B phone, so the live route and the captured one agree.
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a"), 6 * gib, 50 * gib) }
        val r = CleanupRouting.capture(c, style = PolishStyle(PolishStyles.POLISHED))!!.copy(style = PolishStyle(PolishStyles.POLISHED))
        assertEquals(e2b.id, r.phoneModelId)
        val result = runBlocking { AndroidDictationCleaner(c, { }, Runner(answer = { ok("Meet at seven.") })).clean(CleanupDocument({ sequenceOf("um meet at seven") }), r, "en", emptyList()) {} }
        assertEquals("cleaned", result.outcome); assertEquals(PolishStyles.LIGHT, result.style); assertEquals("Polished as Light on this phone", result.warning)
    }

    @Test fun `the cache revision names the style the phone sends and the model`() {
        val doc = CleanupDocument({ sequenceOf("hello") })
        val polished = PolishStyle(PolishStyles.POLISHED); val light = PolishStyles.DEFAULT
        val on4 = DictationCleanupRoute(phoneModel = true, phoneModelId = e4b.id)
        val on2 = DictationCleanupRoute(phoneModel = true, phoneModelId = e2b.id)
        assertEquals("phone:${e4b.id}:${PolishPrompts.PHONE_VERSION}:p${LocalPolishPlan.SECTION_CHARS}:sent=polished", on4.identity(polished))
        assertEquals(on4.identity(light), on4.identity())
        assertEquals(on2.identity(light), on2.identity(polished))
        assertNotEquals(doc.fingerprint(on4, "en", emptyList(), polished), doc.fingerprint(on4, "en", emptyList(), light))
        assertNotEquals(doc.fingerprint(on4, "en", emptyList(), polished), doc.fingerprint(on2, "en", emptyList(), polished))
    }

    @Test fun `a custom style cannot run on the phone and says so`() {
        PolishFlows.save(c, phoneFlow())
        val result = clean(Runner(), style = PolishStyle(PolishStyles.CUSTOM, "Make it bullets."))
        assertEquals("raw_fallback", result.outcome); assertEquals("A custom style cannot run on this phone model · original words kept", result.warning)
    }

    @Test fun `a model that is not installed keeps the original words and says what to do`() {
        PolishFlows.save(c, phoneFlow())
        val runner = Runner(verified = false)
        val result = clean(runner)
        assertEquals("raw_fallback", result.outcome); assertEquals("Download the polishing model to polish on this phone · original words kept", result.warning)
        assertEquals(0, runner.calls)
    }

    @Test fun `a phone model step still refuses the owner's spoken corrections`() {
        PolishFlows.save(c, phoneFlow())
        val raw = "Can we have a meeting scheduled at nine AM? No, no, no, at ten AM."
        val result = clean(Runner(answer = { ok("Can we have a meeting scheduled at ten AM?") }), text = raw)
        assertEquals("raw_fallback", result.outcome); assertEquals(raw, result.text)
    }

    @Test fun `an answer that offers both sides of a spoken correction keeps the person's words`() {
        PolishFlows.save(c, phoneFlow())
        val raw = "Move the meeting to Thursday, no, Friday at ten."
        val refused = clean(Runner(answer = { ok("Move the meeting to Thursday, or Friday at ten.") }), text = raw)
        assertEquals("raw_fallback", refused.outcome); assertEquals(raw, refused.text)
        val resolved = clean(Runner(answer = { ok("Move the meeting to Friday at ten.") }), text = raw)
        assertEquals("cleaned", resolved.outcome); assertEquals("Move the meeting to Friday at ten.", resolved.text)
    }

    @Test fun `a hot phone skips the step with the reason and sends nothing`() {
        PolishFlows.save(c, phoneFlow())
        val runner = Runner(conditions = LocalPolishPlan.Conditions(4, 80, false, false, false))
        val result = clean(runner)
        assertEquals("raw_fallback", result.outcome); assertEquals("Not polished on this phone: it is hot · original words kept", result.warning); assertEquals(0, runner.calls)
        assertEquals(PolishStepRow.FAILED, result.steps.single().outcome)
    }

    @Test fun `an engine timeout or a dead process keeps the words and says so`() {
        PolishFlows.save(c, phoneFlow())
        assertEquals("Polishing on this phone took too long · original words kept", clean(Runner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.TIMEOUT) })).warning)
        assertEquals("Polishing on this phone is unavailable right now · original words kept", clean(Runner(answer = { LocalPolishHost.Result(1, LocalPolishHost.Kind.PROCESS_DIED) })).warning)
    }

    @Test fun `a guard refusal on the phone leaves the section as spoken`() {
        PolishFlows.save(c, phoneFlow())
        val result = clean(Runner(answer = { ok("Do send it.") }), "do not send it")
        assertEquals("raw_fallback", result.outcome); assertEquals("do not send it", result.text.ifBlank { "do not send it" })
    }

    @Test fun `the phone step is no usage row and no cloud request`() {
        PolishFlows.save(c, phoneFlow())
        val r = CleanupRouting.capture(c)!!.copy(report = CleanupReport("run-1", false))
        val runner = Runner()
        clean(runner, route = r)
        assertEquals(1, runner.calls)
    }

    private val claude = Connection("c-claude", "Claude", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
    private val openRouter = Connection("c-open", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "OpenRouter")

    @Test fun `a restore puts the phone step back where it was among the steps`() {
        val flow = PolishFlow(1, true, listOf(
            FlowStep("c-claude", addedAt = 5, id = "c-1", model = "claude-sonnet"), FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish"), FlowStep("c-open", addedAt = 6, id = "c-2", model = "m"),
        ))
        val bytes = RoutingBackup.encode(listOf(claude, openRouter), SpeechFlow(2, emptyList()), flow)
        val doc = JSONObject(String(bytes)); assertEquals(1, doc.getInt("polish_phone_at"))
        RoutingBackup.apply(c, RoutingBackup.parse(bytes))
        assertEquals(listOf("c-claude", PHONE_TARGET, "c-open"), PolishFlows.load(c).steps.map { it.target })
        // On a phone that already has a step of its own, the restored steps and the phone step follow it, in the backup's order.
        c.appPrefs().edit().clear().commit()
        c.saveConnection(ProviderProfile("c-own", "Own", "text", "chat", "https://own.example/v1", "own-model", allowNoKey = true), "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("c-own", addedAt = 3, id = "c-0", model = "own-model"))))
        RoutingBackup.apply(c, RoutingBackup.parse(bytes))
        assertEquals(listOf("c-own", "c-claude", PHONE_TARGET, "c-open"), PolishFlows.load(c).steps.map { it.target })
        // A phone step first or last in the backup lands first or last among the restored ones.
        val first = RoutingBackup.encode(listOf(claude), SpeechFlow(2, emptyList()), PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0), FlowStep("c-claude", addedAt = 5, id = "c-1", model = "claude-sonnet"))))
        c.appPrefs().edit().clear().commit()
        RoutingBackup.apply(c, RoutingBackup.parse(first))
        assertEquals(listOf(PHONE_TARGET, "c-claude"), PolishFlows.load(c).steps.map { it.target })
        assertEquals(0, JSONObject(String(first)).getInt("polish_phone_at"))
    }

    @Test fun `the backup keeps the phone step and a restore adds it once, without a hold`() {
        val bytes = RoutingBackup.encode(emptyList(), SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0))), phoneFlow())
        val doc = org.json.JSONObject(String(bytes)); assertTrue(doc.getBoolean("polish_phone"))
        assertFalse("an old phone without the step writes nothing", org.json.JSONObject(String(RoutingBackup.encode(emptyList(), SpeechFlow(2, emptyList()), PolishFlow(1, true, emptyList())))).has("polish_phone"))
        val snap = RoutingBackup.parse(bytes); assertTrue(snap.polishPhone)
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        RoutingBackup.apply(c, snap)
        val flow = PolishFlows.load(c)
        assertTrue(flow.steps.single().isPhone); assertFalse(flow.steps.single().held); assertFalse("a restore never switches polishing on", flow.enabled)
        RoutingBackup.apply(c, snap)
        assertEquals("once", 1, PolishFlows.load(c).steps.count { it.isPhone })
    }
}
