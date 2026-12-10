package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The refusing step and the failure it answers (design language-toggle section 4): how the executor ranks it, what each surface says, and what it never writes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoLanguageModelTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val pcm = ByteArray(32000) { if (it % 2 == 0) 0 else 8 }
    private val req get() = SpeechRequest(pcm, setOf("ta"), emptyList())

    @Before fun setUp() { PhoneOnly.install(MemoryPrefs()) }
    @After fun tearDown() { PhoneOnly.reset() }

    private fun refusing(id: String = "p") = SpeechFlows.refusingStep(FlowStep(PHONE_TARGET, addedAt = 0, id = id))
    private fun other(name: String, engine: SpeechEngine, skipInPrivate: Boolean = false, network: EngineNetwork = EngineNetwork.CLOUD) =
        RouteStep(FlowStep(name, true, skipInPrivate, null, addedAt = 1), name, "model-$name", engine, usage = UsageIdentity(name, "openai_compatible", RouteType.CLOUD, "OpenAI"))
    private fun route(steps: List<RouteStep>, privateTake: Boolean = false, pairLanguage: String? = "ta") =
        StudioRoute(false, "m", "p", languages = setOf("ta"), steps = steps, run = FlowRun(), privateTake = privateTake, pairLanguage = pairLanguage)
    private fun exec(route: StudioRoute, sink: UsageSink = UsageSink.NONE) =
        runBlocking { FlowExecutor(sink, { null }) {}.execute(route, route.steps, route.run!!, req, 1) }

    private class Sink : UsageSink {
        val rows = mutableListOf<UsageCall>(); val privates = mutableListOf<PrivateUsage>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) { privates += usage }
    }

    @Test fun `the refusing step alone ends the take with the new failure and sends nothing`() {
        val out = exec(route(listOf(refusing()))) as SpeechOutcome.Failed
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery)
    }

    @Test fun `it ranks below every other failure, so another step's message wins`() {
        for (kind in listOf(FailureKind.OFFLINE, FailureKind.SERVER_ERROR, FailureKind.RATE_LIMITED, FailureKind.KEY_REJECTED)) {
            val failing = FakeEngine { failed(kind) }
            val out = exec(route(listOf(refusing(), other("a", failing)))) as SpeechOutcome.Failed
            assertEquals("$kind", kind, out.kind)
            val reversed = exec(route(listOf(other("a", FakeEngine { failed(kind) }), refusing()))) as SpeechOutcome.Failed
            assertEquals("$kind", kind, reversed.kind)
        }
    }

    @Test fun `steps the user added after it still run`() {
        val later = FakeEngine { SpeechOutcome.Text("heard it", null) }
        val out = exec(route(listOf(refusing(), other("later", later))))
        assertEquals("heard it", (out as SpeechOutcome.Text).text); assertEquals(1, later.calls)
    }

    @Test fun `no step ran and a phone step was skipped for its model gives the new failure, ahead of the other notes`() {
        val phone = PhoneEngine(c, ModelFixtures.PARAKEET_110M)
        val own = RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "own", model = ModelFixtures.PARAKEET_110M), "This phone", ModelFixtures.PARAKEET_110M, phone)
        val cloud = FakeEngine { SpeechOutcome.Text("never", null) }
        // The mixed case: a cloud step skipped as private, and the phone step skipped for its model.
        val mixed = route(listOf(other("cloud", cloud, skipInPrivate = true), own), privateTake = true)
        val out = exec(mixed) as SpeechOutcome.Failed
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery); assertEquals(0, cloud.calls)
        // Without a pair language the same step is not skipped for its model, so the generic answer stays what it was.
        val plain = exec(route(listOf(other("cloud", cloud, skipInPrivate = true)), privateTake = true, pairLanguage = null)) as SpeechOutcome.Failed
        assertEquals(FailureKind.BAD_REQUEST, plain.kind)
    }

    @Test fun `the Phone only note does not hide it`() {
        PhoneOnly.install(MemoryPrefs(mapOf(PhoneOnly.KEY to true)))
        val phone = PhoneEngine(c, ModelFixtures.PARAKEET_110M)
        val own = RouteStep(FlowStep(PHONE_TARGET, addedAt = 0, id = "own", model = ModelFixtures.PARAKEET_110M), "This phone", ModelFixtures.PARAKEET_110M, phone)
        val out = exec(route(listOf(other("cloud", FakeEngine { SpeechOutcome.Text("never", null) }), own))) as SpeechOutcome.Failed
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, out.kind)
    }

    @Test fun `a usage sink receives nothing for the refusing step, for a normal or a private take`() {
        val sink = Sink()
        exec(route(listOf(refusing())), sink)
        exec(route(listOf(refusing()), privateTake = true), sink)
        assertTrue(sink.rows.isEmpty()); assertTrue(sink.privates.isEmpty())
        // A step beside it is still counted.
        exec(route(listOf(refusing(), other("a", FakeEngine { failed(FailureKind.OFFLINE) }))), sink)
        assertEquals(1, sink.rows.size); assertEquals("a", sink.rows.single().connectionId)
    }

    @Test fun `the History trace names the failure and the skip in words`() {
        val run = FlowRun()
        val r = route(listOf(refusing())).copy(run = run)
        exec(r)
        assertEquals("NO_LANGUAGE_MODEL", run.trace().single().failure)
        assertTrue(speechStepLine(RuntimeEnvironment.getApplication(), run.trace().single()).contains("no speech model for this language"))
        assertEquals("the model does not cover this language", skipLabel(RuntimeEnvironment.getApplication(), "model_language"))
    }

    @Test fun `the generic sentence is for callers with no language`() {
        assertEquals("No speech model for this language is downloaded.", Problems.speech(FailureKind.NO_LANGUAGE_MODEL))
        assertEquals("No speech model for this language is downloaded.", Problems.speech(FailureKind.NO_LANGUAGE_MODEL, "a provider note"))
    }

    @Test fun `the floating mic calls it a configuration problem and offers Models, never Retry`() {
        val state = StudioState(phase = StudioPhase.ERROR, source = "overlay", sessionId = "s", message = "m", retry = true,
            failure = StudioFailure(FailureKind.NO_LANGUAGE_MODEL, Delivery.NOT_SENT))
        val error = OverlayErrors.classify(state, ErrorFacts(audioKept = true), overlayTestText)
        assertEquals(ErrorClass.CONFIGURATION, error.kind)
        assertEquals(overlayTestText(R.string.overlay_err_no_language_model), error.sentence)
        assertEquals(Routes.MODELS, error.settingsScreen); assertEquals(overlayTestText(R.string.overlay_error_models), error.settingsLabel)
        assertTrue(ErrorAction.SETTINGS in error.actions); assertFalse(ErrorAction.RETRY in error.actions)
        assertFalse(OverlayErrors.retrySafe(state.failure))
    }

    @Test fun `a flow notice calls it unavailable, like a missing model`() {
        val reason = FlowNotice.reasonOf(SpeechOutcome.Failed(FailureKind.NO_LANGUAGE_MODEL, Delivery.NOT_SENT, note = ""))
        assertEquals(FlowNotice.Reason.UNAVAILABLE, reason)
    }

    @Test fun `diagnostics counts the new codes and prints the two pair lines from a closed word set`() {
        val entry = TranscriptEntry(text = "x", speechSteps = listOf(
            SpeechStepRow(1, 1, "This phone", "", SpeechStepRow.FAILED, "NO_LANGUAGE_MODEL", null, 0, 0, false),
            SpeechStepRow(1, 1, "This phone", "m", SpeechStepRow.SKIPPED, "model_language", null, 0, 0, false)))
        assertEquals(listOf("NO_LANGUAGE_MODEL", "model_language"), Diagnostics.take(entry).codes)
        fun input(pair: Pair<Boolean, Boolean>?) = DiagnosticsInput("1.0", 1, 35, "m", "d", emptyList(), false, emptyList(), SetupChecks(true, "no", false), emptyList(), pairModels = pair)
        val withPair = Diagnostics.render(input(true to false))
        assertTrue(withPair.contains("  PAIR_L1_MODEL: yes\n")); assertTrue(withPair.contains("  PAIR_L2_MODEL: no\n"))
        assertEquals(2, Regex("PAIR_L\\d_MODEL: (yes|no)").findAll(withPair).count())
        assertEquals(listOf("  PAIR_L1_MODEL: yes", "  PAIR_L2_MODEL: no"), withPair.lines().filter { it.contains("PAIR_L") })
        assertFalse(Diagnostics.render(input(null)).contains("PAIR_L"))
    }
}
