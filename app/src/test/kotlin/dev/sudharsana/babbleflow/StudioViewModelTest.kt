package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StudioViewModelTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val audio=CapturedAudio(TestPcm.speech1s())
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    class FakeMic:StudioAudioSource {
        var started=false;var cancelled=false;private var complete:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {started=true;complete=onComplete;onLevel(.5f,1000)}
        override fun stop() {}
        override fun cancel() {cancelled=true}
        fun finish(data:CapturedAudio) {complete!!(data)}
    }
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"studio-test-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @Test fun `record and transcribe work without accessibility and save once with language metadata`()=runTest(dispatcher) {
        assertNull(DictationOverlayService.instance)
        // The audio buffer is wiped after READY, in the bookkeeping job. It runs on the unconfined dispatcher here, so it has already run when READY shows: no waiting.
        val mic=FakeMic();val vm=main.own(StudioViewModel(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Hello வணக்கம்",language="en")},{route},{true},bookkeeping=Dispatchers.Unconfined),true))
        vm.start();assertTrue(mic.started);assertEquals(StudioPhase.RECORDING,vm.state.value.phase)
        vm.stop();mic.finish(audio);runCurrent();advanceUntilIdle()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals(StudioPhase.READY,vm.state.value.phase)
        val saved=repo.entries().single();assertEquals(setOf("en","ta"),saved.languages);assertEquals(1000,saved.durationMs);assertEquals(2,saved.words)
        assertNotNull(vm.state.value.entryId);assertEquals(0,audio.pcm.sumOf {kotlin.math.abs(it.toInt())})
        vm.cancel()
    }
    @Test fun `microphone denial stops before capture or network`()=runTest(dispatcher) {
        val mic=FakeMic();var calls=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->calls++;StudioText("x")},{route},{false}))
        vm.start();assertFalse(mic.started);assertEquals(0,calls);assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertTrue(repo.entries().isEmpty())
    }
    @Test fun `private recording returns copyable text without history or stats`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("A private thought")},{route},{true}))
        vm.privateSession(true);vm.start();mic.finish(audio);runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals("A private thought",vm.state.value.text?.text);assertNull(vm.state.value.entryId);assertTrue(repo.entries().isEmpty());vm.cancel()
    }
    @Test fun `clear history while speech is pending prevents result from reappearing`()=runTest(dispatcher) {
        val pending=CompletableDeferred<StudioText>();val mic=FakeMic()
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->pending.await()},{route},{true}))
        vm.start();mic.finish(audio);runCurrent();repo.clear();pending.complete(StudioText("After a clear"));runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals(StudioPhase.READY,vm.state.value.phase);assertNull(vm.state.value.entryId);assertTrue(repo.entries().isEmpty());vm.cancel()
    }
    @Test fun `cancelling a pending transcription discards it without late persistence`()=runTest(dispatcher) {
        val pending=CompletableDeferred<StudioText>();val mic=FakeMic()
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->pending.await()},{route},{true}))
        vm.start();mic.finish(audio);runCurrent();vm.cancel();pending.complete(StudioText("Must not be saved"));advanceUntilIdle()
        assertEquals(StudioPhase.IDLE,vm.state.value.phase);assertNull(vm.state.value.text);assertTrue(repo.entries().isEmpty())
    }
    @Test fun `failed transcription retries captured audio without recording again or changing providers`()=runTest(dispatcher) {
        val mic=FakeMic();var requests=0;var current=route
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,r->assertEquals(route,r);if(requests++==0)error("GPU busy");StudioText("Recovered words")},{current},{true}))
        vm.start();mic.finish(audio);runCurrent();while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()};assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertTrue(vm.state.value.retry)
        vm.retry();runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals(StudioPhase.READY,vm.state.value.phase);assertEquals(2,requests);assertEquals(1,repo.entries().size);vm.cancel()
    }
    private suspend fun TestScope.settle(vm:StudioViewModel) {runCurrent();while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}}
    @Test fun `overlay retry reuses the captured audio with no new recording and one more call`()=runTest(dispatcher) {
        val mic=FakeMic();var captures=0;var requests=0
        val vm=main.own(StudioViewModel(app,repo,{captures++;mic},StudioSpeechProcessor {_,_->if(requests++==0)throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection");StudioText("Recovered")},{route},{true}))
        vm.start();mic.finish(audio);settle(vm)
        val failed=vm.state.value;assertEquals(StudioPhase.ERROR,failed.phase);assertEquals(FailureKind.OFFLINE,failed.failure?.kind);assertEquals(Delivery.NOT_SENT,failed.failure?.delivery)
        assertTrue(vm.retrySafely(failed.sessionId));settle(vm)
        assertEquals(StudioPhase.READY,vm.state.value.phase);assertEquals(1,captures);assertEquals(2,requests);assertNull(vm.state.value.failure);assertEquals(1,repo.entries().size)
        // A finished session cannot be retried again: no third call, no second history entry.
        assertFalse(vm.retrySafely(failed.sessionId));runCurrent();assertEquals(2,requests);assertEquals(1,repo.entries().size);vm.cancel()
    }
    @Test fun `overlay retry is refused when the provider may already have processed the audio`()=runTest(dispatcher) {
        for(kind in listOf(FailureKind.DEADLINE_OR_BAD_RESPONSE,FailureKind.SERVER_ERROR)) {
            val mic=FakeMic();var requests=0;val audio=CapturedAudio(TestPcm.speech1s())
            val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->requests++;throw SpeechFailed(kind,Delivery.MAYBE_PROCESSED,"dropped")},{route},{true}))
            vm.start();mic.finish(audio);settle(vm)
            assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertTrue(vm.state.value.retry)
            assertFalse(vm.retrySafely(vm.state.value.sessionId));runCurrent()
            assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertEquals("$kind",1,requests);vm.cancel()
        }
    }
    @Test fun `overlay retry is refused for an unknown failure or another session`()=runTest(dispatcher) {
        val mic=FakeMic();var requests=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->requests++;error("GPU busy")},{route},{true}))
        vm.start();mic.finish(audio);settle(vm)
        assertNull(vm.state.value.failure?.kind);assertFalse(vm.retrySafely(vm.state.value.sessionId));assertEquals(1,requests)
        val offline=main.own(StudioViewModel(app,repo,{FakeMic().also {m->mic2=m}},StudioSpeechProcessor {_,_->requests++;throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection")},{route},{true}))
        offline.start();mic2!!.finish(audio);settle(offline)
        assertFalse(offline.retrySafely("another-session"));assertEquals(2,requests);offline.cancel();vm.cancel()
    }
    private var mic2:FakeMic?=null
    @Test fun `a setup error after a finished take carries nothing of that take`()=runTest(dispatcher) {
        val mic=FakeMic();var granted=true
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Old words")},{route},{granted}))
        vm.start();mic.finish(audio);settle(vm)
        val old=vm.state.value;assertEquals(StudioPhase.READY,old.phase);assertNotNull(old.text);assertNotNull(old.entryId)
        granted=false;vm.start()
        val s=vm.state.value
        assertEquals(StudioPhase.ERROR,s.phase);assertNull(s.text);assertNull(s.entryId);assertNotEquals(old.sessionId,s.sessionId);assertEquals(StudioFault.MIC_PERMISSION,s.failure?.fault)
        val actions=OverlayErrors.classify(s,ErrorFacts(hasText=s.text?.text?.isNotBlank()==true,textSaved=s.entryId!=null), overlayTestText).actions
        assertFalse(ErrorAction.COPY in actions);assertFalse(ErrorAction.OPEN in actions)
        // The old session id can no longer dismiss or retry the new error, and the old take is not offered for retry.
        assertFalse(vm.retrySafely(old.sessionId));vm.dismissError(old.sessionId);assertEquals(StudioPhase.ERROR,vm.state.value.phase)
        vm.cancel()
    }
    @Test fun `dismissing an error clears it and leaves a newer session alone`()=runTest(dispatcher) {
        val mic=FakeMic()
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection")},{route},{true}))
        vm.start();mic.finish(audio);settle(vm)
        val id=vm.state.value.sessionId;assertEquals(StudioPhase.ERROR,vm.state.value.phase)
        vm.dismissError("older-session");assertEquals(StudioPhase.ERROR,vm.state.value.phase)
        vm.dismissError(id);assertEquals(StudioPhase.IDLE,vm.state.value.phase);assertNull(vm.state.value.failure);assertFalse(vm.retrySafely(id))
    }
    @Test fun `a private take keeps no history entry through a failed retry or a dismiss`()=runTest(dispatcher) {
        val mic=FakeMic();var requests=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->if(requests++==0)throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection");throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"Still offline")},{route},{true}))
        vm.privateSession(true);vm.start();mic.finish(audio);settle(vm)
        assertTrue(vm.state.value.takePrivate);assertTrue(vm.retrySafely(vm.state.value.sessionId));settle(vm)
        assertEquals(Problems.speech(FailureKind.OFFLINE,"Still offline"),vm.state.value.message);vm.dismissError(vm.state.value.sessionId);assertTrue(repo.entries().isEmpty())
    }
    @Test fun `retry cannot revive a changed or deleted speech provider`()=runTest(dispatcher) {
        val mic=FakeMic();var current=route;var requests=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->requests++;error("GPU busy")},{current},{true}))
        vm.start();mic.finish(audio);runCurrent();while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()};assertTrue(vm.state.value.retry)
        current=route.copy(model="changed-model");vm.retry();runCurrent()
        assertEquals(1,requests);assertFalse(vm.state.value.retry);assertTrue(repo.entries().isEmpty());vm.cancel()
    }
    @Test fun `leaving the app locks and continues capture while silence never enters history`()=runTest(dispatcher) {
        val mic=object:StudioAudioSource {
            lateinit var done:(CapturedAudio)->Unit
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {done(CapturedAudio(ByteArray(32000)))}
            override fun cancel() {}
        }
        var calls=0;val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->calls++;StudioText("bad")},{route},{true}))
        vm.start();vm.onHidden();runCurrent();assertEquals(StudioPhase.RECORDING,vm.state.value.phase);assertTrue(vm.state.value.locked);vm.stop();runCurrent();assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertEquals(0,calls);assertTrue(repo.entries().isEmpty());vm.cancel()
    }
    @Test fun `quick private capture offers clipboard text once without saving history`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("என் சொற்கள்")},{route},{true}))
        vm.privateSession(true);vm.start(copyOnReady=true)
        assertNull(vm.consumeClipboardText())
        mic.finish(audio);runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals("என் சொற்கள்",vm.consumeClipboardText());assertNull(vm.consumeClipboardText())
        vm.clipboardFinished(true);assertTrue(vm.state.value.message.contains("private session"))
        assertTrue(repo.entries().isEmpty());vm.cancel()
    }
    @Test fun `manual studio recording never requests automatic clipboard replacement`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Manual recording")},{route},{true}))
        vm.start();mic.finish(audio);runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertNull(vm.consumeClipboardText());vm.cancel()
    }
    @Test fun `failed quick capture has no clipboard payload until successful retry`()=runTest(dispatcher) {
        val mic=FakeMic();var calls=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->if(calls++==0)error("Network interrupted");StudioText("Retried text")},{route},{true}))
        vm.start(copyOnReady=true);mic.finish(audio);runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertNull(vm.consumeClipboardText())
        vm.retry();runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals("Retried text",vm.consumeClipboardText());assertNull(vm.consumeClipboardText());vm.cancel()
    }
    @Test fun `keyboard take is tagged and an ephemeral field is never saved or reusable as the recorder private toggle`()=runTest(dispatcher) {
        val mic=FakeMic()
        val controller=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Incognito words")},{route},{true}))
        controller.start(copyOnReady=true,source="keyboard",ephemeral=true)
        assertEquals("keyboard",controller.state.value.source);assertTrue(controller.state.value.ephemeral);assertFalse(controller.state.value.privateSession)
        mic.finish(audio);runCurrent()
        while(controller.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertTrue(repo.entries().isEmpty());assertNull(controller.state.value.entryId)
        assertTrue(controller.state.value.message.startsWith("Private field"))
        controller.saveResult();runCurrent();assertTrue(repo.entries().isEmpty())
        assertEquals("Incognito words",controller.consumeClipboardText())
        controller.keyboardDelivered(true);assertEquals("Inserted · not saved",controller.state.value.message)
        controller.cancel()
        assertFalse(controller.state.value.ephemeral);assertFalse(controller.state.value.privateSession)
        controller.close()
    }
    @Test fun `keyboard delivery messages and history entry source`()=runTest(dispatcher) {
        val mic=FakeMic()
        val controller=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Kept words")},{route},{true}))
        controller.start(copyOnReady=true,source="keyboard")
        mic.finish(audio);runCurrent()
        while(controller.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals("keyboard",repo.entries().single().source)
        controller.keyboardDelivered(true);assertEquals("Inserted · saved in History",controller.state.value.message)
        controller.keyboardDelivered(false);assertEquals("The field changed · kept in BabbleScribe",controller.state.value.message)
        controller.cancel();controller.close()
    }
    @Test fun `keyboard delivered ignores sessions from other sources`()=runTest(dispatcher) {
        val mic=FakeMic()
        val controller=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Overlay words")},{route},{true}))
        controller.start(copyOnReady=true,fromOverlay=true)
        mic.finish(audio);runCurrent()
        while(controller.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        val before=controller.state.value.message
        controller.keyboardDelivered(true);assertEquals(before,controller.state.value.message)
        controller.cancel();controller.close()
    }

    // W-008: the Private session switch covers exactly one take.
    @Test fun `private session is off after one take and a later take and note tool are not private`()=runTest(dispatcher) {
        val mic=FakeMic();val seen=mutableListOf<Boolean>()
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,r->seen+=r.privateTake;StudioText("Words ${seen.size}")},{route},{true}))
        vm.privateSession(true);assertTrue(vm.state.value.privateSession);assertTrue(vm.state.value.gatesPrivate)
        vm.start();mic.finish(audio);settle(vm)
        assertEquals(StudioPhase.READY,vm.state.value.phase)
        // The switch is consumed by the take; the result stays private and unsaved, but no longer blocks tools on other notes.
        assertFalse(vm.state.value.privateSession);assertTrue(vm.state.value.takePrivate);assertTrue(vm.state.value.privateResult)
        assertFalse(vm.state.value.gatesPrivate);assertNull(vm.state.value.entryId);assertTrue(repo.entries().isEmpty())
        // The next take is an ordinary take: saved, not private.
        vm.cancel();assertFalse(vm.state.value.privateSession);assertFalse(vm.state.value.takePrivate)
        vm.start();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(vm)
        assertEquals(listOf(true,false),seen);assertNotNull(vm.state.value.entryId);assertEquals(1,repo.entries().size);assertFalse(vm.state.value.privateResult)
        vm.cancel()
    }
    @Test fun `starting a new take without a cancel does not carry a finished private take`()=runTest(dispatcher) {
        val mic=FakeMic();val seen=mutableListOf<Boolean>()
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,r->seen+=r.privateTake;StudioText("Words")},{route},{true}))
        vm.privateSession(true);vm.start();mic.finish(audio);settle(vm)
        vm.start();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(vm)
        assertEquals(listOf(true,false),seen);assertEquals(1,repo.entries().size)
        vm.cancel()
    }
    @Test fun `a take started private stays private through retry after the switch reset`()=runTest(dispatcher) {
        val mic=FakeMic();val seen=mutableListOf<Boolean>();var requests=0
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,r->seen+=r.privateTake;if(requests++==0)throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection");StudioText("Private words")},{route},{true}))
        vm.privateSession(true);vm.start();mic.finish(audio);settle(vm)
        // Failed with a Retry on offer: the switch is spent, the take is still private and still gates tools.
        assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertTrue(vm.state.value.retry)
        assertFalse(vm.state.value.privateSession);assertTrue(vm.state.value.takePrivate);assertTrue(vm.state.value.gatesPrivate)
        assertTrue(vm.retrySafely(vm.state.value.sessionId));settle(vm)
        assertEquals(listOf(true,true),seen);assertEquals(StudioPhase.READY,vm.state.value.phase)
        assertNull(vm.state.value.entryId);assertTrue(repo.entries().isEmpty())
        vm.cancel()
    }
    @Test fun `private session resets on cancel`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("x")},{route},{true}))
        vm.privateSession(true);vm.start();assertEquals(StudioPhase.RECORDING,vm.state.value.phase);assertTrue(vm.state.value.gatesPrivate)
        vm.cancel()
        assertEquals(StudioPhase.IDLE,vm.state.value.phase);assertFalse(vm.state.value.privateSession);assertFalse(vm.state.value.takePrivate);assertFalse(vm.state.value.gatesPrivate)
    }
    @Test fun `private session resets when the take fails with nothing to retry`()=runTest(dispatcher) {
        val mic=object:StudioAudioSource {
            lateinit var done:(CapturedAudio)->Unit
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {done(CapturedAudio(ByteArray(32000)))}
            override fun cancel() {}
        }
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("never")},{route},{true}))
        vm.privateSession(true);vm.start();vm.stop();runCurrent()
        assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertFalse(vm.state.value.retry)
        assertFalse(vm.state.value.privateSession);assertFalse(vm.state.value.takePrivate);assertFalse(vm.state.value.gatesPrivate)
    }
    @Test fun `a take that never begins keeps the switch and the next try is still private`()=runTest(dispatcher) {
        val mic=FakeMic();val seen=mutableListOf<Boolean>();var missing=true
        val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,r->seen+=r.privateTake;StudioText("Words")},{if(missing)throw ModelUnavailable("Download a model");route},{true}))
        vm.privateSession(true);vm.start()
        assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertEquals(StudioFault.MODEL_MISSING,vm.state.value.failure?.fault)
        assertTrue("the switch survives a take that never began",vm.state.value.privateSession)
        missing=false;vm.start();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(vm)
        assertEquals(listOf(true),seen);assertNull(vm.state.value.entryId);assertTrue(repo.entries().isEmpty());assertFalse(vm.state.value.privateSession)
        vm.cancel()
    }
    @Test fun `a denied microphone keeps the switch`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("x")},{route},{false}))
        vm.privateSession(true);vm.start()
        assertEquals(StudioPhase.ERROR,vm.state.value.phase);assertTrue(vm.state.value.privateSession)
        vm.cancel();assertTrue("a dismissed take that never began leaves the switch armed",vm.state.value.privateSession)
    }
    @Test fun `a keyboard take does not spend the switch`()=runTest(dispatcher) {
        val mic=FakeMic();val vm=main.own(StudioViewModel(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("x")},{route},{true}))
        vm.privateSession(true);vm.start(ephemeral=true);mic.finish(CapturedAudio(TestPcm.speech1s()));settle(vm)
        assertTrue(vm.state.value.privateSession);vm.cancel();assertTrue(vm.state.value.privateSession)
    }
}
