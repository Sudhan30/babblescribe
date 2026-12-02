package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** The phone speaker step, with a runner that stays in the JVM and the stand in diarizer from [SpeakerFixtures.kt]. Fixture audio only. */
class PhoneSpeakerEngineTest {
    private val pack = File("/models/${SpeakerPack.ARCHIVE}")

    /** Runs the pass the way the speaker process does, on the bytes the engine feeds. [fed] and [requests] record what crossed over. */
    private class InJvm(val backend: FixtureBackend = FixtureBackend()) : SpeakerRunner {
        val requests = mutableListOf<SpeakerProtocol.Request>(); val fed = mutableListOf<Int>()
        override suspend fun run(request: SpeakerProtocol.Request, feed: (java.io.OutputStream) -> Unit): SpeakerRunOutcome {
            requests += request
            val bytes = ByteArrayOutputStream().also(feed).toByteArray(); fed += bytes.size
            val r = SpeakerRun.run(bytes.inputStream(), request.totalMs, request.speakers, backend)
            return SpeakerRunOutcome.Done(r.turns, r.speakers)
        }
    }
    private class Failing(val reason: SpeakerFailure) : SpeakerRunner {
        override suspend fun run(request: SpeakerProtocol.Request, feed: (java.io.OutputStream) -> Unit) = SpeakerRunOutcome.Failed(reason)
    }

    private fun audio(seconds: Int, schedule: (Int) -> Int) = MeetingAudio(seconds * 1000L) { out -> fixturePcm(seconds, schedule).copyTo(out) }
    private fun engine(runner: SpeakerRunner) = PhoneSpeakerEngine({ pack }, runner)
    private fun label(runner: SpeakerRunner, audio: MeetingAudio, speakers: Int? = null) =
        runBlocking { engine(runner).label(audio, speakers, StepDeadline.SINGLE_STEP) }

    @Test fun `two speakers taking turns are two labels that alternate`() {
        val schedule = { t: Int -> (t / 10) % 2 }
        val runner = InJvm()
        val out = label(runner, audio(120, schedule)) as SpeakerOutcome.Turns
        assertEquals(2, out.speakers)
        assertEquals(12, out.turns.size)
        assertEquals(listOf("s0", "s1"), out.turns.map { it.speaker }.distinct())
        out.turns.forEachIndexed { i, t -> assertEquals("turn $i", if (i % 2 == 0) "s0" else "s1", t.speaker); assertEquals(i * 10_000L, t.startMs); assertEquals((i + 1) * 10_000L, t.endMs) }
        assertEquals("the whole meeting crossed to the process, as 16 kHz 16 bit audio", 120 * 32_000, runner.fed.single())
        assertEquals(pack, runner.requests.single().modelDir)
    }

    @Test fun `four speakers are four labels, each person keeping theirs`() {
        val schedule = { t: Int -> if (t in 100..140) 3 else if (t in 140..200) (t / 20) % 3 else (t / 20) % 4 }
        val out = label(InJvm(), audio(240, schedule)) as SpeakerOutcome.Turns
        assertEquals(4, out.speakers)
        val byVoice = labelsByVoice(SpeakerRun.Result(out.turns, out.speakers), schedule)
        assertEquals(4, byVoice.keys.size)
        assertTrue("one label per voice: $byVoice", byVoice.values.all { it.size == 1 })
        assertEquals(4, byVoice.values.map { it.single() }.toSet().size)
        assertTrue(out.turns.map { it.speaker }.toSet().all { it in setOf("s0", "s1", "s2", "s3") })
    }

    @Test fun `the number of people the user gave goes to the pass, and an impossible number is dropped`() {
        val runner = InJvm()
        label(runner, audio(60) { (it / 10) % 2 }, speakers = 2)
        assertEquals(2, runner.requests.last().speakers); assertTrue(runner.backend.calls.all { it.second == 2 })
        for (bad in listOf(0, -3, 33, 400)) { label(runner, audio(60) { 0 }, speakers = bad); assertNull("$bad", runner.requests.last().speakers) }
        label(runner, audio(60) { 0 }, speakers = null); assertNull(runner.requests.last().speakers)
        label(runner, audio(60) { 0 }, speakers = 32); assertEquals(32, runner.requests.last().speakers)
    }

    @Test fun `silence is no speakers and a meeting under a second never starts the process`() {
        val silent = label(InJvm(), audio(60) { -1 }) as SpeakerOutcome.Failed
        assertEquals(FailureKind.EMPTY, silent.kind)
        val runner = InJvm()
        val short = label(runner, MeetingAudio(999) { }) as SpeakerOutcome.Failed
        assertEquals(FailureKind.EMPTY, short.kind); assertTrue(runner.requests.isEmpty())
    }

    @Test fun `a meeting past the bound is refused before the process starts`() {
        val runner = InJvm()
        val out = label(runner, MeetingAudio(SpeakerProtocol.MAX_TOTAL_MS + 1) { }) as SpeakerOutcome.Failed
        assertEquals(FailureKind.TOO_LONG, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery); assertTrue(runner.requests.isEmpty())
    }

    @Test fun `every failure of the pass is a fixed sentence, nothing is billed, and the flow knows what to do`() {
        for (reason in SpeakerFailure.values()) {
            val out = label(Failing(reason), audio(30) { 0 }) as SpeakerOutcome.Failed
            assertEquals(reason.text, out.note); assertEquals(Delivery.NOT_SENT, out.delivery); assertEquals(PhoneSpeakerEngine.kindOf(reason), out.kind)
        }
        assertEquals(FailureKind.BAD_REQUEST, PhoneSpeakerEngine.kindOf(SpeakerFailure.MISSING_PACK))
        assertEquals(FailureKind.CANCELLED, PhoneSpeakerEngine.kindOf(SpeakerFailure.CANCELLED))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, PhoneSpeakerEngine.kindOf(SpeakerFailure.TIMEOUT))
        assertEquals(FailureKind.SERVER_ERROR, PhoneSpeakerEngine.kindOf(SpeakerFailure.CRASHED))
    }

    @Test fun `the step needs no network, so it is allowed under Phone and my server only`() {
        val caps = engine(InJvm()).caps
        assertEquals(EngineNetwork.NONE, caps.network); assertFalse(caps.allInOne)
        assertEquals(8 * 3_600, caps.maxSeconds)
    }
}
