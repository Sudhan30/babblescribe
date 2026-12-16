package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassLocaleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = MeetingTestSupport.key()
    private lateinit var recordings: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private lateinit var repo: TranscriptRepository

    @Before fun setup() {
        recordings = MeetingTestSupport.library()
        meetings = MeetingTestSupport.meetings(app)
        repo = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
    }

    @After fun tearDown() {
        TranscriptRepository.resetForTest()
    }

    @Test @Config(qualifiers = "it") fun `every MeetingPass constant maps to its Italian resource`() {
        val pairs = listOf(
            MeetingPassRunner.ALREADY_FINDING to R.string.meeting_pass_already_finding,
            MeetingPassRunner.GONE to R.string.meeting_pass_gone,
            MeetingPassRunner.NOT_CLOSED to R.string.meeting_pass_not_closed,
            MeetingPassRunner.STOPPED to R.string.meeting_pass_stopped,
            MeetingPassRunner.UNEXPECTED to R.string.meeting_pass_unexpected,
            MeetingPassRunner.NO_SPEECH to R.string.meeting_pass_no_speech,
            MeetingPassRunner.NO_SPEAKERS to R.string.meeting_pass_no_speakers,
            MeetingPassRunner.NO_TIMES_BILLED to R.string.meeting_pass_no_times_billed,
            MeetingPassRunner.TOO_MANY_TURNS to R.string.meeting_pass_too_many_turns,
            MeetingPassRunner.NOT_SAVED to R.string.meeting_pass_not_saved,
            MeetingPassRuntime.FLOW_CHANGED to R.string.meeting_pass_flow_changed,
            MeetingPassRuntime.NEEDS_CONFIRM to R.string.meeting_pass_needs_confirm,
        )
        for ((constant, resId) in pairs) {
            val localized = UserText.show(app, constant)
            assertEquals(app.getString(resId), localized)
            assertNotEquals("Expected Italian localization for $constant", constant, localized)
        }
    }

    @Test fun `failed pass with Gemini MAX_TOKENS note shows FailureKind wording and hides raw note`() = runBlocking {
        MeetingTestSupport.record(recordings, "m1", "saved", 60)
        meetings.putMeeting(MeetingRecord("m1", MeetingStatus.RECORDED, updatedAt = 1), 0)
        val rawNote = "Gemini stopped before it finished (MAX_TOKENS)"
        val phoneInfo = SpeechStepInfo("This phone", "parakeet", EngineNetwork.NONE, wordTimes = true)
        val speech = object : MeetingSpeech {
            override val steps = listOf(phoneInfo)
            override val runId = "run-1"
            override var onBilledSend: () -> Unit = {}
            override suspend fun part(pcm: ByteArray, chunk: Int, wantTimes: Boolean, subset: Subset) =
                PartResult.Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.NOT_SENT, rawNote)
            override fun restart() {}
            override fun trace() = emptyList<SpeechStepRow>()
        }
        val speaker = SpeakerRouteStep(
            FlowStep(PHONE_TARGET, true, addedAt = 0, id = "phone-speakers", model = SPEAKER_PACK_MODEL_ID),
            "This phone",
            SPEAKER_PACK_MODEL_ID,
            object : SpeakerEngine {
                override val caps = SpeakerCaps(EngineNetwork.NONE, 28_800, null, allInOne = false)
                override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline) =
                    SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 30_000)), 1)
            },
        )
        val runner = MeetingPassRunner(
            PassDeps(
                recordings = recordings,
                meetings = meetings,
                notes = RepositoryNotes(repo),
                speakerSteps = { listOf(speaker) },
                speakerRoute = { SpeakerRoute({ true }, { true }, { false }, { true }) },
                speech = { speech },
                epoch = { 0L },
                hasSpeech = { true },
                peak = { 1000 },
            ),
        )
        val result = runner.run(PassRequest("m1")) as PassResult.Failed
        val expected = Problems.speech(FailureKind.DEADLINE_OR_BAD_RESPONSE)
        assertEquals(expected, result.message)
        assertFalse(result.message.contains("MAX_TOKENS"))
        assertFalse(result.message.contains("Gemini"))
        val stored = meetings.getMeeting("m1", 0)!!.pending?.failure.orEmpty()
        assertEquals(expected, stored)
        assertFalse(stored.contains("MAX_TOKENS"))
    }
}
