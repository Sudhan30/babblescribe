package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** onphone-speed S1a: the controller's per take marks. Nothing is stored; the finished record is handed to a probe. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class TakeTimingsTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private var clock=1_000L
    private val records=mutableListOf<TakeTimings>()
    private val facts=EngineFacts(loadMs=320,warm=false,threads=2)
    private val plain=StudioRoute(false,"m","This phone")
    private val polishing=plain.copy(automaticCleanup=DictationCleanupRoute(onPhone=true))
    private class Mic:StudioAudioSource {
        private var done:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
        fun finish(data:CapturedAudio) {done!!(data)}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"timings-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore(File(c.cacheDir,"timings-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private val speech=StudioSpeechProcessor {_,_->clock+=700;StudioText("hello world",engine=facts)}
    private val cleaner=DictationCleaner {_,_,_,_,_->clock+=2_500;DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)}
    private fun controller(route:StudioRoute,mic:Mic,processor:StudioSpeechProcessor=speech)=
        main.own(StudioController(c,history,{mic},processor,{route},{true},cleaner,overrideRoute={route},now={clock},takeTimings={records+=it}))
    private suspend fun settle(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
    }
    private fun TestScope.untilReady(controller:StudioController) {
        repeat(500) {runCurrent();if(controller.state.value.phase==StudioPhase.READY)return;Thread.sleep(10)}
        fail("take did not finish: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    private fun recording():VoiceRecording {
        val id=UUID.randomUUID().toString();store.create(id,16000);store.append(id,TestPcm.speechMs(1_000))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,store)
        return store.get(id).copy(status="saved")
    }

    @Test fun `the three marks are set in order from the controller clock and the first piece engine rides along`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(polishing,mic)
        controller.start();clock=5_000;controller.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        val t=records.single()
        assertEquals(5_000,t.stopAt);assertEquals(5_700L,t.speechDoneAt);assertEquals(8_200L,t.readyAt)
        assertEquals(700L,t.stopToSpeechMs);assertEquals(3_200L,t.stopToReadyMs);assertEquals(facts,t.engine)
        controller.close()
    }
    @Test fun `speech done equals READY when polishing is off`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(plain,mic)
        controller.start();clock=5_000;controller.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        val t=records.single()
        assertEquals(5_700L,t.speechDoneAt);assertEquals(t.speechDoneAt,t.readyAt);assertEquals(t.stopToSpeechMs,t.stopToReadyMs)
        controller.close()
    }
    @Test fun `a private take creates no record`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(polishing,mic)
        controller.privateSession(true);controller.start();controller.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertTrue(records.isEmpty())
        controller.close()
    }
    @Test fun `a stop the user did not ask for creates no record`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(polishing,mic)
        controller.start();controller.stop(measured=false);mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertTrue(records.isEmpty())
        controller.close()
    }
    @Test fun `Transcribe again and a plain recover create no record`()=runTest(dispatcher) {
        val controller=controller(polishing,Mic())
        controller.recover(recording(),RouteOverride(null));untilReady(controller)
        assertTrue("Transcribe again",records.isEmpty())
        controller.cancel()
        controller.recover(recording());untilReady(controller)
        assertTrue("recover",records.isEmpty())
        controller.close()
    }
    @Test fun `a retry creates no record, even after a measured take that failed`()=runTest(dispatcher) {
        val mic=Mic();var calls=0
        val controller=controller(polishing,mic,StudioSpeechProcessor {_,_->if(calls++==0)error("busy");clock+=700;StudioText("hello world",engine=facts)})
        controller.start();controller.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(2,calls);assertTrue(records.isEmpty())
        controller.close()
    }
    @Test fun `a cancelled take creates no record`()=runTest(dispatcher) {
        val pending=CompletableDeferred<StudioText>();val mic=Mic()
        val controller=controller(polishing,mic,StudioSpeechProcessor {_,_->pending.await()})
        controller.start();controller.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));runCurrent()
        controller.cancel();pending.complete(StudioText("late"));advanceUntilIdle()
        assertEquals(StudioPhase.IDLE,controller.state.value.phase);assertTrue(records.isEmpty())
        controller.close()
    }
    @Test fun `a take after a cancelled one is measured again`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(plain,mic)
        controller.start();controller.stop();controller.cancel()
        val next=Mic();val second=controller(plain,next)
        second.start();clock=9_000;second.stop();next.finish(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(second)
        assertEquals(9_000L,records.single().stopAt)
        controller.close();second.close()
    }
    @Test fun `RoutedSpeech hands the engine facts of a This phone answer back and a cloud answer has none`()=runBlocking {
        val phone=FakeEngine {SpeechOutcome.Text("hi there",null,engine=facts)};val cloud=FakeEngine {SpeechOutcome.Text("hi there",null)}
        fun route(e:SpeechEngine)=StudioRoute(false,"m","First",steps=listOf(RouteStep(FlowStep("s0",addedAt=1),"Step","model",e)),run=FlowRun())
        assertEquals(facts,RoutedSpeech(c).transcribe(CapturedAudio(TestPcm.speech1s()),route(phone)).engine)
        assertNull(RoutedSpeech(c).transcribe(CapturedAudio(TestPcm.speech1s()),route(cloud)).engine)
    }
    @Test fun `the records hold durations and facts only`() {
        fun names(k:Class<*>)=k.declaredFields.filter {!it.isSynthetic}.map {it.name}.filter {n->n.all {it.isLetter()}}.toSet()
        assertEquals(setOf("stopAt","speechDoneAt","readyAt","engine"),names(TakeTimings::class.java))
        assertEquals(setOf("loadMs","warm","threads"),names(EngineFacts::class.java))
    }
}
