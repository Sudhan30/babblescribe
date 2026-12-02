package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StudioFlowControllerTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"flow-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore(File(c.cacheDir,"flow-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun take(parts:Int):CapturedAudio {
        val id=UUID.randomUUID().toString();store.create(id,16000)
        repeat(parts) {store.append(id,TestPcm.speechMs(30_000))}
        return CapturedAudio(recording=store.get(id).copy(status="saved"),store=store)
    }
    private suspend fun settle(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
    }
    private fun route(vararg engines:SpeechEngine)=StudioRoute(false,"m","First",steps=engines.mapIndexed {i,e->
        RouteStep(FlowStep("s$i",addedAt=1),"Step $i","model-$i",e)},run=FlowRun())

    private class UsageProbe:UsageSink {
        val rows=mutableListOf<UsageCall>();val privates=mutableListOf<PrivateUsage>()
        @Synchronized override fun record(call:UsageCall) {rows+=call}
        @Synchronized override fun recordPrivate(usage:PrivateUsage) {privates+=usage}
    }
    /** The engine runs off the test dispatcher, so wait on the real clock until the take is done. */
    private fun TestScope.untilReady(controller:StudioController) {
        repeat(500) {runCurrent();if(controller.state.value.phase==StudioPhase.READY)return;Thread.sleep(10)}
        fail("take did not finish: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    @Test fun recoverRefusesUnderPrivateSessionAndTouchesNothing()=runTest(dispatcher) {
        val probe=UsageProbe();val engine=FakeEngine {SpeechOutcome.Text("part",null)};val r=route(engine)
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c,FlowExecutor(sink=probe)),{r},{true}))
        controller.privateSession(true)
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,store)
        val record=take(1).recording!!;val before=store.get(record.id)
        controller.recover(record);runCurrent();Thread.sleep(100);runCurrent()
        assertEquals(StudioController.PRIVATE_RECOVER_MESSAGE,controller.state.value.message);assertTrue(controller.state.value.message.length<90)
        assertEquals(StudioPhase.IDLE,controller.state.value.phase);assertTrue("Private session stays on",controller.state.value.privateSession)
        assertEquals(0,engine.calls);assertTrue(probe.rows.isEmpty()&&probe.privates.isEmpty());assertEquals(0,history.entries().size)
        assertEquals("the recording is untouched",before,store.get(record.id))
        controller.close()
    }
    @Test fun recoverWithPrivateSessionOffSavesTheNoteAndWritesANormalUsageRow()=runTest(dispatcher) {
        val probe=UsageProbe();val engine=FakeEngine {SpeechOutcome.Text("part",null)};val r=route(engine)
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c,FlowExecutor(sink=probe)),{r},{true}))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,store)
        controller.recover(take(1).recording!!);untilReady(controller)
        assertNotNull(controller.state.value.entryId);assertEquals(1,history.entries().size)
        assertEquals(1,probe.rows.size);assertTrue(probe.privates.isEmpty());assertFalse(controller.state.value.privateSession)
        controller.close()
    }
    @Test fun privateSessionStaysOnAfterRecover()=runTest(dispatcher) {
        val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c),{r},{true}))
        controller.privateSession(true)
        controller.recover(take(1).recording!!);runCurrent()
        assertTrue(controller.state.value.privateSession)
        controller.close()
    }
    @Test fun retryNeverCallsAnEngineForACachedChunk()=runTest(dispatcher) {
        val mic=Mic();var failChunkThree=true
        val engine=FakeEngine { if(it==2 && failChunkThree)failed(FailureKind.SERVER_ERROR,note="Transcription server returned HTTP 503") else SpeechOutcome.Text("part $it",null) }
        val r=route(engine)
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true}))
        controller.start();mic.done(take(3));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        assertEquals(Problems.speech(FailureKind.SERVER_ERROR),controller.state.value.message);assertEquals(3,engine.calls)
        failChunkThree=false;controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(4,engine.calls)
        controller.close()
    }
    @Test fun changedFlowFingerprintBlocksRetry()=runTest(dispatcher) {
        val mic=Mic();var current=route(FakeEngine {failed(FailureKind.SERVER_ERROR)}).copy(fingerprint="one")
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{current},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertTrue(controller.state.value.retry)
        current=current.copy(fingerprint="two");controller.retry();runCurrent()
        assertFalse(controller.state.value.retry);assertTrue(controller.state.value.message.contains("changed"));controller.close()
    }
    @Test fun historyEntryCarriesTheTraceAndTheProducingStep()=runTest(dispatcher) {
        val mic=Mic();val down=FakeEngine {failed(FailureKind.OFFLINE,note="down")};val up=FakeEngine()
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{route(down,up)},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        val entry=history.entries().single()
        assertEquals("Step 1",entry.provider);assertEquals("model-1",entry.model)
        assertEquals(listOf("failed","ok"),entry.speechSteps.map {it.outcome});assertEquals("OFFLINE",entry.speechSteps[0].failure)
        controller.close()
    }
    @Test fun privateTakeKeepsNoTraceAndNoHistory()=runTest(dispatcher) {
        val mic=Mic();val r=route(FakeEngine())
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true}))
        controller.privateSession(true);controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertTrue(history.entries().isEmpty());assertTrue(r.run!!.trace().isEmpty());controller.close()
    }
    @Test fun allFailedSurfacesTheNoteAndKeepsRetry()=runTest(dispatcher) {
        val mic=Mic()
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{route(FakeEngine {failed(FailureKind.OFFLINE,note="Unable to resolve host")},FakeEngine {failed(FailureKind.KEY_REJECTED,note="Server rejected the pairing token")})},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(Problems.speech(FailureKind.KEY_REJECTED,"Step 1: Server rejected the pairing token"),controller.state.value.message);assertEquals(FailureKind.KEY_REJECTED,controller.state.value.failure?.kind);assertTrue(controller.state.value.retry);controller.close()
    }
}
