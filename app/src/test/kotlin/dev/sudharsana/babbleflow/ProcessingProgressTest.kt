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
class ProcessingProgressTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private lateinit var route:StudioRoute
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit;var cancelled=false
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {cancelled=true}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"progress-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore(File(c.cacheDir,"progress-${UUID.randomUUID()}"),AesHistoryCipher {key})
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.example/v1","model",allowNoKey=true)
        c.saveConnection(p,"");PolishFlows.choose(c,true,p.id,p.model)
        route=StudioRoute(false,"whisper-large-v3","Fixture GPU",automaticCleanup=CleanupRouting.capture(c))
    }
    /** [parts] full 30 second segments of audible 16 kHz audio, stored like a real take. */
    private fun take(parts:Int):CapturedAudio {
        val id=UUID.randomUUID().toString();store.create(id,16000)
        var record=store.get(id)
        repeat(parts) {record=store.append(id,TestPcm.speechMs(30_000))}
        return CapturedAudio(recording=store.get(id).copy(status="saved"),store=store)
    }
    private suspend fun settle(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
    }

    @Test fun chunkAndSectionProgressAdvanceInOrder()=runTest(dispatcher) {
        val mic=Mic();val chunkSeen=mutableListOf<Pair<Int,Int>>();val sectionSeen=mutableListOf<Triple<StudioStage,Int,Int>>()
        lateinit var controller:StudioController
        val words="word ".repeat(600)
        val total=FaithfulCleanup.sections(sequenceOf(words,words,words)).count()
        assertTrue(total>1)
        controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->
            controller.state.value.let {chunkSeen+=it.chunk to it.chunks};StudioText(words)},{route},{true},
            DictationCleaner {doc,_,_,_,progress->
                for(i in 1..total) {progress(i);controller.state.value.let {sectionSeen+=Triple(it.stage,it.section,it.sections)}}
                DictationCleanupResult("done","cleaned")
            }))
        controller.start(copyOnReady=true,fromOverlay=true);mic.done(take(3));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals(listOf(1 to 3,2 to 3,3 to 3),chunkSeen)
        assertEquals((1..total).map {Triple(StudioStage.CLEANING,it,total)},sectionSeen)
        controller.close()
    }

    @Test fun singleShortTakeHasOneChunk()=runTest(dispatcher) {
        val mic=Mic();var seen=0 to 0
        lateinit var controller:StudioController
        controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->controller.state.value.let {seen=it.chunk to it.chunks};StudioText("hello")},{route},{true},
            DictationCleaner {_,_,_,_,_->DictationCleanupResult("Hello.","cleaned")}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(1 to 1,seen);assertEquals(StudioPhase.READY,controller.state.value.phase);controller.close()
    }

    @Test fun cancellingProcessingKeepsTheSavedRecordingForRetry()=runTest(dispatcher) {
        val mic=Mic();val pending=CompletableDeferred<StudioText>()
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->pending.await()},{route},{true},DictationCleaner {_,_,_,_,_->DictationCleanupResult("x","cleaned")}))
        controller.start(copyOnReady=true,fromOverlay=true);val captured=take(2);mic.done(captured);runCurrent()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.cancel();pending.complete(StudioText("late"));runCurrent()
        assertEquals(StudioPhase.IDLE,controller.state.value.phase)
        // Cancel writes its note off the caller's thread.
        awaitTrue("the cancel's note",seen={store.get(captured.recording!!.id).message}) {store.get(captured.recording!!.id).message.isNotEmpty()}
        val kept=store.get(captured.recording!!.id)
        assertEquals("saved",kept.status);assertTrue(kept.message.contains("original audio kept"));assertEquals(2,kept.chunks)
        assertEquals(2,store.pcm(kept).count());assertTrue(history.entries().isEmpty());controller.close()
    }

    @Test fun cancellingWhileTheTakeIsStillBeingFinalizedDoesNotDiscardIt()=runTest(dispatcher) {
        val mic=Mic()
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("x")},{route},{true}))
        controller.start(copyOnReady=true,fromOverlay=true);controller.stop()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.cancel()
        assertFalse("Stop already ended capture; cancel must not discard the recording",mic.cancelled)
        assertEquals(StudioPhase.IDLE,controller.state.value.phase);controller.close()
    }

    @Test fun cancellingWhileStillRecordingStillDiscardsCapture()=runTest(dispatcher) {
        val mic=Mic()
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("x")},{route},{true}))
        controller.start(fromOverlay=true);controller.cancel()
        assertTrue(mic.cancelled);controller.close()
    }
}
