package dev.sudharsana.babbleflow

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A scripted speech flow for a pass. [script] answers one part; [calls] records (chunk, wantTimes, subset, bytes) for every call. */
private class ScriptedSpeech(
    override val steps: List<SpeechStepInfo>,
    private val script: (call: Int, chunk: Int, wantTimes: Boolean, subset: Subset) -> PartResult,
) : MeetingSpeech {
    override val runId = "run-1"
    override var onBilledSend: () -> Unit = {}
    var vocabulary = emptyList<String>()
    override fun correct(text: String, checkpoint: () -> Unit) = DictionaryCorrector(vocabulary).correct(text, checkpoint)
    class Call(val chunk: Int, val wantTimes: Boolean, val subset: Subset, val bytes: Int)
    val calls = mutableListOf<Call>()
    var restarts = 0
    override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
        calls += Call(chunk, wantTimes, subset, pcm.size)
        return script(calls.size - 1, chunk, wantTimes, subset)
    }
    var restricted: Set<String>? = null
    override fun restrictTo(names: Set<String>) { restricted = names }
    override fun restart() { restarts++ }
    override fun trace() = listOf(SpeechStepRow(1, 1, steps.firstOrNull()?.name ?: "none", steps.firstOrNull()?.model ?: "", SpeechStepRow.OK, null, null, 10, 1000, false))
}

/** A phone speaker engine that answers with fixed turns. */
private class FixedTurns(private val turns: List<SpeakerTurn>, private val speakers: Int) : SpeakerEngine {
    override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
    var calls = 0
    val counts = mutableListOf<Int?>()
    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome { calls++; counts += speakers; return SpeakerOutcome.Turns(turns, this.speakers) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = MeetingTestSupport.key()
    private lateinit var recordings: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private lateinit var repo: TranscriptRepository
    private val rows = mutableListOf<UsageCall>()
    private val languages = mutableListOf<String?>()
    private val phoneInfo = SpeechStepInfo("This phone", "parakeet", EngineNetwork.NONE, wordTimes = true)
    private val noTimes = SpeechStepInfo("This phone", "whisper", EngineNetwork.NONE, wordTimes = false)
    private val cloudNoTimes = SpeechStepInfo("Groq", "gpt-x", EngineNetwork.CLOUD, wordTimes = false)
    private val cloudTimed = SpeechStepInfo("ElevenLabs", "scribe_v2", EngineNetwork.CLOUD, wordTimes = true)

    @Before fun setup() {
        recordings = MeetingTestSupport.library(); meetings = MeetingTestSupport.meetings(app)
        repo = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
    }
    @After fun tearDown() { TranscriptRepository.resetForTest() }

    private fun meeting(id: String = "m1", seconds: Int = 60, status: String = MeetingStatus.RECORDED): VoiceRecording {
        val record = MeetingTestSupport.record(recordings, id, "saved", seconds)
        meetings.putMeeting(MeetingRecord(id, status, updatedAt = 1), 0)
        return record
    }
    private fun turns(vararg t: Triple<String, Long, Long>) = t.map { SpeakerTurn(it.first, it.second, it.third) }
    private val twoTurns = turns(Triple("s0", 0, 30_000), Triple("s1", 30_000, 60_000))
    private fun speaker(engine: SpeakerEngine, enabled: Boolean = true) =
        SpeakerRouteStep(FlowStep(PHONE_TARGET, enabled, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, engine)
    private fun runner(steps: List<SpeakerRouteStep>, speech: MeetingSpeech, recordingsStore: VoiceRecordingStore = recordings, notes: MeetingNotes = RepositoryNotes(repo), route: SpeakerRoute = SpeakerRoute({ true }, { true }, { false }, { true })) = MeetingPassRunner(
        PassDeps(
            recordings = recordingsStore, meetings = meetings, notes = notes,
            speakerSteps = { steps }, speakerRoute = { route }, speech = { language -> languages += language; speech },
            epoch = { 0L }, usage = object : UsageSink { override fun record(call: UsageCall) { rows += call }; override fun recordPrivate(usage: PrivateUsage) {} },
            hasSpeech = { true }, peak = { 1000 },
        ),
    )
    private fun run(r: MeetingPassRunner, id: String = "m1", speakers: Int? = null, resume: Boolean = false, confirmed: Boolean = false) =
        runBlocking { r.run(PassRequest(id, speakers, resume, confirmed)) }
    private fun wordsFor(chunk: Int, text: String) = PartResult.Text(
        text, listOf(TimedWord("hello", 1_500, 2_000), TimedWord("there", 2_000, 2_500)), "en", phoneInfo,
    )

    // ---- words mode: the main path ----

    @Test fun `words mode finds two speakers, saves the note, one pass and a ready meeting`() {
        meeting(seconds = 60)
        val engine = FixedTurns(twoTurns, 2)
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, chunk, _, _ ->
            // Part 0 spans 0 to 30 s, part 1 starts at 29 s (the 1 s overlap): words sit at 1.5 s and 2 s of each part.
            wordsFor(chunk, "x")
        }
        val result = run(runner(listOf(speaker(engine)), speech), speakers = 2) as PassResult.Saved
        assertEquals(PassMode.PHONE_WORDS, result.mode)
        assertEquals(listOf<Int?>(2), engine.counts)
        assertTrue("every part asked for word times from the timed steps only", speech.calls.all { it.wantTimes && it.subset == Subset.TIMED })
        assertEquals(2, speech.calls.size)
        val pass = meetings.getPass("m1", result.passId!!, 0)!!
        assertEquals(PassMode.PHONE_WORDS, pass.mode)
        assertEquals(listOf("A", "B"), pass.speakers.map { it.key })
        assertEquals(listOf("A", "B"), pass.segments.map { it.key })
        assertTrue(pass.speakers.all { it.sourceId.startsWith("s") })
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("meeting", note.source)
        assertEquals("meeting_speakers", note.speechMode)
        assertTrue(note.text.startsWith("Speaker A · 00:00:01\nhello there"))
        assertTrue(note.text.contains("\n\nSpeaker B · 00:00:30\n"))
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.READY, record.status); assertNull(record.pending); assertEquals(2, record.speakerCount)
    }

    @Test fun `the speaker step logs a usage row with feature speakers and no audio for the phone`() {
        meeting()
        run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }))
        val row = rows.single()
        assertEquals("speakers", row.feature); assertEquals("ON_DEVICE", row.route); assertNull(row.audioMs); assertEquals("ok", row.status); assertEquals("run-1", row.runId)
    }

    @Test fun `a note the meeting already had is kept as a baseline version before the new text`() {
        meeting()
        runBlocking { repo.save(TranscriptEntry("m1", text = "plain transcript before", source = "meeting", recordingId = "m1"), repo.policy()) }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })) as PassResult.Saved
        val versions = runBlocking { repo.versionsOf("m1") }
        assertTrue("the earlier text is kept", versions.any { it.text == "plain transcript before" })
        assertTrue(versions.any { it.text.startsWith("Speaker A") && it.speech?.speechMode == "meeting_speakers" })
        val pass = meetings.getPass("m1", result.passId!!, 0)!!
        assertEquals("the pass belongs to the version it made", runBlocking { repo.entry("m1") }!!.activeVersionId, pass.versionId)
    }

    @Test fun `a second pass adds a version and evicts nothing it must keep`() {
        meeting()
        val r = runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })
        val first = run(r) as PassResult.Saved
        val second = run(r, speakers = 3) as PassResult.Saved
        assertNotEquals(first.passId, second.passId)
        assertEquals(2, meetings.listPasses("m1", 0).size)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        assertEquals(3, meetings.getMeeting("m1", 0)!!.speakerCount)
    }

    // ---- turn mode ----

    @Test fun `turn mode asks one request a turn and never for word times`() {
        meeting()
        val speech = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> PartResult.Text("turn $call spoken", null, "en", noTimes) }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Saved
        assertEquals(PassMode.PHONE_TURNS, result.mode)
        assertEquals("one request per turn", 2, speech.calls.size)
        assertTrue(speech.calls.none { it.wantTimes } && speech.calls.all { it.subset == Subset.FREE })
        // 30 s turn plus 150 ms of padding each side, within the audio.
        assertEquals(listOf(30_150 * 32, 30_150 * 32), speech.calls.map { it.bytes })
        val pass = meetings.getPass("m1", result.passId!!, 0)!!
        assertEquals(listOf("A", "B"), pass.segments.map { it.key })
        assertEquals(listOf("turn 0 spoken", "turn 1 spoken"), pass.segments.map { it.text })
    }

    @Test fun `turn mode is chosen from the first eligible step and a billed step without times gives no speakers`() {
        assertEquals(PassPlan.WORDS, PassModeChoice.choose(listOf(phoneInfo, cloudNoTimes)))
        assertEquals(PassPlan.WORDS, PassModeChoice.choose(listOf(cloudTimed)))
        assertEquals(PassPlan.TURNS, PassModeChoice.choose(listOf(noTimes, cloudTimed)))
        assertEquals(PassPlan.TURNS, PassModeChoice.choose(listOf(SpeechStepInfo("Paired", "w", EngineNetwork.PRIVATE, false))))
        assertEquals("a billed cloud step without times", PassPlan.NONE, PassModeChoice.choose(listOf(cloudNoTimes, phoneInfo)))
        assertEquals(PassPlan.NONE, PassModeChoice.choose(emptyList()))
    }

    @Test fun `a billed first step without word times gives no speakers and runs nothing`() {
        meeting()
        val engine = FixedTurns(twoTurns, 2)
        val speech = ScriptedSpeech(listOf(cloudNoTimes, noTimes)) { _, _, _, _ -> error("no speech call may happen") }
        val result = run(runner(listOf(speaker(engine)), speech)) as PassResult.Failed
        assertTrue(result.offerPlain)
        assertEquals("diarization is not spent on a pass that cannot produce speakers", 0, engine.calls)
        assertEquals(0, speech.calls.size)
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m1", 0)!!.status)
        assertEquals(MeetingPassRunner.NO_SPEAKERS, meetings.getMeeting("m1", 0)!!.pending?.failure)
    }

    @Test fun `words mode with no times from a phone step restarts in turn mode and reuses no cached part`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, chunk, wantTimes, subset ->
            if (subset == Subset.TIMED) PartResult.Text("untimed words", null, "en", phoneInfo) else PartResult.Text("turn text", null, "en", phoneInfo)
        }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Saved
        assertEquals(PassMode.PHONE_TURNS, result.mode)
        assertEquals(1, speech.restarts)
        assertEquals(listOf(Subset.TIMED, Subset.FREE, Subset.FREE), speech.calls.map { it.subset })
    }

    @Test fun `words mode with no times from a billed step stops and offers the plain transcript`() {
        meeting()
        val speech = ScriptedSpeech(listOf(cloudTimed)) { _, _, _, _ -> PartResult.Text("untimed words", null, "en", cloudTimed) }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Failed
        assertTrue(result.offerPlain); assertEquals(1, speech.calls.size)
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `a plan over the audio bound is refused before any request and offers the plain transcript`() {
        meeting(seconds = 10)
        // Three speakers talking over the whole of a 10 s meeting would send 30 s of audio: more than twice the length.
        val overlapping = listOf(SpeakerTurn("s0", 0, 10_000), SpeakerTurn("s1", 0, 10_000), SpeakerTurn("s2", 0, 10_000))
        val speech = ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> error("no request may be sent") }
        val result = run(runner(listOf(speaker(FixedTurns(overlapping, 3))), speech)) as PassResult.Failed
        assertTrue(result.offerPlain); assertEquals(MeetingPassRunner.TOO_MANY_TURNS, result.message)
        assertEquals(0, speech.calls.size)
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m1", 0)!!.status)
    }

    // ---- kill, resume, billing ----

    @Test fun `a kill leaves finding and the pending step, and nothing resumes by itself`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { call, c, _, _ -> if (call == 1) throw Error("process killed") else wordsFor(c, "x") }
        val r = runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)
        try { run(r); fail("the kill must escape") } catch (_: Error) {}
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FINDING, record.status)
        assertEquals("words", record.pending?.step)
        assertTrue(meetings.listPasses("m1", 0).isEmpty())
        assertEquals("nothing runs again on its own", 2, speech.calls.size)
        // "Finish finding speakers": resumes, finished parts are cached.
        val resumed = ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), resumed), resume = true)
        assertTrue(result is PassResult.Saved)
        assertEquals("only the part that was in flight is asked again", 1, resumed.calls.size)
        assertEquals(1, resumed.calls.single().chunk)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `a step that may have been charged is never resent without the user`() {
        meeting()
        val speech = ScriptedSpeech(listOf(cloudTimed)) { call, c, _, _ -> if (call == 0) throw Error("killed") else wordsFor(c, "x") }
        speech.onBilledSend = {}
        // The runner installs its own hook: fire it from inside the first call, as the executor does before a billed step is handed the chunk.
        val hooked = object : MeetingSpeech by speech {
            override var onBilledSend: () -> Unit = {}
            override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult { onBilledSend(); return speech.part(pcm, chunk, wantTimes, subset) }
        }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), hooked)); fail("killed") } catch (_: Error) {}
        val pending = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FINDING, pending.status); assertTrue("set the moment the upload starts", pending.pending!!.maybeBilled)
        val resend = ScriptedSpeech(listOf(cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") }
        val blocked = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), resend), resume = true)
        assertSame(PassResult.NeedsConfirm, blocked)
        assertEquals("nothing was sent", 0, resend.calls.size)
        assertEquals("still waiting for the user", MeetingStatus.FINDING, meetings.getMeeting("m1", 0)!!.status)
        assertTrue(meetings.getMeeting("m1", 0)!!.pending!!.maybeBilled)
        // Only the user's tap lets it go, and the flag stays set until the pass is saved.
        val tapped = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), resend), resume = true, confirmed = true)
        assertTrue(tapped is PassResult.Saved)
        assertEquals(2, resend.calls.size)
        assertNull(meetings.getMeeting("m1", 0)!!.pending)
    }

    @Test fun `a pass stopped by Forget says so and keeps the audio`() {
        for (plain in listOf(false, true)) {
            val id = if (plain) "m2" else "m1"
            meeting(id)
            val stopped = ScriptedSpeech(listOf(phoneInfo)) { _, _, _, _ -> PartResult.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, Problems.SERVER_FORGOTTEN, serverForgotten = true) }
            val runner = runner(listOf(speaker(FixedTurns(twoTurns, 2))), stopped)
            val result = if (plain) runBlocking { runner.runPlain(id, flow = MeetingPassFlow.forPlain(stopped.steps)) } else run(runner, id = id)
            assertEquals(Problems.SERVER_FORGOTTEN, (result as PassResult.Failed).message)
            assertEquals(Problems.SERVER_FORGOTTEN, meetings.getMeeting(id, 0)!!.pending?.failure)
            assertTrue(recordings.exists(id))
        }
    }

    @Test fun `a failure with an earlier pass goes back to ready with the reason, with none it is failed`() {
        meeting()
        val ok = runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })
        run(ok)
        val failing = runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, _, _, _ -> PartResult.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "Server said no") })
        val result = run(failing) as PassResult.Failed
        assertEquals(Problems.speech(FailureKind.SERVER_ERROR), result.message)
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.READY, record.status); assertEquals(Problems.speech(FailureKind.SERVER_ERROR), record.pending?.failure)
        assertEquals("the earlier pass stays", 1, meetings.listPasses("m1", 0).size)
        meeting("m2")
        run(failing, id = "m2")
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m2", 0)!!.status)
    }

    @Test fun `a cancelled pass is settled and the cancellation is rethrown`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, _, _, _ -> throw CancellationException("stop") }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)); fail("must rethrow") } catch (_: CancellationException) {}
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FAILED, record.status); assertEquals(MeetingPassRunner.STOPPED, record.pending?.failure)
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Test fun `a resume cancelled before it begins calls no engine and settles the meeting like any other Cancel`() {
        meeting()
        val killed = ScriptedSpeech(listOf(phoneInfo)) { call, c, _, _ -> if (call == 1) throw Error("process killed") else wordsFor(c, "x") }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), killed)); fail("the kill must escape") } catch (_: Error) {}
        assertEquals(MeetingStatus.FINDING, meetings.getMeeting("m1", 0)!!.status)
        val resumed = ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }
        val r = runner(listOf(speaker(FixedTurns(twoTurns, 2))), resumed)
        runBlocking {
            // ATOMIC: the body runs although the job was cancelled before its first step, as the service's job does for a Cancel that came first.
            val job = launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) { r.run(PassRequest("m1", resume = true)) }
            job.cancel(); job.join()
            assertTrue(job.isCancelled)
        }
        assertTrue("no engine was called", resumed.calls.isEmpty())
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FAILED, record.status); assertEquals(MeetingPassRunner.STOPPED, record.pending?.failure)
    }

    @Test fun `a pass refuses to start from a meeting that is not closed and changes nothing`() {
        for (status in listOf(MeetingStatus.RECORDING, MeetingStatus.INTERRUPTED)) {
            meeting("n-$status", status = status)
            val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }), id = "n-$status")
            assertTrue(status, result is PassResult.Refused)
            assertEquals(status, meetings.getMeeting("n-$status", 0)!!.status)
        }
        assertTrue(run(runner(emptyList(), ScriptedSpeech(emptyList()) { _, _, _, _ -> error("x") }), id = "gone") is PassResult.Refused)
    }

    @Test fun `no speaker step that can run fails with the executor's sentence and offers the plain transcript`() {
        meeting()
        val result = run(runner(emptyList(), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })) as PassResult.Failed
        assertTrue(result.offerPlain)
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m1", 0)!!.status)
    }

    // ---- the billed flag is written before the meeting leaves the phone ----

    private fun cloudSpeaker(label: suspend () -> SpeakerOutcome) = object : SpeakerEngine {
        override val caps = SpeakerCaps(EngineNetwork.CLOUD, null, null, allInOne = true)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline) = label()
    }

    @Test fun `an upload cancelled while in flight is already recorded as maybe billed`() {
        meeting()
        val started = CompletableDeferred<Unit>()
        val hang = cloudSpeaker { started.complete(Unit); awaitCancellation() }
        val r = runner(listOf(speaker(hang)), ScriptedSpeech(listOf(cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") })
        runBlocking {
            val job = launch { r.run(PassRequest("m1", null, false, false)) }
            started.await(); job.cancelAndJoin()
        }
        assertTrue("the send had started, so it may have been charged", meetings.getMeeting("m1", 0)!!.pending!!.maybeBilled)
    }

    @Test fun `a pass killed during the upload resumes only after the user confirms`() {
        meeting()
        val killed = cloudSpeaker { throw Error("killed") }
        try { run(runner(listOf(speaker(killed)), ScriptedSpeech(listOf(cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") })); fail("killed") } catch (_: Error) {}
        val stored = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FINDING, stored.status); assertTrue(stored.pending!!.maybeBilled)
        var sent = 0
        val again = cloudSpeaker { sent++; SpeakerOutcome.Words(listOf(TimedWord("hi", 0, 500, "s0")), "en", null) }
        assertSame(PassResult.NeedsConfirm, run(runner(listOf(speaker(again)), ScriptedSpeech(listOf(cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") }), resume = true))
        assertEquals("nothing was sent again", 0, sent)
    }

    @Test fun `a step the line never named does not run when a rule is switched off while an earlier step works`() {
        meeting()
        var cloudAllowed = false      // Phone and my server only is on, so the line and the flow key name the phone step alone
        var cloudCalls = 0
        val phone = object : SpeakerEngine {
            override val caps = SpeakerCaps(EngineNetwork.NONE, null, null, allInOne = false)
            override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
                cloudAllowed = true   // the user switches the setting off while this step works
                return SpeakerOutcome.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "The phone step failed")
            }
        }
        val cloud = cloudSpeaker { cloudCalls++; SpeakerOutcome.Words(listOf(TimedWord("hi", 0, 500, "s0")), "en", null) }
        val cloudStep = SpeakerRouteStep(FlowStep("el", addedAt = 1, id = "k1", model = "scribe_v2"), "ElevenLabs", "scribe_v2", cloud, "https://x")
        val route = SpeakerRoute({ cloudAllowed }, { true }, { false }, { true })
        val result = run(runner(listOf(speaker(phone), cloudStep), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }, route = route))
        assertTrue(result is PassResult.Failed)
        assertEquals("the meeting never went to a step the user was not shown", 0, cloudCalls)
        assertFalse(meetings.getMeeting("m1", 0)!!.pending!!.maybeBilled)
    }

    // ---- the personal dictionary ----

    @Test fun `words mode shows the saved spelling in the note and the pass, and keeps the recognised words as the original`() {
        meeting(seconds = 60)
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, chunk, _, _ -> wordsFor(chunk, "hello there") }.apply { vocabulary = listOf("Kavya | hello") }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Saved
        val note = runBlocking { repo.entry("m1") }!!
        assertTrue(note.text, note.text.startsWith("Speaker A · 00:00:01\nKavya there"))
        assertTrue(note.original, note.original.startsWith("Speaker A · 00:00:01\nhello there"))
        assertTrue(meetings.getPass("m1", result.passId!!, 0)!!.segments.all { "hello" !in it.text && "Kavya" in it.text })
        assertEquals("Kavya there", recordings.text("m1", 0).text); assertEquals("hello there", recordings.text("m1", 0).original)
    }

    @Test fun `turn mode shows the saved spelling`() {
        meeting()
        val speech = ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> PartResult.Text("ask kavia now", null, "en", noTimes) }.apply { vocabulary = listOf("Kavya | Kavia") }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Saved
        assertEquals(listOf("ask Kavya now", "ask Kavya now"), meetings.getPass("m1", result.passId!!, 0)!!.segments.map { it.text })
        val note = runBlocking { repo.entry("m1") }!!
        assertTrue("Kavia" !in note.text && "ask kavia now" in note.original)
    }

    @Test fun `the plain transcript shows the saved spelling and keeps the original`() {
        meeting(status = MeetingStatus.RECORDED)
        val speech = ScriptedSpeech(listOf(cloudNoTimes)) { call, _, _, _ -> PartResult.Text("kavia $call", null, "en", cloudNoTimes) }.apply { vocabulary = listOf("Kavya | Kavia") }
        runBlocking { runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech).runPlain("m1") }
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("Kavya 0\nKavya 1", note.text); assertEquals("kavia 0\nkavia 1", note.original)
    }

    // ---- the plain transcript ----

    @Test fun `the plain transcript runs the speech flow in parts with no times and saves no pass`() {
        meeting(status = MeetingStatus.RECORDED)
        val speech = ScriptedSpeech(listOf(cloudNoTimes)) { call, _, _, _ -> PartResult.Text("part $call", null, "en", cloudNoTimes) }
        val result = runBlocking { runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech).runPlain("m1") } as PassResult.Saved
        assertNull(result.passId)
        assertTrue(speech.calls.none { it.wantTimes } && speech.calls.all { it.subset == Subset.ALL })
        assertEquals("part 0\npart 1", runBlocking { repo.entry("m1") }!!.text)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        assertTrue(meetings.listPasses("m1", 0).isEmpty())
    }

    @Test fun `the plain transcript can start from a failed meeting`() {
        meeting(status = MeetingStatus.FAILED)
        val result = runBlocking { runner(emptyList(), ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> PartResult.Text("hello", null, null, noTimes) }).runPlain("m1") }
        assertTrue(result is PassResult.Saved)
    }

    // ---- a killed plain pass ----

    private class Killed : Error()
    private fun killed(run: () -> Unit) { try { run() } catch (_: Killed) { return }; fail("the pass was not killed") }
    /** As the screen starts it: with the flow of the line the user was shown. */
    private fun plain(speech: MeetingSpeech) = runBlocking { runner(emptyList(), speech).runPlain("m1", flow = MeetingPassFlow.forPlain(speech.steps)) }
    private fun echo(prefix: String, dieAt: Int = -1) = ScriptedSpeech(listOf(noTimes)) { call, chunk, _, _ ->
        if (call == dieAt) throw Killed() else PartResult.Text("$prefix $chunk", null, "en", noTimes)
    }

    @Test fun `a resumed plain pass sends only the parts that were not written`() {
        meeting(seconds = 150)
        killed { plain(echo("first", dieAt = 2)) }
        assertEquals("plain", meetings.getMeeting("m1", 0)!!.pending!!.step)
        val resumed = echo("again")
        assertTrue(plain(resumed) is PassResult.Saved)
        assertEquals(listOf(2, 3, 4), resumed.calls.map { it.chunk })
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("first 0\nfirst 1\nagain 2\nagain 3\nagain 4", note.text)
        assertEquals("en", note.reportedLanguage)
    }

    @Test fun `a plain pass never reads back the parts of turn mode`() {
        meeting()
        val turnPass = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> if (call == 1) throw Killed() else PartResult.Text("turn", null, "en", noTimes) }
        killed { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), turnPass)) }
        val speech = echo("plain")
        assertTrue(plain(speech) is PassResult.Saved)
        assertEquals("plain 0\nplain 1", runBlocking { repo.entry("m1") }!!.text)
    }

    @Test fun `a kill after the step says plain but before the first part leaves no other mode's parts to read back`() {
        meeting()
        val turnPass = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> if (call == 1) throw Killed() else PartResult.Text("turn", null, "en", noTimes) }
        killed { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), turnPass)) }
        val waiting = object : MeetingSpeech by echo("never") { override suspend fun awaitReleased() { throw Killed() } }
        killed { plain(waiting) }
        assertEquals("plain", meetings.getMeeting("m1", 0)!!.pending!!.step)
        val speech = echo("plain")
        assertTrue(plain(speech) is PassResult.Saved)
        assertEquals(listOf(0, 1), speech.calls.map { it.chunk })
    }

    private val phoneNoTimes = noTimes
    private val cloudWriter = SpeechStepInfo("Groq", "whisper-large-v3", EngineNetwork.CLOUD, wordTimes = false)
    private fun killedAtSave(speech: MeetingSpeech) {
        val notes = object : MeetingNotes by RepositoryNotes(repo) { override suspend fun save(entry: TranscriptEntry): Boolean = throw Killed() }
        killed { runBlocking { runner(emptyList(), speech, notes = notes).runPlain("m1", flow = MeetingPassFlow.forPlain(speech.steps)) } }
    }
    private fun saying(info: SpeechStepInfo, dieAt: Int = -1) = ScriptedSpeech(listOf(info)) { call, chunk, _, _ ->
        if (call == dieAt) throw Killed() else PartResult.Text("part $chunk", null, "en", info)
    }

    @Test fun `a resume with another flow is recorded as remote when a part was already written`() {
        meeting(seconds = 150)
        killed { plain(saying(cloudWriter, dieAt = 2)) }
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("remote", note.speechMode); assertEquals("This phone", note.provider)
    }

    @Test fun `a resume with every part written fills the writer from what wrote them`() {
        meeting(seconds = 60)
        killedAtSave(saying(cloudWriter))
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("remote", note.speechMode); assertEquals("Groq", note.provider); assertEquals("whisper-large-v3", note.model)
    }

    @Test fun `a resume of the same phone flow stays a phone note`() {
        meeting(seconds = 60)
        killedAtSave(saying(phoneNoTimes))
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("phone", note.speechMode); assertEquals("This phone", note.provider); assertEquals("whisper", note.model)
    }

    @Test fun `a failed or cancelled rerun of a meeting that has a note returns it to ready`() {
        meeting()
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val failing = ScriptedSpeech(listOf(phoneNoTimes)) { _, _, _, _ -> PartResult.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "It broke") }
        assertTrue(plain(failing) is PassResult.Failed)
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
        val cancelled = ScriptedSpeech(listOf(phoneNoTimes)) { _, _, _, _ -> throw CancellationException("stop") }
        try { plain(cancelled); fail() } catch (_: CancellationException) {}
        assertEquals(MeetingStatus.READY, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `a new speaker pass drops parts an unfinished one left, and keeps those of a finished one`() {
        meeting(seconds = 60)
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val speakerFails = object : SpeakerEngine {
            override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
            override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome = throw CancellationException("stop")
        }
        fun cancelledAtSpeakers() { try { run(runner(listOf(speaker(speakerFails)), saying(phoneNoTimes))); fail() } catch (_: CancellationException) {} }
        cancelledAtSpeakers()
        assertEquals("untouched", 2, recordings.get("m1").transcriptChunks)
        val dies = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> if (call == 1) throw CancellationException("stop") else PartResult.Text("turn", null, "en", noTimes) }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), dies)); fail() } catch (_: CancellationException) {}
        assertEquals(1, recordings.get("m1").transcriptChunks)
        cancelledAtSpeakers()
        assertEquals("parts of an unfinished pass are not kept", 0, recordings.get("m1").transcriptChunks)
    }

    // ---- the note of a first pass ----

    @Test fun `the note a first pass saves is not read as edited, and any other text is`() {
        meeting(seconds = 60)
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })) as PassResult.Saved
        val pass = meetings.getPass("m1", result.passId!!, 0)!!
        assertNull(pass.versionId)
        val note = runBlocking { repo.entry("m1") }!!
        assertFalse(MeetingViewModel.editedSince(listOf(pass), "later", note.text))
        assertTrue(MeetingViewModel.editedSince(listOf(pass), "later", note.text + " more"))
    }

    // ---- review fixes ----

    @Test fun `a fresh start on a meeting that is already finding is refused, whatever the flag says`() {
        meeting(status = MeetingStatus.FINDING)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.FINDING, 1, pending = MeetingPending("words", maybeBilled = true)), 0)
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }
        val r = runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)
        assertTrue("resume = false must not erase the flag and resend", run(r, resume = false) is PassResult.Refused)
        assertTrue("confirmed alone does not make it a resume", run(r, resume = false, confirmed = true) is PassResult.Refused)
        assertSame(PassResult.NeedsConfirm, run(r, resume = true))
        assertEquals(0, speech.calls.size)
        assertTrue(meetings.getMeeting("m1", 0)!!.pending!!.maybeBilled)
        assertTrue(run(r, resume = true, confirmed = true) is PassResult.Saved)
    }

    @Test fun `the plain transcript also waits for confirmation when a step may have been charged`() {
        meeting(status = MeetingStatus.FINDING)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.FINDING, 1, pending = MeetingPending("words", maybeBilled = true)), 0)
        val speech = ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> PartResult.Text("hello", null, null, noTimes) }
        assertSame(PassResult.NeedsConfirm, runBlocking { runner(emptyList(), speech).runPlain("m1") })
        assertEquals(0, speech.calls.size)
        assertTrue(runBlocking { runner(emptyList(), speech).runPlain("m1", confirmed = true) } is PassResult.Saved)
    }

    @Test fun `turn mode resume reads cached parts only for the same chunk plan`() {
        meeting()
        val killed = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> if (call == 1) throw Error("killed") else PartResult.Text("turn $call", null, "en", noTimes) }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), killed)); fail() } catch (_: Error) {}
        assertTrue(meetings.getMeeting("m1", 0)!!.pending!!.step.startsWith("turns:"))
        // Same plan: only the part in flight is asked again.
        val same = ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> PartResult.Text("again", null, "en", noTimes) }
        run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), same), resume = true)
        assertEquals(1, same.calls.size)
        // Another plan (the speakers came out differently): nothing cached is read back.
        meeting("m2")
        val killed2 = ScriptedSpeech(listOf(noTimes)) { call, _, _, _ -> if (call == 1) throw Error("killed") else PartResult.Text("turn $call", null, "en", noTimes) }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), killed2), id = "m2"); fail() } catch (_: Error) {}
        val other = turns(Triple("s0", 0, 20_000), Triple("s1", 20_000, 40_000), Triple("s0", 40_000, 60_000))
        val fresh = ScriptedSpeech(listOf(noTimes)) { _, _, _, _ -> PartResult.Text("new", null, "en", noTimes) }
        run(runner(listOf(speaker(FixedTurns(other, 2))), fresh), id = "m2", resume = true)
        assertEquals("every chunk of the new plan is asked", 3, fresh.calls.size)
    }

    @Test fun `a meeting deleted while the pass runs stays deleted and nothing is saved`() {
        meeting(seconds = 60)
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, chunk, _, _ -> meetings.delete("m1"); wordsFor(chunk, "x") }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech), speakers = 2)
        assertTrue(result is PassResult.Failed)
        assertNull(runBlocking { repo.entry("m1") })
        assertNull(meetings.getMeeting("m1", 0))
        assertTrue(meetings.listPasses("m1", 0).isEmpty())
    }

    @Test fun `a note that cannot be saved leaves no pass behind`() {
        meeting()
        val failing = object : MeetingNotes {
            override suspend fun entry(id: String) = null
            override suspend fun save(entry: TranscriptEntry) = false
            override suspend fun versionIds(noteId: String) = emptySet<String>()
        }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }, notes = failing))
        assertTrue(result is PassResult.Failed)
        assertTrue(meetings.listPasses("m1", 0).isEmpty())
        assertEquals(MeetingStatus.FAILED, meetings.getMeeting("m1", 0)!!.status)
    }

    @Test fun `the recording's language reaches the speech flow`() {
        meeting(); recordings.setLanguage("m1", "ta")
        run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }))
        assertEquals(listOf<String?>("ta"), languages)
    }

    @Test fun `the note text is cut without splitting a surrogate pair`() {
        val text = "a".repeat(MeetingNoteText.MAX - 1) + "\uD83D\uDE00"
        val cut = MeetingNoteText.cut(text)
        assertEquals(MeetingNoteText.MAX - 1, cut.length)
        assertFalse(cut.last().isHighSurrogate())
        assertEquals(text, MeetingNoteText.cut(text.take(MeetingNoteText.MAX)).let { text })
    }

    @Test fun `a new pass from a failed meeting keeps the possible charge flag until a result is saved`() {
        meeting(status = MeetingStatus.FAILED)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.FAILED, 1, pending = MeetingPending("words", maybeBilled = true, failure = "x")), 0)
        val seen = mutableListOf<Boolean>()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> seen += meetings.getMeeting("m1", 0)!!.pending!!.maybeBilled; wordsFor(c, "x") }
        assertTrue(run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) is PassResult.Saved)
        assertTrue("the flag survived the new start", seen.all { it })
        assertNull("a saved result clears pending", meetings.getMeeting("m1", 0)!!.pending)
    }

    @Test fun `a note that cannot be saved takes its pass back and loses no older pass to eviction`() {
        meeting()
        repeat(MeetingStore.MAX_PASSES_PER_NOTE) { i ->
            meetings.putPass("m1", SpeakerPass("p$i".padEnd(8, '0').let { java.util.UUID.nameUUIDFromBytes(it.toByteArray()).toString() }, i.toLong(), speakers = listOf(SpeakerInfo("A", "s0", 1)), segments = listOf(SpeakerSegment("A", 0, 10, "Hi."))), 0, emptySet())
        }
        val before = meetings.listPasses("m1", 0).map { it.id }
        val failing = object : MeetingNotes {
            override suspend fun entry(id: String) = null
            override suspend fun save(entry: TranscriptEntry) = false
            override suspend fun versionIds(noteId: String) = emptySet<String>()
        }
        assertTrue(run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }, notes = failing)) is PassResult.Failed)
        assertEquals(before, meetings.listPasses("m1", 0).map { it.id })
        // With a note that saves, the oldest goes and the new pass stays.
        assertTrue(run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })) is PassResult.Saved)
        assertEquals(MeetingStore.MAX_PASSES_PER_NOTE, meetings.listPasses("m1", 0).size)
        assertFalse(before.first() in meetings.listPasses("m1", 0).map { it.id })
    }

    // ---- the flow the user was shown ----

    private fun speakerIds() = listOf("phone-speakers@")

    @Test fun `a pass whose flow is not the one the user was shown does not send and changes nothing`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo, cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") }
        val shown = MeetingPassFlow.forPlan(speakerIds(), listOf(phoneInfo), PassPlan.WORDS)   // the line named the phone only
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech).also { }, speakers = 2).let { it }
        assertTrue("with no flow given the check is off", result is PassResult.Saved)
        meeting("m2")
        val changed = runBlocking { runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech).run(PassRequest("m2", 2, flow = shown)) }
        assertSame(PassResult.FlowChanged, changed)
        assertEquals(MeetingStatus.RECORDED, meetings.getMeeting("m2", 0)!!.status)
        assertNull(meetings.getMeeting("m2", 0)!!.pending)
    }

    @Test fun `the pass is held to the steps named in its flow`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo, cloudTimed)) { _, c, _, _ -> wordsFor(c, "x") }
        val flow = MeetingPassFlow.forPlan(speakerIds(), speech.steps, PassPlan.WORDS)
        run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech).let { r -> r }, speakers = 2)
        assertEquals(setOf("This phone/parakeet@NONE@", "ElevenLabs/scribe_v2@CLOUD@"), speech.restricted)
        assertEquals(flow, meetings.getPass("m1", meetings.listPasses("m1", 0).single().id, 0)?.let { flow })
    }

    @Test fun `the flow is kept in the record and a resume after a change asks again`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { call, c, _, _ -> if (call == 1) throw Error("killed") else wordsFor(c, "x") }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech), speakers = 2); fail() } catch (_: Error) {}
        val stored = meetings.getMeeting("m1", 0)!!.pending!!.flow!!
        assertEquals(MeetingPassFlow.forPlan(speakerIds(), listOf(phoneInfo), PassPlan.WORDS), stored)
        // The flow changed while the pass was down: a cloud step is now first. Nothing is sent until the user has been shown the new line.
        val changed = ScriptedSpeech(listOf(cloudTimed, phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }
        assertSame(PassResult.FlowChanged, run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), changed), resume = true))
        assertEquals(0, changed.calls.size)
        assertEquals(MeetingStatus.FINDING, meetings.getMeeting("m1", 0)!!.status)
        val key = MeetingPassFlow.forPlan(speakerIds(), changed.steps, PassPlan.WORDS)
        assertTrue("the user saw the current line and tapped", runBlocking { runner(listOf(speaker(FixedTurns(twoTurns, 2))), changed).run(PassRequest("m1", resume = true, flow = key)) } is PassResult.Saved)
    }

    @Test fun `a resume whose line named other steps does not send, even when the flow still matches the stored one`() {
        meeting()
        val speech = ScriptedSpeech(listOf(phoneInfo)) { call, c, _, _ -> if (call == 1) throw Error("killed") else wordsFor(c, "x") }
        try { run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech), speakers = 2); fail() } catch (_: Error) {}
        val line = MeetingPassFlow.forPlan(speakerIds(), listOf(cloudTimed), PassPlan.WORDS)   // the line named a cloud step
        val now = ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") }
        val result = runBlocking { runner(listOf(speaker(FixedTurns(twoTurns, 2))), now).run(PassRequest("m1", resume = true, flow = line)) }
        assertSame(PassResult.FlowChanged, result)
        assertEquals(0, now.calls.size)
    }

    @Test fun `a plain resume whose line named other steps does not send`() {
        meeting(seconds = 150)
        killed { plain(echo("first", dieAt = 2)) }
        val now = echo("again")
        val result = runBlocking { runner(emptyList(), now).runPlain("m1", flow = MeetingPassFlow.forPlain(listOf(cloudNoTimes))) }
        assertSame(PassResult.FlowChanged, result)
        assertEquals(0, now.calls.size)
    }

    private val serverWriter = SpeechStepInfo("My server", "whisper-large-v3", EngineNetwork.PRIVATE, wordTimes = false)

    @Test fun `a pass started on the server and killed twice is not recorded as a phone note`() {
        meeting(seconds = 150)
        killed { plain(saying(serverWriter, dieAt = 2)) }
        killed { plain(saying(phoneNoTimes, dieAt = 1)) }
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        assertEquals("remote", runBlocking { repo.entry("m1") }!!.speechMode)
    }

    @Test fun `parts the server wrote keep their writer through two kills with nothing more to send`() {
        meeting(seconds = 60)
        killedAtSave(saying(serverWriter))
        killedAtSave(saying(phoneNoTimes))
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("remote", note.speechMode); assertEquals("My server", note.provider); assertEquals("whisper-large-v3", note.model)
    }

    @Test fun `kept parts of an older record with no flow never become a phone note, however often the pass is killed`() {
        meeting(seconds = 60)
        killedAtSave(saying(serverWriter))
        val record = meetings.getMeeting("m1", 0)!!
        meetings.putMeeting(record.copy(pending = record.pending!!.copy(flow = null)), 0)
        killedAtSave(saying(phoneNoTimes))
        assertTrue(plain(saying(phoneNoTimes)) is PassResult.Saved)
        val note = runBlocking { repo.entry("m1") }!!
        assertEquals("remote", note.speechMode); assertEquals("an unknown writer is not named", "", note.provider)
    }

    @Test fun `the runner keys the same speaker steps the line names, skipped steps left out`() {
        meeting()
        val off = SpeakerRouteStep(FlowStep(PHONE_TARGET, false, addedAt = 0, id = "off-step", model = SPEAKER_PACK_MODEL_ID), "This phone", SPEAKER_PACK_MODEL_ID, FixedTurns(twoTurns, 2))
        val speech = ScriptedSpeech(listOf(phoneInfo)) { _, _, _, _ -> throw Error("killed") }
        try { run(runner(listOf(off, speaker(FixedTurns(twoTurns, 2))), speech), speakers = 2); fail() } catch (_: Error) {}
        val stored = meetings.getMeeting("m1", 0)!!.pending!!.flow
        val viewFlow = MeetingPassPlanner.planView(app, 60_000, listOf(SpeakerLine("phone-speakers@", LineStep(true, "This phone", "", null))), listOf(SpeechDetail(phoneInfo, null)), false, 0).flow
        assertEquals(viewFlow, stored)
    }

    @Test fun `the plain transcript carries its own flow and checks it`() {
        meeting()
        val speech = ScriptedSpeech(listOf(noTimes, cloudNoTimes)) { _, _, _, _ -> PartResult.Text("hi", null, null, noTimes) }
        val wrong = MeetingPassFlow.forPlain(listOf(noTimes))
        assertSame(PassResult.FlowChanged, runBlocking { runner(emptyList(), speech).runPlain("m1", flow = wrong) })
        assertEquals(0, speech.calls.size)
        val ok = runBlocking { runner(emptyList(), speech).runPlain("m1", flow = MeetingPassFlow.forPlain(speech.steps)) }
        assertTrue(ok is PassResult.Saved)
        assertEquals(MeetingPassFlow.speechNames(MeetingPassFlow.forPlain(speech.steps)), speech.restricted)
    }

    @Test fun `a key stays short and free of its separators`() {
        val long = SpeechStepInfo("A|b,c:" + "x".repeat(80), "m|1", EngineNetwork.NONE, true)
        val key = MeetingPassFlow.forPlan(listOf("id|1"), List(30) { long }, PassPlan.WORDS)
        assertTrue(key.length <= MeetingValidator.MAX_TEXT)
        assertEquals(setOf("A_b_c_" + "x".repeat(34) + "/m_1@NONE@"), MeetingPassFlow.speechNames(key))
    }

    @Test fun `a failed pass after a possible charge keeps the flag and the flow for the view`() {
        meeting()
        val speech = ScriptedSpeech(listOf(cloudTimed)) { _, _, _, _ -> PartResult.Failed(FailureKind.SERVER_ERROR, Delivery.MAYBE_PROCESSED, "It broke") }
        val hooked = object : MeetingSpeech by speech {
            override var onBilledSend: () -> Unit = {}
            override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult { onBilledSend(); return speech.part(pcm, chunk, wantTimes, subset) }
        }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), hooked)) as PassResult.Failed
        assertTrue(result.maybeCharged)
        val record = meetings.getMeeting("m1", 0)!!
        assertEquals(MeetingStatus.FAILED, record.status); assertTrue(record.pending!!.maybeBilled); assertNotNull(record.pending!!.flow)
    }

    // ---- the phone speech model loads once per pass ----

    /** What a fake phone loader saw: model loads by the session, loads a part made on its own, and the wake lock of the session. */
    private class PhoneLoads {
        val sessionLoads = java.util.concurrent.atomic.AtomicInteger(); val ownLoads = java.util.concurrent.atomic.AtomicInteger()
        val wake = FakeWake(); val decodes = java.util.concurrent.atomic.AtomicInteger()
        /** True while the model of a session is in memory (loaded and not yet closed). */
        val inMemory = java.util.concurrent.atomic.AtomicInteger()
        val transcriber = object : SpeechTranscriber {
            override fun close() { inMemory.decrementAndGet() }
            override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean): LocalTranscriber.Recognition {
                decodes.incrementAndGet()
                return if (wantTimes) LocalTranscriber.Recognition("hello there", "en", listOf("\u2581hello", "\u2581there"), floatArrayOf(1.5f, 2.0f), floatArrayOf(0.4f, 0.4f))
                else LocalTranscriber.Recognition("hello there", "en")
            }
        }
    }

    private fun phoneSpeech(loads: PhoneLoads, model: String = "phone-model"): RoutedMeetingSpeech {
        val engine = PhoneEngine(app, model, { 1 }) { _, _, _ -> loads.ownLoads.incrementAndGet(); loads.inMemory.incrementAndGet(); loads.transcriber }
        val route = StudioRoute(false, model, "p", steps = listOf(routeStep("This phone", engine, phone = true, model = model)), run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        return RoutedMeetingSpeech(route) { m, l -> PhoneEngine.openSession(app, m, l, loads.wake) { _, _ -> loads.sessionLoads.incrementAndGet(); loads.inMemory.incrementAndGet(); loads.transcriber } }
    }

    @Test fun `the routed meeting speech corrects with the dictionary of its route`() {
        val speech = RoutedMeetingSpeech(StudioRoute(false, "m", "p", vocabulary = listOf("Kavya | Kavia")))
        assertEquals("ask Kavya", speech.correct("ask Kavia"))
    }

    private fun runPlain(r: MeetingPassRunner, id: String = "m1") = runBlocking { r.runPlain(id) }

    @Test fun `a plain pass of five parts loads the phone model once and gives it back at the end`() {
        meeting(seconds = 150)
        val loads = PhoneLoads()
        val result = runPlain(runner(emptyList(), phoneSpeech(loads)))
        assertTrue(result is PassResult.Saved)
        assertEquals("five parts were decoded", 5, loads.decodes.get())
        assertEquals("one model load for the pass", 1, loads.sessionLoads.get()); assertEquals("no part loaded its own", 0, loads.ownLoads.get())
        assertEquals(1, loads.wake.acquires); assertEquals("the model is given back with its wake lock", 1, loads.wake.releases)
        assertEquals("nothing is left in memory", 0, loads.inMemory.get())
    }

    @Test fun `a words pass loads the phone model once, and it is given back before the result is returned`() {
        meeting(seconds = 60)
        val loads = PhoneLoads()
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), phoneSpeech(loads)))
        assertTrue(result is PassResult.Saved)
        assertEquals(1, loads.sessionLoads.get()); assertEquals(0, loads.ownLoads.get())
        assertTrue("every part asked the loaded model", loads.decodes.get() >= 2)
        assertEquals(1, loads.wake.releases); assertEquals(0, loads.inMemory.get())
    }

    @Test fun `words that come back without times restart in turn mode on the same loaded model`() {
        meeting(seconds = 60)
        val loads = PhoneLoads()
        // The model reports no tokens, so the words stage finds no times and the pass restarts in turn mode.
        val untimed = object : SpeechTranscriber {
            override fun close() { loads.inMemory.decrementAndGet() }
            override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean) = LocalTranscriber.Recognition("hello there", "en")
        }
        val engine = PhoneEngine(app, "phone-model", { 1 }) { _, _, _ -> loads.ownLoads.incrementAndGet(); untimed }
        val route = StudioRoute(false, "phone-model", "p", steps = listOf(routeStep("This phone", engine, phone = true, model = "phone-model")), run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        val speech = RoutedMeetingSpeech(route) { m, l -> PhoneEngine.openSession(app, m, l, loads.wake) { _, _ -> loads.sessionLoads.incrementAndGet(); loads.inMemory.incrementAndGet(); untimed } }
        val result = run(runner(listOf(speaker(FixedTurns(twoTurns, 2))), speech)) as PassResult.Saved
        assertEquals(PassMode.PHONE_TURNS, result.mode)
        assertEquals("the restart did not load again", 1, loads.sessionLoads.get()); assertEquals(0, loads.ownLoads.get())
        assertEquals(1, loads.wake.releases)
    }

    /** Records what happens in order: the speech flow's close, and the speaker step's call. */
    private class OrderSpeech(val events: MutableList<String>, private val inner: MeetingSpeech) : MeetingSpeech by inner {
        override fun close() { events += "speech.close"; inner.close() }
    }
    private class OrderTurns(val events: MutableList<String>, private val turns: List<SpeakerTurn>) : SpeakerEngine {
        override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
        override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome { events += "speaker"; return SpeakerOutcome.Turns(turns, 2) }
    }

    @Test fun `the speech flow is closed before the speaker step starts and again when the pass ends`() {
        meeting(seconds = 60)
        val events = mutableListOf<String>()
        val speech = OrderSpeech(events, ScriptedSpeech(listOf(phoneInfo)) { _, c, _, _ -> wordsFor(c, "x") })
        assertTrue(run(runner(listOf(speaker(OrderTurns(events, twoTurns))), speech)) is PassResult.Saved)
        assertEquals(listOf("speech.close", "speaker", "speech.close"), events)
    }

    @Test fun `a phone model that is already loaded is let go before the speaker model loads`() {
        meeting(seconds = 60)
        val loads = PhoneLoads(); val speech = phoneSpeech(loads)
        // A part that ran before the speaker step (a resumed pass, or any caller that warmed the flow) leaves the model loaded.
        runBlocking { speech.part(ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }, 0, true, Subset.TIMED) }
        assertEquals(1, loads.inMemory.get())
        var inMemoryAtSpeaker = -1
        val engine = object : SpeakerEngine {
            override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
            override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome { inMemoryAtSpeaker = loads.inMemory.get(); return SpeakerOutcome.Turns(twoTurns, 2) }
        }
        assertTrue(run(runner(listOf(speaker(engine)), speech)) is PassResult.Saved)
        assertEquals("the speech model was not in memory when the speaker step ran", 0, inMemoryAtSpeaker)
        assertEquals("the parts then loaded it again, once", 2, loads.sessionLoads.get())
    }

    @Test fun `the phone model is given back after a failed part`() {
        meeting(seconds = 150)
        val loads = PhoneLoads(); val real = phoneSpeech(loads); var n = 0
        val failing = object : MeetingSpeech by real {
            override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult =
                if (n++ == 2) PartResult.Failed(FailureKind.SERVER_ERROR, Delivery.NOT_SENT, "The model stopped.") else real.part(pcm, chunk, wantTimes, subset)
        }
        val result = runPlain(runner(emptyList(), failing))
        assertTrue(result is PassResult.Failed)
        assertEquals(2, loads.decodes.get()); assertEquals(1, loads.sessionLoads.get())
        assertEquals(1, loads.wake.releases); assertEquals(0, loads.inMemory.get())
    }

    @Test fun `the phone model is given back after a cancel, and a part that throws`() {
        for (cancel in listOf(true, false)) {
            meeting("m-$cancel", seconds = 150)
            val loads = PhoneLoads(); val real = phoneSpeech(loads); var n = 0
            val stopped = object : MeetingSpeech by real {
                override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset): PartResult {
                    if (n++ == 2) { if (cancel) throw CancellationException("stop") else throw IllegalStateException("boom") }
                    return real.part(pcm, chunk, wantTimes, subset)
                }
            }
            val outcome = try { runPlain(runner(emptyList(), stopped), "m-$cancel") } catch (_: CancellationException) { null }
            assertEquals(cancel, outcome == null)
            assertEquals("cancel=$cancel", 1, loads.sessionLoads.get())
            assertEquals("cancel=$cancel", 1, loads.wake.releases); assertEquals("cancel=$cancel", 0, loads.inMemory.get())
        }
    }

    @Test fun `a part that starts at a different phone model never reuses the held session`() {
        val events = mutableListOf<String>(); val sessionLoads = mutableMapOf<String, Int>(); val ownLoads = mutableMapOf<String, Int>()
        fun engine(model: String, works: Boolean) = PhoneEngine(app, model, { 1 }) { m, _, _ -> if (works) { ownLoads[m] = (ownLoads[m] ?: 0) + 1; LoadsTranscriber } else null }
        val steps = listOf(routeStep("Phone a", engine("model-a", false), phone = true, model = "model-a"), routeStep("Phone b", engine("model-b", true), phone = true, model = "model-b"))
        val route = StudioRoute(false, "m", "p", steps = steps, run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        val speech = RoutedMeetingSpeech(route) { m, l ->
            events += "open $m $l"
            val wake = object : WakeLockPort { override fun acquire() {}; override fun release() { events += "close $m" } }
            PhoneEngine.openSession(app, m, l, wake) { _, _ -> sessionLoads[m] = (sessionLoads[m] ?: 0) + 1; if (m == "model-b") LoadsTranscriber else null }
        }
        val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
        // Part 0 starts at the first step, whose model cannot load: the second step answers with a model of its own.
        repeat(3) { assertTrue(runBlocking { speech.part(pcm, it, false, Subset.ALL) } is PartResult.Text) }
        assertEquals(listOf("open model-a en", "close model-a", "open model-b en"), events)
        assertEquals("the second step's model loaded once for the session, and once on its own for the part that fell back", 1, sessionLoads["model-b"])
        assertEquals(1, ownLoads["model-b"])
        speech.close(); speech.close()
        assertEquals("closing twice gives it back once", listOf("open model-a en", "close model-a", "open model-b en", "close model-b"), events)
    }

    /** A flow of one phone step whose sessions are recorded, so a test can reach the held session's holder. */
    private fun phoneSpeechWithSessions(loads: PhoneLoads, sessions: MutableList<PhoneEngine.Session>): RoutedMeetingSpeech {
        val engine = PhoneEngine(app, "phone-model", { 1 }) { _, _, _ -> loads.ownLoads.incrementAndGet(); loads.inMemory.incrementAndGet(); loads.transcriber }
        val route = StudioRoute(false, "phone-model", "p", steps = listOf(routeStep("This phone", engine, phone = true, model = "phone-model")), run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        return RoutedMeetingSpeech(route) { m, l ->
            PhoneEngine.openSession(app, m, l, loads.wake) { _, _ -> loads.sessionLoads.incrementAndGet(); loads.inMemory.incrementAndGet(); loads.transcriber }?.also { sessions += it }
        }
    }

    @Test fun `a held session whose holder already ended is opened again, once, and the parts after it load nothing of their own`() {
        val loads = PhoneLoads(); val sessions = mutableListOf<PhoneEngine.Session>(); val speech = phoneSpeechWithSessions(loads, sessions)
        val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
        assertTrue(runBlocking { speech.part(pcm, 0, false, Subset.ALL) } is PartResult.Text)
        // Whatever ends the holder (a request whose key does not match closes it), the next part must not keep asking a dead holder.
        sessions.single().recognizer.closeNow()
        assertEquals(0, loads.inMemory.get())
        repeat(2) { assertTrue(runBlocking { speech.part(pcm, it + 1, false, Subset.ALL) } is PartResult.Text) }
        assertEquals("one load for the first session and one for the reopened one", 2, loads.sessionLoads.get())
        assertEquals("no part loaded a model of its own", 0, loads.ownLoads.get())
        assertEquals(2, sessions.size); assertEquals("the dead session was given back with its lock", 1, loads.wake.releases)
        speech.close()
        assertEquals(0, loads.inMemory.get()); assertEquals(loads.wake.acquires, loads.wake.releases)
    }

    @Test fun `a personal dictionary that changes during a pass costs one own load, then the model is held again`() {
        val loads = PhoneLoads(); val sessions = mutableListOf<PhoneEngine.Session>(); val speech = phoneSpeechWithSessions(loads, sessions)
        val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
        assertTrue(runBlocking { speech.part(pcm, 0, false, Subset.ALL) } is PartResult.Text)
        app.appPrefs().edit().putString(Dictionary.PREF_KEY, "Kubernetes").commit()
        // This part meets the mismatch: the held model is closed and the part loads its own for this one part.
        assertTrue(runBlocking { speech.part(pcm, 1, false, Subset.ALL) } is PartResult.Text)
        assertEquals(1, loads.ownLoads.get()); assertEquals("the mismatch closed the held model", 0, loads.inMemory.get())
        repeat(3) { assertTrue(runBlocking { speech.part(pcm, it + 2, false, Subset.ALL) } is PartResult.Text) }
        assertEquals("a second session was opened for the new dictionary", 2, loads.sessionLoads.get())
        assertEquals("the parts after the mismatch loaded nothing of their own", 1, loads.ownLoads.get())
        speech.close()
        assertEquals(0, loads.inMemory.get()); assertEquals(loads.wake.acquires, loads.wake.releases)
    }

    @Test fun `a held session that is still loaded is closed before a different phone model opens`() {
        val events = mutableListOf<String>()
        val steps = listOf("model-a", "model-b").map { m -> routeStep("Phone $m", PhoneEngine(app, m, { 1 }) { _, _, _ -> LoadsTranscriber }, phone = true, model = m) }
        val route = StudioRoute(false, "m", "p", steps = steps, run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        val speech = RoutedMeetingSpeech(route) { m, l ->
            events += "open $m $l"
            PhoneEngine.openSession(app, m, l, object : WakeLockPort { override fun acquire() {}; override fun release() { events += "close $m" } }) { _, _ -> LoadsTranscriber }
        }
        val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
        assertTrue(runBlocking { speech.part(pcm, 0, false, Subset.ALL) } is PartResult.Text)
        assertTrue(runBlocking { speech.part(pcm, 1, false, Subset.ALL) } is PartResult.Text)
        assertEquals("the same model is reused", listOf("open model-a en"), events)
        // The user was shown only the second step (the flow rule changed what a part may use): the next part starts at a model of its own.
        speech.restrictTo(setOf(PassModeChoice.keyName(speech.steps[1])))
        assertTrue(runBlocking { speech.part(pcm, 2, false, Subset.ALL) } is PartResult.Text)
        assertEquals(listOf("open model-a en", "close model-a", "open model-b en"), events)
        speech.close()
        assertEquals(listOf("open model-a en", "close model-a", "open model-b en", "close model-b"), events)
    }

    private object LoadsTranscriber : SpeechTranscriber {
        override fun close() {}
        override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean) = LocalTranscriber.Recognition("hello there", "en")
    }

    @Test fun `a flow with no phone step opens no session`() {
        var opened = 0
        val route = StudioRoute(false, "m", "p", steps = listOf(routeStep("Server", object : SpeechEngine {
            override val caps = EngineCaps(null, null, true, true, null, EngineNetwork.PRIVATE, wordTimes = true)
            override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline) = SpeechOutcome.Text("hi", "en", words = listOf(TimedWord("hi", 0, 400)))
        })), run = FlowRun(), cloudAllowed = true, languages = setOf("en"))
        val speech = RoutedMeetingSpeech(route) { _, _ -> opened++; null }
        assertTrue(runBlocking { speech.part(ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }, 0, true, Subset.TIMED) } is PartResult.Text)
        assertEquals(0, opened)
    }

    // ---- insights and truncation helpers ----

    @Test fun `insights ignore a meeting note`() {
        val now = java.time.Instant.parse("2026-11-18T12:00:00Z")
        val mine = TranscriptEntry("a", createdAt = now.toEpochMilli() - 60_000, text = "one two three", source = "studio", durationMs = 3_000)
        val meet = TranscriptEntry("b", createdAt = now.toEpochMilli() - 60_000, text = "lots of other people talking here today", source = "meeting", durationMs = 600_000)
        val stats = Insights.calculate(listOf(mine, meet), InsightGrain.WEEK, now, java.time.ZoneOffset.UTC)
        assertEquals(3L, stats.words); assertEquals(1, stats.takes); assertEquals(3_000L, stats.recordingMs)
        assertEquals(listOf("studio"), Insights.options(listOf(mine, meet)).sources)
        val card = WeeklyScorecard.calculate(listOf(mine, meet), now, java.time.ZoneOffset.UTC)
        assertEquals(3, card.words); assertEquals(1, card.sessions); assertEquals("a meeting is still a saved note", 2, card.totalNotes)
    }
}
