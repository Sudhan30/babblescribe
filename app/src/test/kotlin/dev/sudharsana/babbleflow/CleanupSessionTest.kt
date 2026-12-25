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
class CleanupSessionTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var route:StudioRoute
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }
    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"cleanup-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        c.saveConnection(p,"");PolishFlows.choose(c,true,p.id,p.model)
        route=StudioRoute(false,"whisper-large-v3","Fixture GPU",automaticCleanup=CleanupRouting.capture(c))
    }
    private fun pcm()=CapturedAudio(TestPcm.speech1s())
    private suspend fun ready(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
        assertEquals(controller.state.value.message,StudioPhase.READY,controller.state.value.phase)
    }
    @Test fun cleanupRunsAfterAllRecognitionAndStatsKeepOriginalWords()=runTest(dispatcher) {
        val mic=Mic();var calls=0
        val raw="um hello வணக்கம் at seven"
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->calls++;StudioText(raw)}, {route},{true},
            DictationCleaner {doc,_,_,_,_->assertEquals(listOf(raw),doc.parts().toList());DictationCleanupResult("Hello வணக்கம் at seven.","cleaned",model="fixture")}))
        controller.start(copyOnReady=true);mic.done(pcm());runCurrent();ready(controller)
        assertEquals(1,calls);assertEquals("Hello வணக்கம் at seven.",controller.consumeClipboardText());assertNull(controller.consumeClipboardText())
        val saved=history.entries().single();assertEquals(5,saved.words);assertEquals(raw,saved.original);assertEquals("cleaned",saved.cleanupOutcome)
        controller.close()
    }
    @Test fun fallbackNotifiesAndRetryUsesOnlyRawTextWithoutReplayingClipboardOrSpeech()=runTest(dispatcher) {
        val mic=Mic();var speech=0;var clean=0
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->speech++;StudioText("um hello world")},{route},{true},
            DictationCleaner {doc,_,_,_,_->clean++;if(clean==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable · original words kept") else DictationCleanupResult("Hello world.","cleaned")}))
        controller.start(copyOnReady=true);mic.done(pcm());runCurrent();ready(controller)
        assertEquals("um hello world",controller.consumeClipboardText());controller.clipboardFinished(true)
        assertTrue(controller.state.value.message.contains("polishing unavailable"));assertTrue(controller.state.value.cleanupRetry)
        controller.retryCleanup();runCurrent();ready(controller)
        assertEquals(1,speech);assertEquals(2,clean);assertNull(controller.consumeClipboardText());assertEquals("Hello world.",controller.state.value.text?.text)
        assertEquals(1,history.entries().size);assertEquals(3,history.entries().single().words);controller.close()
    }
    @Test fun fillerOnlyNeverSavesOrOffersClipboardAndCancellationPreventsLateResult()=runTest(dispatcher) {
        val mic=Mic()
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("um ah")},{route},{true},
            DictationCleaner {_,_,_,_,_->DictationCleanupResult("","empty")}))
        controller.start(copyOnReady=true);mic.done(pcm());runCurrent();ready(controller)
        assertTrue(history.entries().isEmpty());assertNull(controller.consumeClipboardText());assertEquals("empty",controller.state.value.text?.cleanupOutcome)
        controller.close()
        val pending=CompletableDeferred<DictationCleanupResult>();val second=Mic()
        val stopped=main.own(StudioController(c,history,{second},StudioSpeechProcessor {_,_->StudioText("secret thought")},{route},{true},DictationCleaner {_,_,_,_,_->pending.await()}))
        stopped.start(copyOnReady=true);second.done(pcm());runCurrent()
        while(stopped.state.value.stage!=StudioStage.CLEANING) {delay(10);yield()}
        stopped.cancel();pending.complete(DictationCleanupResult("Secret thought.","cleaned"));runCurrent()
        assertEquals(StudioPhase.IDLE,stopped.state.value.phase);assertNull(stopped.consumeClipboardText());assertTrue(history.entries().isEmpty());stopped.close()
    }
    @Test fun aPrivateSessionNeverPolishesThroughACloudConnection()=runTest(dispatcher) {
        val cloud=ProviderProfile("hosted","Hosted","text","chat","https://hosted.example/v1","m",allowNoKey=true)
        c.saveConnection(cloud,"");PolishFlows.choose(c,true,"hosted","m")
        val mic=Mic();var calls=0
        val hostedRoute=StudioRoute(false,"whisper-large-v3","Fixture GPU",automaticCleanup=CleanupRouting.capture(c))
        assertNotNull(hostedRoute.automaticCleanup)
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("um private thought")},{hostedRoute},{true},
            DictationCleaner {_,_,_,_,_->calls++;DictationCleanupResult("never","cleaned")}))
        controller.privateSession(true);controller.start();mic.done(pcm());runCurrent();ready(controller)
        assertEquals(0,calls)
        assertEquals("um private thought",controller.state.value.text?.text)
        assertEquals(CleanupRouting.CLOUD_OFF_NOTICE,controller.state.value.message)
        assertFalse(controller.state.value.cleanupRetry)
    }
    @Test fun polishingAgainAndSavingWithHistoryOnKeepsTheAudio()=runTest(dispatcher) {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        val mic=Mic();var calls=0
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(File(c.cacheDir,"kept-polish-${UUID.randomUUID()}"),AesHistoryCipher {key})
        store.create("kept-take",16000);store.append("kept-take",pcm().pcm)
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->c.appPrefs().edit().putBoolean("save_history",false).commit();StudioText("um hello world")},{route},{true},DictationCleaner {doc,_,_,_,_->
            if(++calls==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult("Hello world.","cleaned")
        },bookkeeping=Dispatchers.Unconfined))
        controller.start();mic.done(CapturedAudio(recording=store.get("kept-take"),store=store));runCurrent();ready(controller)
        assertEquals(VoiceRecording.DISCARDED,store.get("kept-take").status)
        c.appPrefs().edit().putBoolean("save_history",true).commit()
        controller.retryCleanup();runCurrent();ready(controller)
        controller.cancel();runCurrent()
        assertTrue(store.exists("kept-take"));assertEquals("complete",store.get("kept-take").status)
        controller.close()
    }
    @Test fun privateSessionDiscardsAudioButKeepsEncryptedTextUntilCleanupRetryAndClose()=runTest(dispatcher) {
        val mic=Mic();var calls=0
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(File(c.cacheDir,"private-cleanup-${UUID.randomUUID()}"),AesHistoryCipher {key})
        store.create("private-take",16000);store.append("private-take",pcm().pcm)
        val controller=main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("um private thought")},{route},{true},DictationCleaner {doc,_,_,_,_->
            calls++;assertEquals("um private thought",doc.preview(true))
            if(calls==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult("Private thought.","cleaned")
        },bookkeeping=Dispatchers.Unconfined))
        controller.privateSession(true);controller.start();mic.done(CapturedAudio(recording=store.get("private-take"),store=store,temporary=true));runCurrent();ready(controller)
        // The bookkeeping after READY runs on the unconfined dispatcher given above, so it has already run when READY shows: no waiting.
        assertFalse(File(store.root,"private-take/audio-0").exists());assertTrue(File(store.root,"private-take/text-0").exists())
        controller.retryCleanup();runCurrent();ready(controller);assertEquals(2,calls);assertTrue(history.entries().isEmpty())
        controller.close();assertFalse(File(store.root,"private-take").exists());store.root.deleteRecursively()
    }
}
