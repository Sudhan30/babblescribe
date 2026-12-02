package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Scripted speaker engine: [script] gets the zero based call number. Records every call. */
private class FakeSpeaker(
    network: EngineNetwork = EngineNetwork.CLOUD, maxSeconds: Int? = null,
    private val script: suspend (Int) -> SpeakerOutcome = { SpeakerOutcome.Words(listOf(TimedWord("hi", 0, 500, "A")), null, null) },
) : SpeakerEngine {
    override val caps = SpeakerCaps(network, maxSeconds, null, allInOne = network != EngineNetwork.NONE)
    var calls = 0
    val seen = mutableListOf<Int?>()
    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome { seen += speakers; return script(calls++) }
}

private fun turns() = SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 1000)), 1)
private fun fail(kind: FailureKind, retryAfterMs: Long? = null, delivery: Delivery = Delivery.NOT_SENT, note: String = "note $kind") =
    SpeakerOutcome.Failed(kind, delivery, note, retryAfterMs)

/** The ADR-011 section 2 executor: the ADR-002 failure table per kind, the filters, and the order of the steps. Fixture audio only. */
class SpeakerFlowExecutorTest {
    private val audio = MeetingAudio(60_000) { }
    private fun cloud(name: String, e: SpeakerEngine, enabled: Boolean = true, held: Boolean = false) =
        SpeakerRouteStep(FlowStep(name, enabled, addedAt = 1, held = held, model = "m-$name"), name, "m-$name", e)
    private fun phone(e: SpeakerEngine, enabled: Boolean = true) =
        SpeakerRouteStep(FlowStep(PHONE_TARGET, enabled, addedAt = 0, model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, e)
    private fun route(cloudAllowed: Boolean = true, pack: Boolean = true, phoneOnly: Boolean = false) = SpeakerRoute({ cloudAllowed }, { pack }, { phoneOnly }, { true })
    private fun exec(steps: List<SpeakerRouteStep>, route: SpeakerRoute = route(), waits: MutableList<Long> = mutableListOf(), speakers: Int? = null) =
        runBlocking { SpeakerFlowExecutor({ waits += it }).execute(route, steps, audio, speakers) }

    @Test fun `the first step that answers wins and later steps are never asked`() {
        val a = FakeSpeaker(); val b = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("a", a), phone(b)), speakers = 3)
        assertTrue(r.outcome is SpeakerOutcome.Words)
        assertEquals("a", r.producer?.name)
        assertEquals(1, a.calls); assertEquals(0, b.calls)
        assertEquals("the people count reaches the engine", listOf<Int?>(3), a.seen)
    }

    @Test fun `every failure kind except empty and cancelled moves on to the next step exactly once`() {
        FailureKind.entries.filter { it != FailureKind.EMPTY && it != FailureKind.CANCELLED }.forEach { kind ->
            val a = FakeSpeaker { fail(kind, retryAfterMs = 100) }; val b = FakeSpeaker(EngineNetwork.NONE) { turns() }
            // a later step exists, so even a short Retry After must neither wait nor repeat a
            val waits = mutableListOf<Long>()
            val r = exec(listOf(cloud("a", a), phone(b)), waits = waits)
            assertTrue("$kind", r.outcome is SpeakerOutcome.Turns)
            assertEquals("$kind", 1, a.calls); assertEquals("$kind", 1, b.calls); assertTrue("$kind", waits.isEmpty())
            assertEquals("$kind", listOf(SpeakerStepRow.FAILED, SpeakerStepRow.OK), r.trace.map { it.outcome })
            assertEquals("$kind", kind.name, r.trace[0].failure)
        }
    }

    @Test fun `empty and cancelled stop the walk`() {
        listOf(FailureKind.EMPTY, FailureKind.CANCELLED).forEach { kind ->
            val a = FakeSpeaker { fail(kind) }; val b = FakeSpeaker(EngineNetwork.NONE) { turns() }
            val r = exec(listOf(cloud("a", a), phone(b)))
            assertEquals("$kind", kind, (r.outcome as SpeakerOutcome.Failed).kind)
            assertEquals("$kind", 0, b.calls)
        }
    }

    @Test fun `a short rate limit waits once, only on the last eligible step`() {
        val waits = mutableListOf<Long>()
        val a = FakeSpeaker { if (it == 0) fail(FailureKind.RATE_LIMITED, 1000) else turns() }
        assertTrue(exec(listOf(cloud("a", a)), waits = waits).outcome is SpeakerOutcome.Turns)
        assertEquals(listOf(1000L), waits); assertEquals(2, a.calls)
        // A long wait is not waited for, and a disabled later step does not count as eligible.
        val long = FakeSpeaker { fail(FailureKind.RATE_LIMITED, 60_000) }
        val w2 = mutableListOf<Long>()
        exec(listOf(cloud("a", long), phone(FakeSpeaker(EngineNetwork.NONE), enabled = false)), waits = w2)
        assertTrue(w2.isEmpty()); assertEquals(1, long.calls)
        // The wait is taken once: a second rate limit moves on instead of waiting again.
        val twice = FakeSpeaker { fail(FailureKind.RATE_LIMITED, 500) }
        val w3 = mutableListOf<Long>()
        exec(listOf(cloud("a", twice)), waits = w3)
        assertEquals(listOf(500L), w3); assertEquals(2, twice.calls)
    }

    @Test fun `a step that may have been billed taints the last failure and is never asked again`() {
        val a = FakeSpeaker { fail(FailureKind.DEADLINE_OR_BAD_RESPONSE, delivery = Delivery.MAYBE_PROCESSED) }
        val b = FakeSpeaker(EngineNetwork.NONE) { fail(FailureKind.BAD_REQUEST) }
        val r = exec(listOf(cloud("a", a), phone(b)))
        val failed = r.outcome as SpeakerOutcome.Failed
        assertEquals(Delivery.MAYBE_PROCESSED, failed.delivery)
        assertTrue(r.maybeCharged)
        assertEquals(1, a.calls)
        assertTrue("the trace says which step may have been charged", r.trace[0].maybePaid && !r.trace[1].maybePaid)
        // A maybe billed step that is followed by a success reports the success; the trace still says it.
        val ok = exec(listOf(cloud("a", FakeSpeaker { fail(FailureKind.SERVER_ERROR, delivery = Delivery.MAYBE_PROCESSED) }), phone(FakeSpeaker(EngineNetwork.NONE) { turns() })))
        assertTrue(ok.outcome is SpeakerOutcome.Turns); assertTrue(ok.maybeCharged)
    }

    @Test fun `the failure that needs the user wins, and several failures name the step`() {
        val a = FakeSpeaker { fail(FailureKind.OFFLINE, note = "offline") }; val b = FakeSpeaker { fail(FailureKind.KEY_REJECTED, note = "key") }
        val failed = exec(listOf(cloud("A", a), cloud("B", b))).outcome as SpeakerOutcome.Failed
        assertEquals(FailureKind.KEY_REJECTED, failed.kind); assertEquals("B: key", failed.note)
        val single = exec(listOf(cloud("A", FakeSpeaker { fail(FailureKind.OFFLINE, note = "offline") }))).outcome as SpeakerOutcome.Failed
        assertEquals("offline", single.note)
    }

    @Test fun `cloud steps are filtered out under Phone and my server only`() {
        val cloudEngine = FakeSpeaker(EngineNetwork.CLOUD); val phoneEngine = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("el", cloudEngine), phone(phoneEngine)), route(cloudAllowed = false))
        assertEquals("the cloud engine never sees the meeting", 0, cloudEngine.calls)
        assertTrue(r.outcome is SpeakerOutcome.Turns)
        assertEquals("cloud_off", r.trace[0].failure); assertEquals(SpeakerStepRow.SKIPPED, r.trace[0].outcome)
    }

    @Test fun `a step at a private address and this phone stay eligible under Phone and my server only`() {
        val mine = FakeSpeaker(EngineNetwork.PRIVATE) { turns() }
        val r = exec(listOf(cloud("mine", mine)), route(cloudAllowed = false))
        assertTrue(r.outcome is SpeakerOutcome.Turns); assertEquals(1, mine.calls)
    }

    @Test fun `On this phone only skips every step that is not this phone`() {
        val net = FakeSpeaker(EngineNetwork.PRIVATE); val cl = FakeSpeaker(EngineNetwork.CLOUD); val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("n", net), cloud("c", cl), phone(p)), route(phoneOnly = true))
        assertEquals(0, net.calls); assertEquals(0, cl.calls); assertEquals(1, p.calls)
        assertEquals(listOf("phone_only", "phone_only", null), r.trace.map { it.failure })
    }

    @Test fun `the phone step runs only when the pack is downloaded`() {
        val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val without = exec(listOf(phone(p)), route(pack = false))
        assertEquals(0, p.calls)
        val failed = without.outcome as SpeakerOutcome.Failed
        assertEquals(FailureKind.BAD_REQUEST, failed.kind); assertEquals(Delivery.NOT_SENT, failed.delivery)
        assertTrue(failed.note.contains("speaker pack"))
        assertEquals("no_pack", without.trace.single().failure)
        assertTrue(exec(listOf(phone(p)), route(pack = true)).outcome is SpeakerOutcome.Turns)
        assertEquals(1, p.calls)
    }

    @Test fun `the phone steps in as the last resort when a cloud step fails and the pack is there`() {
        val flow = withSpeakerLastResort(SpeakerFlow(1, listOf(FlowStep("el", addedAt = 1, model = "scribe_v2"))), packReady = true)
        assertEquals(listOf("el", PHONE_TARGET), flow.steps.map { it.target })
        val cl = FakeSpeaker { fail(FailureKind.SERVER_ERROR) }; val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val steps = listOf(cloud("el", cl), phone(p))
        assertEquals("This phone", exec(steps).producer?.name)
    }

    @Test fun `a meeting longer than a step can take skips that step, and a held or switched off step is never asked`() {
        val short = FakeSpeaker(maxSeconds = 30); val off = FakeSpeaker(); val held = FakeSpeaker(); val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("short", short), cloud("off", off, enabled = false), cloud("held", held, held = true), phone(p)))
        assertEquals(0, short.calls + off.calls + held.calls)
        assertEquals(listOf("too_long", "disabled", "disabled", null), r.trace.map { it.failure })
        val allSkipped = exec(listOf(cloud("short", FakeSpeaker(maxSeconds = 30)))).outcome as SpeakerOutcome.Failed
        assertEquals(FailureKind.BAD_REQUEST, allSkipped.kind); assertEquals(Delivery.NOT_SENT, allSkipped.delivery)
    }

    @Test fun `an engine that throws is a failed step and the next step still runs`() {
        val boom = FakeSpeaker { throw IllegalStateException("secret detail") }; val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("a", boom), phone(p)))
        assertTrue(r.outcome is SpeakerOutcome.Turns)
        assertTrue("the failure may have been billed: the meeting reached the network", r.trace[0].maybePaid)
        assertFalse("no exception text in the trace", r.trace.joinToString { "${it.step}${it.failure}" }.contains("secret"))
        val phoneBoom = exec(listOf(phone(FakeSpeaker(EngineNetwork.NONE) { throw IllegalStateException("x") }))).outcome as SpeakerOutcome.Failed
        assertEquals(Delivery.NOT_SENT, phoneBoom.delivery)
    }

    @Test fun `cancelling the walk is not swallowed`() {
        val a = FakeSpeaker { throw CancellationException("cancelled") }; val p = FakeSpeaker(EngineNetwork.NONE) { turns() }
        assertThrows(CancellationException::class.java) { exec(listOf(cloud("a", a), phone(p))) }
        assertEquals(0, p.calls)
    }

    // Rules are read live (audit M1) and a maybe billed step is never resent (audit L1)

    private fun cloudStillSkipped(flip: (flag: Flags) -> Unit, reason: String) {
        val flags = Flags()
        val route = SpeakerRoute({ flags.cloud }, { flags.pack }, { flags.phoneOnly }, { flags.active })
        val first = FakeSpeaker(EngineNetwork.NONE) { flip(flags); fail(FailureKind.SERVER_ERROR) }
        val second = FakeSpeaker(EngineNetwork.CLOUD) { turns() }
        val r = exec(listOf(phone(first), cloud("el", second)), route)
        assertEquals(reason, 0, second.calls)
        assertEquals(reason, reason, r.trace[1].failure)
    }

    private class Flags { var cloud = true; var pack = true; var phoneOnly = false; var active = true }

    @Test fun `turning on Phone and my server only during the first step skips the cloud step`() = cloudStillSkipped({ it.cloud = false }, "cloud_off")

    @Test fun `turning on On this phone only during the first step skips the cloud step`() = cloudStillSkipped({ it.phoneOnly = true }, "phone_only")

    @Test fun `holding, switching off or deleting the step during the first step skips it`() = cloudStillSkipped({ it.active = false }, "changed")

    @Test fun `the pack going away during a pass skips the phone step behind a failed one`() {
        val flags = Flags()
        val route = SpeakerRoute({ true }, { flags.pack }, { false }, { true })
        val first = FakeSpeaker { flags.pack = false; fail(FailureKind.SERVER_ERROR) }
        val phoneEngine = FakeSpeaker(EngineNetwork.NONE) { turns() }
        val r = exec(listOf(cloud("el", first), phone(phoneEngine)), route)
        assertEquals(0, phoneEngine.calls); assertEquals("no_pack", r.trace[1].failure)
    }

    @Test fun `the Retry After resend reads the rules again`() {
        val flags = Flags()
        val route = SpeakerRoute({ flags.cloud }, { true }, { false }, { true })
        val a = FakeSpeaker { fail(FailureKind.RATE_LIMITED, 500) }
        val waits = mutableListOf<Long>()
        val r = runBlocking { SpeakerFlowExecutor({ waits += it; flags.cloud = false }).execute(route, listOf(cloud("a", a)), audio, null) }
        assertEquals(listOf(500L), waits)
        assertEquals("the meeting is not sent again after the switch", 1, a.calls)
        assertTrue(r.outcome is SpeakerOutcome.Failed)
    }

    @Test fun `a rate limit that may have been billed is never resent`() {
        val a = FakeSpeaker { fail(FailureKind.RATE_LIMITED, 500, delivery = Delivery.MAYBE_PROCESSED) }
        val waits = mutableListOf<Long>()
        val r = exec(listOf(cloud("a", a)), waits = waits)
        assertEquals(1, a.calls); assertTrue(waits.isEmpty())
        assertEquals(Delivery.MAYBE_PROCESSED, (r.outcome as SpeakerOutcome.Failed).delivery)
    }

    @Test fun `a cloud step is recorded as maybe billed right before it is handed the meeting, and a phone step is not`() {
        val order = mutableListOf<String>()
        val a = FakeSpeaker { order += "label"; fail(FailureKind.SERVER_ERROR) }; val b = FakeSpeaker(EngineNetwork.NONE) { order += "phone"; turns() }
        runBlocking { SpeakerFlowExecutor({ }).execute(route(), listOf(cloud("a", a), phone(b)), audio, null) { order += "billed" } }
        assertEquals(listOf("billed", "label", "phone"), order)
    }

    @Test fun `when the billed record cannot be written the meeting is not sent`() {
        val a = FakeSpeaker()
        try {
            runBlocking { SpeakerFlowExecutor({ }).execute(route(), listOf(cloud("a", a)), audio, null) { throw IllegalStateException("Could not save the meeting") } }
            fail("the pass must stop")
        } catch (_: IllegalStateException) {}
        assertEquals("nothing was sent", 0, a.calls)
    }
}
