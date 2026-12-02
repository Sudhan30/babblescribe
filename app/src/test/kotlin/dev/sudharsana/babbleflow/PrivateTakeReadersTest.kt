package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Mid take, the Private session switch is already spent (privateSession=false) and only the take's own flag (takePrivate) is set. Every app-wide
 * reader must still treat the take as private until it finishes, and must stop once the result is READY. A reader that goes back to the switch fails here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateTakeReadersTest : PolishStylesFixture() {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val route = StudioRoute(false, "whisper-large-v3", "Fixture GPU", ServerConfig("https://speech.example", "whisper-large-v3", "auto", true, allowNoKey = true))
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
    @After fun clear() { RecordingRuntime.installForTest(null) }

    private fun controller(processor: StudioSpeechProcessor, mic: StudioViewModelTest.FakeMic): StudioController {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "readers-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        return main.own(StudioController(c, repo, { mic }, processor, { route }, { true })).also { RecordingRuntime.installForTest(it) }
    }
    private fun gate() {
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(speech, ""); SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m"); c.selectWriting(hosted)
    }
    private fun tools(): Triple<Boolean, Boolean, Boolean> = Triple(
        TidyRun.privateNow(false),
        TidyRun.plan(c, PolishStyles.LIGHT, false) is SamplePlan.Refused,
        TitleButtonRoute.capture(c, false) is TitleButtonRoute.Unavailable,
    )

    /** The Rewrite call reads the live take itself: a caller that passes privateTake=false is still refused a cloud connection. */
    private suspend fun rewriteRefused(): Boolean =
        runCatching { TranscriptRewrite.rewrite(c, "some words to rewrite", "clean", useServer = false, privateTake = false) }.exceptionOrNull()?.message == TextGate.refusal()
    /** A meeting pass started from the note screen reads the live take too, whatever the caller knows. */
    private fun meetingPassBlocked(): Boolean =
        MeetingPassRuntime.start(c, PassRequest("note-1"), visible = { true }, starter = {}) == MeetingPassRuntime.PRIVATE_SESSION
    private suspend fun more() = Pair(rewriteRefused(), meetingPassBlocked())

    @Test fun `the switch is spent mid take but every reader still sees a private take until it is ready`() = runTest(dispatcher) {
        gate()
        val mic = StudioViewModelTest.FakeMic(); val pending = CompletableDeferred<StudioText>(); var calls = 0
        val studio = controller(StudioSpeechProcessor { _, _ -> calls++; if (calls == 1) throw SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection") else pending.await() }, mic)
        assertEquals(Triple(false, false, false), tools())
        studio.privateSession(true); studio.start()
        // RECORDING: switch and take flag are both set.
        assertEquals(StudioPhase.RECORDING, studio.state.value.phase); assertEquals(Triple(true, true, true), tools()); assertEquals(Pair(true, true), more())
        mic.finish(CapturedAudio(TestPcm.speech1s())); runCurrent()
        // ERROR with Retry: switch spent, take still private.
        while (studio.state.value.phase == StudioPhase.PROCESSING) { delay(10); yield() }
        assertEquals(StudioPhase.ERROR, studio.state.value.phase); assertTrue(studio.state.value.retry)
        assertFalse(studio.state.value.privateSession); assertTrue(studio.state.value.takePrivate)
        assertEquals(Triple(true, true, true), tools()); assertEquals(Pair(true, true), more())
        // PROCESSING after the retry.
        studio.retry(); runCurrent()
        assertEquals(StudioPhase.PROCESSING, studio.state.value.phase)
        assertFalse(studio.state.value.privateSession); assertTrue(studio.state.value.takePrivate)
        assertEquals(Triple(true, true, true), tools()); assertEquals(Pair(true, true), more())
        // READY: the held private result no longer gates other notes.
        pending.complete(StudioText("words")); runCurrent()
        while (studio.state.value.phase == StudioPhase.PROCESSING) { delay(10); yield() }
        assertEquals(StudioPhase.READY, studio.state.value.phase); assertEquals(Triple(false, false, false), tools())
    }

    @Test fun `a keyboard take does not spend the switch`() = runTest(dispatcher) {
        val mic = StudioViewModelTest.FakeMic()
        val studio = controller(StudioSpeechProcessor { _, _ -> StudioText("x") }, mic)
        studio.privateSession(true); studio.start(ephemeral = true); studio.cancel()
        assertTrue("an ephemeral take leaves the switch on", studio.state.value.privateSession)
    }

    @Test fun `a refused recording start keeps the switch armed for the next try`() = runTest(dispatcher) {
        val studio = controller(StudioSpeechProcessor { _, _ -> StudioText("x") }, StudioViewModelTest.FakeMic())
        studio.privateSession(true); studio.start()
        assertEquals(StudioPhase.RECORDING, studio.state.value.phase)
        studio.startRefused(ForegroundStartRefused())
        assertEquals(StudioPhase.ERROR, studio.state.value.phase)
        assertTrue("a take that never began does not spend the switch", studio.state.value.privateSession)
        assertFalse(studio.state.value.takePrivate)
    }
}
