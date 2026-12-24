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
        lateinit var failed:(String)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete;failed=onError}
        override fun stop() {}
        override fun cancel() {}
    }
    @After fun resetStore() {VoiceRecordingStore.resetForTest()}
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"flow-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"flow-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun take(parts:Int,into:VoiceRecordingStore=store):CapturedAudio {
        val id=UUID.randomUUID().toString();into.create(id,16000)
        repeat(parts) {into.append(id,TestPcm.speechMs(30_000))}
        return CapturedAudio(recording=into.get(id).copy(status="saved"),store=into)
    }
    /**
     * Notes every manifest write that marks a recording complete (written before READY) and which thread ran it; fails it when asked.
     * Failing on the plaintext keeps the text parts and every earlier manifest write working, so only the write after the last part breaks.
     */
    private class ProbeCipher(private val inner:HistoryCipher,private val failComplete:Boolean):HistoryCipher {
        val completeAttempts=java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        /** The name of the thread of each such write. */
        val completeThreads=java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var failMark=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(failMark && String(aad).endsWith(":manifest") && String(bytes).contains("\"status\":\"discarded\""))throw java.io.IOException("disk full")
            if(String(aad).endsWith(":manifest") && String(bytes).contains("\"status\":\"complete\"")) {
                completeAttempts+=(android.os.Looper.getMainLooper().thread===Thread.currentThread())
                completeThreads+=Thread.currentThread().name
                if(failComplete)throw java.io.IOException("disk full")
            }
            return inner.encrypt(bytes,aad)
        }
        /** Runs once, on the next manifest read: a way to act while the "complete" write is running (the write reads the manifest first). */
        @Volatile var onNextManifestRead:(()->Unit)?=null
        override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(String(aad).endsWith(":manifest")) {val hook=onNextManifestRead;onNextManifestRead=null;hook?.invoke()}
            return inner.decrypt(bytes,aad)
        }
    }
    private fun probeStore(failComplete:Boolean):Pair<VoiceRecordingStore,ProbeCipher> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val cipher=ProbeCipher(AesHistoryCipher {key},failComplete)
        return VoiceRecordingStore.createForTest(File(c.cacheDir,"flow-${UUID.randomUUID()}"),cipher) to cipher
    }
    private fun nonZeroPcm()=ByteArray(32_000) {1}
    /**
     * A dispatcher that keeps the work given to it until the test runs it, so the test can act between steps: the "complete" write before READY is the
     * first item, the bookkeeping job after READY the next. [arrived] is released on every dispatch, so a wait wakes the moment work is queued.
     */
    private class Held:CoroutineDispatcher() {
        private val queue=java.util.ArrayDeque<Runnable>()
        val arrived=java.util.concurrent.Semaphore(0)
        val size get()=synchronized(queue) {queue.size}
        override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable) {synchronized(queue) {queue.add(block)};arrived.release()}
        fun runNext() {synchronized(queue) {queue.poll()}?.run()}
        fun runAll() {while(size>0)runNext()}
    }
    /**
     * Waits until [held] has [n] items queued. The speech engine runs on its own thread and its result comes back through the test's main dispatcher,
     * so the test must keep pumping that dispatcher; the wait is on the dispatcher's signal and ends the moment work is queued, up to a generous limit.
     */
    private fun TestScope.untilQueued(held:Held,n:Int) {
        val end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
        while(held.size<n) {
            runCurrent()
            if(held.size>=n)return
            if(System.nanoTime()>end)fail("the bookkeeping dispatcher never got $n items, it has ${held.size}")
            held.arrived.tryAcquire(50,java.util.concurrent.TimeUnit.MILLISECONDS)
        }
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
    private fun TestScope.untilReady(controller:StudioController)=untilPhase(controller,StudioPhase.READY)
    private fun TestScope.untilPhase(controller:StudioController,phase:StudioPhase) {
        repeat(500) {runCurrent();if(controller.state.value.phase==phase)return;Thread.sleep(10)}
        fail("take did not reach $phase: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    @Test fun recoverRefusesUnderPrivateSessionAndTouchesNothing()=runTest(dispatcher) {
        val probe=UsageProbe();val engine=FakeEngine {SpeechOutcome.Text("part",null)};val r=route(engine)
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c,FlowExecutor(sink=probe)),{r},{true}))
        controller.privateSession(true)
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
    // ---- a phone step whose model does not load says why (reliability-12) ----
    private suspend fun TestScope.phoneLoadMessage(create:(String,String,Int)->SpeechTranscriber?,reason:ModelLoadFailure):String {
        val mic=Mic();val r=route(PhoneEngine(c,"model-0",{2},create))
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true}))
        controller.start();mic.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        assertEquals(FailureKind.SERVER_ERROR,controller.state.value.failure?.kind)
        // The reason travels on the failure, so the floating mic panel can leave out its speech service sentence.
        assertEquals(reason,controller.state.value.failure?.loadFailure)
        return controller.state.value.message.also {controller.close()}
    }
    @Test fun aPhoneModelThatRunsOutOfMemorySaysSoNotTheSpeechServiceSentence()=runTest(dispatcher) {
        val shown=phoneLoadMessage({_,_,_->throw OutOfMemoryError("heap")},ModelLoadFailure.MEMORY)
        assertEquals(c.getString(R.string.speech_model_out_of_memory),shown)
        assertNotEquals(Problems.speech(FailureKind.SERVER_ERROR),shown)
    }
    @Test fun aPhoneModelWithMissingFilesSaysToDownloadAgain()=runTest(dispatcher) {
        val shown=phoneLoadMessage({_,_,_->null},ModelLoadFailure.FILES)
        assertEquals(c.getString(R.string.speech_model_files_unusable),shown)
    }
    @Test fun aPhoneModelWhoseNativeLibraryDidNotStartKeepsTheGenericSentence()=runTest(dispatcher) {
        assertEquals(Problems.speech(FailureKind.SERVER_ERROR),phoneLoadMessage({_,_,_->throw ModelLoadException(ModelLoadFailure.RUNTIME)},ModelLoadFailure.RUNTIME))
    }
    // ---- every take that enters PROCESSING asks for the foreground service once (reliability-03) ----
    @Test fun aKeyboardTakeAsksForTheProcessingServiceOnceAfterStop()=runTest(dispatcher) {
        val mic=Mic();var asked=0;val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.start(source="keyboard");runCurrent()
        assertEquals("recording asks for nothing",0,asked)
        controller.stop()
        assertEquals("Stop asks at once, before the audio is even finished",1,asked)
        mic.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("process() asks once more, which is harmless",2,asked)
        controller.close()
    }
    @Test fun aStopTheServiceMakesItselfDoesNotAskForTheServiceAgain()=runTest(dispatcher) {
        val mic=Mic();var asked=0;val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.start(source="keyboard");runCurrent()
        controller.stop(measured=false,fromService=true)
        assertEquals("a service that is ending must not be started by its own stop",0,asked)
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        mic.done(take(1));runCurrent();settle(controller)
        assertEquals("process() still asks once the audio is finished",1,asked)
        controller.close()
    }
    @Test fun aStopWithNoTimingRecordStillAsksForTheService()=runTest(dispatcher) {
        // measured=false only drops the timing record. Without fromService the stop is the person's own and the service is wanted.
        val mic=Mic();var asked=0;val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.start(source="keyboard");runCurrent()
        controller.stop(measured=false)
        assertEquals(1,asked);assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.close()
    }
    @Test fun aPauseThatFailsFinishesThePersonsTakeWithTheServiceAsked()=runTest(dispatcher) {
        val failing=object:StudioAudioSource {
            lateinit var done:(CapturedAudio)->Unit
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {}
            override fun cancel() {}
            override fun pause() {throw IllegalStateException("the microphone could not be paused")}
        }
        var asked=0;val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{failing},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.start(source="keyboard");runCurrent()
        controller.pauseResume()
        assertEquals("the take was stopped, as the person's own take",StudioPhase.PROCESSING,controller.state.value.phase)
        assertEquals("a failed Pause is not a stop the service made, so it asks for the service at once",1,asked)
        failing.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        controller.close()
    }
    /** A language pair take: a route that is captured again at the end of the recording, held so the test can look between Stop and process(). */
    private fun pairController(mic:Mic,asked:()->Unit,languageRoute:(String,FlowRun?)->StudioRoute):StudioController {
        BilingualFlags.feature=true
        LanguagePair.install(c);assertTrue(LanguagePair.setPair(c,"en","ta"))
        val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        return main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted=asked,languageRoute=languageRoute))
    }
    @After fun cleanupPair() {BilingualFlags.feature=true;LanguagePair.refresh()}
    @Test fun aPairTakeAsksWhileItsRouteIsStillBeingCapturedAfterStop()=runTest(dispatcher) {
        val mic=Mic();var asked=0;val gate=java.util.concurrent.CountDownLatch(1);val calls=java.util.concurrent.atomic.AtomicInteger()
        val base=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=pairController(mic,{asked++}) {language,run->
            // The first call is the route at the start of the take. The second is the capture at the end, held here: process() cannot run yet.
            if(calls.incrementAndGet()>1)gate.await(20,java.util.concurrent.TimeUnit.SECONDS)
            base.copy(languages=setOf(language),pairLanguage=language,run=run ?: FlowRun())
        }
        try {
            controller.start(source="keyboard");runCurrent()
            // A take that ends in another language than it began in: the route is captured again.
            controller.setLanguage(if(controller.state.value.startLanguage=="en")"ta" else "en")
            controller.stop();assertEquals(1,asked)
            mic.done(take(1));runCurrent()
            assertEquals("still capturing the route: only finishPairTake could have asked",2,asked)
            assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        } finally {gate.countDown()}
        settle(controller);assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(3,asked)
        controller.close()
    }
    @Test fun theRetryThatCapturesTheFrozenLanguageAsksAtOnce()=runTest(dispatcher) {
        val mic=Mic();var asked=0;val calls=java.util.concurrent.atomic.AtomicInteger()
        val base=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=pairController(mic,{asked++}) {language,run->
            // The capture at the end of the recording (the second call) fails once, so the language is frozen and Retry has to capture again.
            if(calls.incrementAndGet()==2)throw IllegalStateException("connection removed")
            base.copy(languages=setOf(language),pairLanguage=language,run=run ?: FlowRun())
        }
        controller.start(source="keyboard");runCurrent()
        controller.setLanguage(if(controller.state.value.startLanguage=="en")"ta" else "en")
        controller.stop();mic.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        val before=asked
        controller.retry()
        assertEquals("the frozen language Retry asks before handOver, not only in process()",before+1,asked)
        runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        controller.close()
    }
    @Test fun retryAfterAnErrorAsksForTheProcessingServiceOnce()=runTest(dispatcher) {
        val mic=Mic();var asked=0;var fail=true
        val r=route(FakeEngine {if(fail)failed(FailureKind.SERVER_ERROR,note="Transcription server returned HTTP 503") else SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.start(source="keyboard");mic.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry);assertEquals(1,asked)
        fail=false;controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("one more call for the retry",2,asked)
        controller.close()
    }
    @Test fun aRecoveredTakeAsksForTheProcessingServiceOnce()=runTest(dispatcher) {
        var asked=0;val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c),{r},{true},processingStarted={asked++}))
        controller.recover(take(1).recording!!);untilReady(controller)
        assertEquals(1,asked)
        controller.close()
    }
    @Test fun aProcessingStartThatThrowsNeverStopsTheTake()=runTest(dispatcher) {
        val mic=Mic();val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},processingStarted={throw IllegalStateException("Android refused the start")}))
        controller.start(source="keyboard");mic.done(take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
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

    private fun controllerWith(local:VoiceRecordingStore,mic:Mic,bookkeeping:CoroutineDispatcher,engine:SpeechEngine=FakeEngine {SpeechOutcome.Text("hello there",null)}):StudioController {
        val r=route(engine)
        return main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=bookkeeping))
    }
    /** Runs the held "complete" write and lets the take go on to READY; the bookkeeping job after READY is then the one item left in [held]. */
    private fun TestScope.finishWriteAndShowReady(held:Held) {held.runNext();runCurrent()}

    @Test fun theRecordingIsCompleteWhenReadyShowsOnTheNormalPath()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer)};val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        assertEquals("READY waits for the write",StudioPhase.PROCESSING,controller.state.value.phase)
        assertEquals("transcribing",local.get(id).status)
        finishWriteAndShowReady(held)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals("complete is already written when READY shows","complete",local.get(id).status)
        assertEquals("only the bookkeeping job after READY is left",1,held.size)
        assertTrue("the audio buffer is still there until that job runs",buffer.any {it!=0.toByte()})
        held.runAll();runCurrent()
        assertTrue("the audio buffer is wiped after READY",buffer.all {it==0.toByte()})
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("complete",local.get(id).status)
        controller.close()
    }
    @Test fun theRecordingIsCompleteWhenReadyShowsOnTheRetryPath()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held();var fail=true
        val controller=controllerWith(local,mic,held,FakeEngine {if(fail)failed(FailureKind.SERVER_ERROR,note="Transcription server returned HTTP 503") else SpeechOutcome.Text("hello there",null)})
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer)};val id=captured.recording!!.id
        controller.start();mic.done(captured)
        // The failed pass writes no complete mark: nothing reaches the held dispatcher.
        untilPhase(controller,StudioPhase.ERROR);assertEquals(0,held.size)
        fail=false;controller.retry();untilQueued(held,1)
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase);assertEquals("transcribing",local.get(id).status)
        finishWriteAndShowReady(held)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("complete",local.get(id).status)
        held.runAll();runCurrent()
        assertTrue("the audio buffer is wiped after READY",buffer.all {it==0.toByte()})
        controller.close()
    }
    @Test fun theRecordingIsCompleteWhenReadyShowsOnTheRecoverPath()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val record=take(1,local).recording!!
        controller.recover(record);untilQueued(held,1)
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase);assertEquals("transcribing",local.get(record.id).status)
        finishWriteAndShowReady(held)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("complete",local.get(record.id).status)
        assertNotNull(controller.state.value.entryId)
        held.runAll();runCurrent()
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        controller.close()
    }
    @Test fun aFailedCompleteWriteStillEndsReadyWithTheNoteAndTextIntact()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=true);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer)};val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        finishWriteAndShowReady(held)
        assertEquals("the write was tried and failed",1,cipher.completeAttempts.size)
        val state=controller.state.value
        assertEquals(StudioPhase.READY,state.phase);assertNotNull(state.entryId);assertTrue(state.text!!.text.contains("hello there"))
        assertEquals("the saved note keeps the text",state.text!!.text,history.entries().single().text)
        assertNotEquals("the failure did not reach the catch that marks the take failed",RecordingMessages.TRANSCRIPTION_FAILED_KEPT,local.get(id).message)
        assertNotEquals("saved",local.get(id).status)
        held.runAll();runCurrent()
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertTrue("the audio in memory is wiped although the write failed",buffer.all {it==0.toByte()})
        controller.close()
    }
    @Test fun noStoreWriteRunsOnTheMainThread()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=false);val mic=Mic()
        // The bookkeeping gets a thread of the test's own. It runs jobs in order, so a task queued behind the job returns only once the job has ended: no polling.
        val worker=java.util.concurrent.Executors.newSingleThreadExecutor {task->Thread(task,"bookkeeping-test")}
        try {
            val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
            val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=worker.asCoroutineDispatcher()))
            val captured=take(1,local)
            controller.start();mic.done(captured);untilReady(controller)
            worker.submit {}.get()
            assertEquals("complete write ran once, off the main thread",listOf(false),cipher.completeAttempts.toList())
            // The coroutine debug agent appends " @coroutine#n" to the thread name while a coroutine runs.
            assertEquals("on the thread the test gave the bookkeeping",listOf("bookkeeping-test"),cipher.completeThreads.map {it.substringBefore(" @coroutine")})
            assertEquals("complete",local.get(captured.recording!!.id).status)
            controller.close()
        } finally {worker.shutdownNow()}
    }
    /** Stop, then Cancel while the capture thread is still writing: the take arrives after the cancel. */
    @Test fun aKeptTakeThatArrivesAfterCancelIsNotedAsStopped()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        local.modify(id) {it.copy(status="saved")}   // as the capture thread leaves it
        controller.start();controller.stop()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.cancel()
        mic.done(captured);runCurrent()
        assertEquals("the note is written off the main thread",1,held.size)
        held.runAll()
        assertEquals("saved",local.get(id).status)
        assertEquals(RecordingMessages.TRANSCRIPTION_STOPPED_KEPT,local.get(id).message)
        assertTrue("a sync is scheduled",androidx.work.WorkManager.getInstance(c).getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().isNotEmpty())
        assertEquals(StudioPhase.IDLE,controller.state.value.phase)
        controller.close()
    }
    @Test fun anInterruptedTakeThatArrivesAfterCancelStaysInterrupted()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        local.modify(id) {it.copy(status="interrupted",message="kept")}
        controller.start();controller.stop();controller.cancel()
        mic.done(captured);runCurrent();held.runAll()
        assertEquals("interrupted",local.get(id).status)
        assertEquals("kept",local.get(id).message)
        controller.close()
    }
    private fun switchHistory(on:Boolean) {c.appPrefs().edit().putBoolean("save_history",on).commit()}
    private fun syncWork()=androidx.work.WorkManager.getInstance(c).getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get()
    /** Ends what an earlier step or test scheduled, so [syncScheduled] sees only what comes after. */
    private fun forgetSync() {androidx.work.WorkManager.getInstance(c).cancelUniqueWork(VoiceSyncWorker.WORK_NAME).result.get()}
    private fun syncScheduled()=syncWork().any {!it.state.isFinished}
    private fun savedTake(into:VoiceRecordingStore):CapturedAudio=take(1,into).also {into.modify(it.recording!!.id) {r->r.copy(status="saved")}}
    @Test fun historySwitchedOffBeforeTheLateTakeArrivesDeletesItAndSchedulesNoSync()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();controller.stop();controller.cancel()
        forgetSync();switchHistory(false)
        mic.done(captured);runCurrent();held.runAll()
        assertFalse("the audio is deleted",local.exists(id))
        assertFalse("nothing is scheduled",syncScheduled())
        controller.close()
    }
    @Test fun aLateTakeFollowsItsOwnHistorySettingNotTheNewerTakes()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();val firstDone=mic.done
        controller.stop();controller.cancel()
        // The next take is a private one: its policy keeps nothing. The first take began with history on, and history is still on.
        controller.privateSession(true);controller.start()
        assertEquals(StudioPhase.RECORDING,controller.state.value.phase)
        forgetSync()
        firstDone(captured);runCurrent();held.runAll()
        assertEquals(RecordingMessages.TRANSCRIPTION_STOPPED_KEPT,local.get(id).message)
        assertTrue(syncScheduled())
        controller.close()
    }
    @Test fun aPrivateTakeThatArrivesAfterCancelIsOnlyDisposed()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=savedTake(local).copy(temporary=true);val id=captured.recording!!.id
        controller.privateSession(true);controller.start();controller.stop();controller.cancel()
        forgetSync()
        mic.done(captured);runCurrent();held.runAll()
        assertFalse(local.exists(id))
        assertFalse(syncScheduled())
        controller.close()
    }
    @Test fun cancelWithTheAudioAlreadyThereDeletesItWhenHistoryWasSwitchedOff()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held,FakeEngine {kotlinx.coroutines.awaitCancellation()})
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();mic.done(captured);runCurrent()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        forgetSync();switchHistory(false)
        controller.cancel();held.runAll()
        assertFalse("the audio is deleted",local.exists(id))
        assertFalse("nothing is scheduled",syncScheduled())
        controller.close()
    }
    /** A recording that was saved earlier is not a take of this moment: cancelling its transcription never deletes it. */
    @Test fun cancellingASavedRecordingsTranscriptionWithHistoryOffKeepsIt()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held,FakeEngine {kotlinx.coroutines.awaitCancellation()})
        val captured=savedTake(local);val id=captured.recording!!.id
        switchHistory(false)
        controller.recover(local.get(id));runCurrent()
        repeat(200) {if(controller.state.value.phase!=StudioPhase.PROCESSING) {Thread.sleep(10);runCurrent()}}
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.cancel();held.runAll()
        assertTrue("the saved recording stays",local.exists(id))
        controller.close()
    }
    private fun uploads(from:VoiceRecordingStore):List<String> =ArrayList<String>().also {up->kotlinx.coroutines.runBlocking {VoiceSyncWorker.syncRecords(from,{false}) {up+=it}}}
    /** What the capture thread leaves behind when its last save fails: audio on disk, the manifest still `recording`. */
    private fun unsavedTake(into:VoiceRecordingStore,id:String) {into.create(id,16000);into.append(id,TestPcm.speechMs(5_000))}
    private fun failedSave(cancel:Boolean,historyOn:Boolean)=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        controller.start();val id=controller.state.value.sessionId
        unsavedTake(local,id);controller.stop();if(cancel)controller.cancel()
        switchHistory(historyOn)
        mic.failed("save failed");runCurrent();held.runAll()
        assertEquals("the take is kept only when history is on",historyOn,local.exists(id))
        NotesIndexSources.repairThroughModify(local,id) {false}
        assertEquals(historyOn,id in uploads(local))
        controller.close()
    }
    @Test fun aFailedSaveWithHistoryOffDeletesTheTake() {failedSave(cancel=false,historyOn=false)}
    @Test fun aFailedSaveAfterCancelWithHistoryOffDeletesTheTake() {failedSave(cancel=true,historyOn=false)}
    @Test fun aFailedSaveWithHistoryOnKeepsTheTake() {failedSave(cancel=true,historyOn=true)}
    @Test fun aTakeThatCannotBeDeletedSaysSoAndIsNeverSynced()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        controller.deleteRecording={_,_->throw java.io.IOException("locked")}
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();forgetSync();switchHistory(false)
        mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
        controller.cancel();held.runAll()
        assertTrue(local.exists(id))
        assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
        assertFalse(id in uploads(local))
        assertFalse(syncScheduled())
        controller.close()
    }
    @Test fun aLateTakeThatCannotBeDeletedIsNeverSynced()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        controller.deleteRecording={_,_->throw java.io.IOException("locked")}
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();controller.stop();controller.cancel();forgetSync();switchHistory(false)
        mic.done(captured);runCurrent();held.runAll()
        assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
        assertFalse(id in uploads(local))
        assertFalse(syncScheduled())
        controller.close()
    }
    /** A take already named a server, and history is off by the time it arrives. */
    private fun discardWithAServer(synced:Int,queue:(VoiceRecording,VoiceRecordingStore)->Unit,after:(VoiceRecordingStore,String,StudioController)->Unit)=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        controller.enqueueServerDelete={queue(it,local)}
        val captured=savedTake(local);val id=captured.recording!!.id
        local.modify(id) {it.copy(serverUrl="http://server",syncedChunks=synced)}
        controller.start();forgetSync();switchHistory(false)
        mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
        assertTrue("nothing is deleted or queued while the result is open",local.exists(id))
        controller.cancel();held.runAll()
        after(local,id,controller)
        controller.close()
    }
    @Test fun theServerCopyIsQueuedForDeleteBeforeThePhoneCopyGoes() {
        val queued=mutableListOf<Pair<String,Boolean>>()
        discardWithAServer(1,{record,local->queued+=record.serverUrl to local.exists(record.id)}) {local,id,_->
            assertEquals(listOf("http://server" to true),queued);assertFalse(local.exists(id))
        }
    }
    @Test fun aServerCopyThatCannotBeQueuedKeepsTheMarkedTake() {
        discardWithAServer(1,{_,_->throw NotPairedException("unpaired")}) {local,id,_->
            assertEquals(VoiceRecording.DISCARDED,local.get(id).status);assertEquals("http://server",local.get(id).serverUrl)
        }
    }
    /** The server's name is written before the first request, so no synced count means nothing: a part may be there already. */
    @Test fun aServerNameAloneMeansACopyMayExist() {
        discardWithAServer(0,{_,_->throw NotPairedException("unpaired")}) {local,id,_->
            assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
        }
    }
    @Test fun aLiveTakeHistoryNoLongerAllowsIsDeletedOffTheMainThread()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();switchHistory(false)
        mic.done(captured);runCurrent()
        assertEquals("nothing is written until the bookkeeping thread runs","saved",local.get(id).status)
        pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
        controller.cancel()
        assertTrue("nothing is deleted until the bookkeeping thread runs",local.exists(id))
        held.runAll()
        assertFalse(local.exists(id))
        controller.close()
    }
    private fun TestScope.pump(held:Held,until:()->Boolean) {repeat(500) {if(!until()) {held.runAll();runCurrent();if(!until())Thread.sleep(10)}};assertTrue("never reached",until())}
    /** A live take whose engine is [engine], run until the controller reaches [end]. */
    private fun liveTake(engine:suspend TestScope.(Int)->SpeechOutcome,end:StudioPhase,after:TestScope.(StudioController,VoiceRecordingStore,String,Held)->Unit)=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held();var calls=0
        val scope=this
        val controller=controllerWith(local,mic,held,FakeEngine {scope.engine(calls++)})
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==end}
        held.runAll()
        after(controller,local,id,held)
        controller.close()
    }
    /** Once a take has ended as kept, only the person's own delete removes it. */
    @Test fun retryThenCancelNeverDeletesATakeThatEndedAsKept() {
        liveTake({call->if(call==0)throw java.io.IOException("offline") else kotlinx.coroutines.awaitCancellation()},StudioPhase.ERROR) {controller,local,id,held->
            switchHistory(false)
            controller.retry();runCurrent();controller.cancel();held.runAll()
            assertTrue(local.exists(id));assertEquals("saved",local.get(id).status)
        }
    }
    @Test fun aRetriedTakeIsKeptWhenHistoryWentOffAfterItEnded() {
        liveTake({call->if(call==0)throw java.io.IOException("offline") else SpeechOutcome.Text("part",null)},StudioPhase.ERROR) {controller,local,id,held->
            switchHistory(false)
            controller.retry();pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
            controller.cancel();held.runAll()
            assertEquals("complete",local.get(id).status)
        }
    }
    /** A take that never reached a transcription (no phone model yet) has ended as kept too. */
    @Test fun aRetryAfterNoPhoneModelNeverDiscardsTheTake()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held();var missing=false
        val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{if(missing)throw ModelUnavailable(PhoneOnly.NO_MODEL) else r},{true},bookkeeping=held))
        val captured=savedTake(local);val id=captured.recording!!.id
        try {
            controller.start();PhoneOnly.set(c,true);missing=true;mic.done(captured);runCurrent()
            pump(held) {controller.state.value.phase==StudioPhase.ERROR}
            PhoneOnly.set(c,false);missing=false;switchHistory(false)
            controller.retry();pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
            controller.cancel();held.runAll()
            assertEquals("complete",local.get(id).status)
        } finally {PhoneOnly.set(c,false)}
        controller.close()
    }
    /** Waits for [until] while running what is held on the bookkeeping thread; the closed take's audio is checked afterwards. */
    private fun TestScope.closeAndSettle(controller:StudioController,held:Held) {controller.cancel();repeat(20) {held.runAll();runCurrent();Thread.sleep(5)}}
    @Test fun aSaveWithHistoryOnAgainKeepsTheAudio() {
        liveTake({switchHistory(false);SpeechOutcome.Text("part",null)},StudioPhase.READY) {controller,local,id,held->
            switchHistory(true);forgetSync()
            controller.saveResult();pump(held) {controller.state.value.entryId!=null}
            closeAndSettle(controller,held)
            assertTrue(local.exists(id));assertEquals("complete",local.get(id).status)
            assertTrue("synced like any kept take",syncScheduled())
        }
    }
    /** Holds the next note write until let go, so a save is still running when the next take begins. */
    private class HeldWrite(private val inner:HistoryCipher):HistoryCipher {
        @Volatile var hold=false
        val reached=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(hold) {hold=false;reached.countDown();check(release.await(20,java.util.concurrent.TimeUnit.SECONDS))}
            return inner.encrypt(bytes,aad)
        }
        override fun decrypt(bytes:ByteArray,aad:ByteArray)=inner.decrypt(bytes,aad)
    }
    @Test fun aSaveThatEndsInANewerTakeDoesNotKeepThatTakesDisallowedAudio() {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val write=HeldWrite(AesHistoryCipher {key})
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"held-${UUID.randomUUID()}.db"),write))
        runTest(dispatcher) {
            val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held();var missing=false
            val r=route(FakeEngine {switchHistory(false);SpeechOutcome.Text("part",null)})
            val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{if(missing) {switchHistory(false);throw ModelUnavailable(PhoneOnly.NO_MODEL)} else r},{true},bookkeeping=held))
            try {
                val first=savedTake(local);controller.start();mic.done(first);runCurrent()
                pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
                switchHistory(true)
                write.hold=true;controller.saveResult();runCurrent()
                assertTrue(write.reached.await(20,java.util.concurrent.TimeUnit.SECONDS))
                // A newer take ends without a result, and without reaching the history, after history was switched off: it is marked for deletion.
                val second=savedTake(local);val id=second.recording!!.id
                controller.start();PhoneOnly.set(c,true);missing=true;mic.done(second);runCurrent()
                pump(held) {controller.state.value.phase==StudioPhase.ERROR};held.runAll()
                assertEquals("marked, and deleted only when the take closes",VoiceRecording.DISCARDED,local.get(id).status)
                switchHistory(true);write.release.countDown()
                repeat(100) {held.runAll();runCurrent();Thread.sleep(5)}
                assertEquals("the older save went through",1,history.entries().size)
                closeAndSettle(controller,held)
                assertFalse("the newer take's audio is still deleted",local.exists(id))
            } finally {write.release.countDown();PhoneOnly.set(c,false)}
            controller.close()
        }
    }
    @Test fun aRetrySavedWithHistoryOnAgainKeepsTheAudio() {
        liveTake({call->if(call==0) {switchHistory(false);throw java.io.IOException("offline")} else SpeechOutcome.Text("part",null)},StudioPhase.ERROR) {controller,local,id,held->
            switchHistory(true)
            controller.retry();pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
            assertNotNull(controller.state.value.entryId)
            closeAndSettle(controller,held)
            assertTrue(local.exists(id));assertEquals("complete",local.get(id).status)
        }
    }
    /** A live take that ends without ever reaching a result, with history switched off on the way there. */
    private fun endsWithoutAResult(pair:String?,engine:SpeechEngine,refresh:()->Unit,languageFails:Boolean=false,phoneOnlyMidTake:Boolean=false,check:(StudioController,VoiceRecordingStore,String)->Unit) {
        var ran=false
        val uncaught=runCatching {runTest(dispatcher) {
            val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
            val r=route(engine).copy(pairLanguage=pair)
            var captures=0
            val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{if(captures++>0)refresh();r},{true},
                languageRoute={_,_->if(languageFails) {switchHistory(false);error("removed")};r},bookkeeping=held))
            val captured=savedTake(local);val id=captured.recording!!.id
            try {
                controller.start();if(phoneOnlyMidTake)PhoneOnly.set(c,true);mic.done(captured);runCurrent()
            pump(held) {controller.state.value.phase==StudioPhase.ERROR};held.runAll()
                check(controller,local,id);ran=true
            } finally {PhoneOnly.set(c,false)}
            controller.close();held.runAll()
        }}
        assertTrue("the checks ran: "+uncaught.exceptionOrNull(),ran)
    }
    private fun assertDiscarded(local:VoiceRecordingStore,id:String) {assertEquals(VoiceRecording.DISCARDED,local.get(id).status)}
    @Test fun noPhoneModelAtStopDiscardsATakeHistoryNoLongerAllows() {
        endsWithoutAResult(null,FakeEngine {SpeechOutcome.Text("part",null)},{switchHistory(false);throw ModelUnavailable(PhoneOnly.NO_MODEL)},phoneOnlyMidTake=true) {_,local,id->assertDiscarded(local,id)}
    }
    @Test fun aRefusedLanguageRouteDiscardsATakeHistoryNoLongerAllows() {
        endsWithoutAResult("fr",FakeEngine {SpeechOutcome.Text("part",null)},{},languageFails=true) {_,local,id->assertDiscarded(local,id)}
    }
    @Test fun aStuckTakeHistoryNoLongerAllowsIsDiscarded() {
        endsWithoutAResult(null,FakeEngine {switchHistory(false);throw StackOverflowError("stuck")},{}) {_,local,id->assertDiscarded(local,id)}
    }
    private fun said(message:Int,check:String) {
        endsWithoutAResult(null,FakeEngine {if(check=="off")switchHistory(false);throw StackOverflowError("stuck")},{}) {controller,_,_->
            assertEquals(c.getString(message),controller.state.value.message)
        }
    }
    @Test fun aStuckTakeThatIsNotInNotesDoesNotSayItIs() {said(R.string.overlay_err_interrupted,"off")}
    @Test fun aStuckTakeThatIsKeptSaysItIsInNotes() {said(R.string.studio_interrupted_kept,"on")}
    @Test fun aStuckTemporaryTakeDoesNotSayItIsInNotes() {
        var ran=false
        runCatching {runTest(dispatcher) {
            val mic=Mic();val held=Held()
            val controller=controllerWith(probeStore(failComplete=false).first,mic,held,FakeEngine {throw StackOverflowError("stuck")})
            controller.privateSession(true);controller.start();mic.done(CapturedAudio(TestPcm.speech1s(),temporary=true));runCurrent()
            pump(held) {controller.state.value.phase==StudioPhase.ERROR};held.runAll()
            assertEquals(c.getString(R.string.overlay_err_interrupted),controller.state.value.message);ran=true
            controller.close();held.runAll()
        }}
        assertTrue("the check ran and passed",ran)
    }
    /** The retry is of a take that had already ended as kept, so its Cancel deletes nothing. */
    @Test fun retryThenCancelAfterARefusedLanguageRouteKeepsTheTake()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held();var captures=0
        val r=route(FakeEngine {kotlinx.coroutines.awaitCancellation()}).copy(pairLanguage="fr")
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},languageRoute={_,_->if(captures++==0)error("removed");r},bookkeeping=held))
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==StudioPhase.ERROR};held.runAll()
        switchHistory(false)
        controller.retry();runCurrent();controller.cancel();held.runAll()
        assertTrue(local.exists(id));assertEquals("saved",local.get(id).status)
        controller.close()
    }
    private fun held(local:VoiceRecordingStore,id:String)=DiscardedTakes.held(c,local.get(id),isMeeting={false})
    /** A stored recording is held only while a take is running, not while its result or error is on screen. */
    @Test fun aRunningTakeIsHeldAndOneThatHasEndedIsNot() {
        liveTake({throw java.io.IOException("offline")},StudioPhase.ERROR) {controller,local,id,held->
            switchHistory(false)
            assertFalse("the take has ended as kept",held(local,id))
            // The same under the id the controller still holds for the error on screen.
            val shown=controller.state.value.sessionId
            local.create(shown,16000);local.append(shown,TestPcm.speechMs(1_000));local.modify(shown) {it.copy(status="saved")}
            assertFalse("nothing is running",held(local,shown))
            controller.cancel();held.runAll()
            controller.start();val next=controller.state.value.sessionId
            local.create(next,16000);local.append(next,TestPcm.speechMs(1_000));local.modify(next) {it.copy(status="saved")}
            assertTrue("running",held(local,next))
            assertFalse("a running take is the studio's own rule for deletes",LiveWork.isLiveOutsideTake(next))
            controller.cancel();held.runAll()
            assertFalse(local.exists(next) && held(local,next))
        }
    }
    @Test fun aTakeThatIsDiscardedIsNeverSaidToBeInNotes() {
        liveTake({switchHistory(false);SpeechOutcome.Text("",null)},StudioPhase.ERROR) {controller,local,id,held->
            assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
            val said=controller.state.value.message
            assertFalse(said,said.contains(c.getString(R.string.studio_no_speech_kept)))
            controller.cancel();held.runAll()
        }
    }
    @Test fun historyOffWhileTranscribingDiscardsTheTakeAndKeepsTheWords() {
        liveTake({switchHistory(false);forgetSync();SpeechOutcome.Text("part",null)},StudioPhase.READY) {controller,local,id,held->
            assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
            assertFalse("nothing is scheduled",syncScheduled());assertFalse(id in uploads(local))
            assertEquals("part",controller.state.value.text?.text)
            assertTrue("the result is still open",local.exists(id))
            controller.cancel();held.runAll()
            assertFalse(local.exists(id))
        }
    }
    @Test fun historyOffWhileATranscriptionFailsDiscardsTheTake() {
        liveTake({switchHistory(false);forgetSync();throw java.io.IOException("offline")},StudioPhase.ERROR) {controller,local,id,held->
            assertEquals(VoiceRecording.DISCARDED,local.get(id).status)
            assertFalse(syncScheduled());assertTrue(controller.state.value.retry);assertTrue(local.exists(id))
            controller.dismissError(controller.state.value.sessionId);held.runAll()
            assertFalse(local.exists(id))
        }
    }
    /** The capture thread saw history off; switching it on again before the audio arrives does not bring the take back. */
    @Test fun aTakeThatArrivesMarkedDiscardedIsDeletedEvenWithHistoryOnAgain()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val taken=savedTake(local);val id=taken.recording!!.id
        val captured=taken.copy(recording=local.modify(id) {it.copy(status=VoiceRecording.DISCARDED)})
        controller.start();forgetSync()
        mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==StudioPhase.READY};held.runAll()
        assertNull(controller.state.value.entryId);assertFalse(id in uploads(local))
        controller.cancel();held.runAll()
        assertFalse(local.exists(id))
        assertFalse(syncScheduled())
        controller.close()
    }
    @Test fun aCancelWhileASwitchedOffTakeIsBeingMarkedDeletesIt()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();switchHistory(false)
        mic.done(captured);runCurrent()
        controller.cancel();switchHistory(true)
        repeat(20) {held.runAll();runCurrent()}
        assertFalse(local.exists(id))
        controller.close()
    }
    /** A take that cannot be marked is never processed: it is deleted at once, as before. */
    @Test fun aTakeSwitchedOffThatCannotBeMarkedIsDeletedAndNeverSent()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=false);val mic=Mic();val held=Held();var sent=0
        val controller=controllerWith(local,mic,held,FakeEngine {sent++;SpeechOutcome.Text("part",null)})
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();switchHistory(false);cipher.failMark=true
        mic.done(captured);runCurrent()
        pump(held) {controller.state.value.phase==StudioPhase.ERROR};held.runAll()
        assertEquals(0,sent);assertEquals(c.getString(R.string.l10n_fin_a_discarded),controller.state.value.message)
        assertFalse(local.exists(id))
        controller.close()
    }
    @Test fun cancelLeavesItsStoreWorkToTheBookkeepingThread()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held,FakeEngine {kotlinx.coroutines.awaitCancellation()})
        val captured=savedTake(local);val id=captured.recording!!.id
        controller.start();mic.done(captured);runCurrent()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        controller.cancel()
        assertEquals("nothing is written on the caller's thread","",local.get(id).message)
        held.runAll()
        assertEquals(RecordingMessages.TRANSCRIPTION_STOPPED_KEPT,local.get(id).message)
        controller.close()
    }
    @Test fun aCancelDuringTheCompleteWriteDoesNotPublishReady()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        controller.cancel()
        held.runAll();runCurrent()
        assertNotEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals("the write saw the cancel and left the status to it","saved",local.get(id).status)
        assertEquals(RecordingMessages.TRANSCRIPTION_STOPPED_KEPT,local.get(id).message)
        assertEquals("no bookkeeping job follows a take that never became READY",0,held.size)
        controller.close()
    }
    @Test fun aCancelWhileTheCompleteWriteIsRunningLeavesTheCancelsStatus()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        // The cancel arrives after the write started (it reads the manifest first) and before it decides: the write must then do nothing.
        cipher.onNextManifestRead={controller.cancel()}
        held.runNext();runCurrent();held.runAll()
        assertNull("the hook ran",cipher.onNextManifestRead)
        assertEquals("the cancel's status stands","saved",local.get(id).status)
        assertEquals(RecordingMessages.TRANSCRIPTION_STOPPED_KEPT,local.get(id).message)
        assertTrue("the write never reached the disk",cipher.completeAttempts.isEmpty())
        assertNotEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(0,held.size)
        controller.close()
    }
    @Test fun aCancelAfterTheCompleteWriteButBeforeReadyDoesNotPublishReady()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        held.runNext()
        assertEquals("the write ran","complete",local.get(id).status)
        controller.cancel();held.runAll();runCurrent()
        assertNotEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals("the cancel wrote its status after the write","saved",local.get(id).status)
        assertEquals(0,held.size)
        controller.close()
    }
    @Test fun aNotesRefreshThatCalledTheTakeStoppedIsHealedByTheCompleteWrite()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val captured=take(1,local);val id=captured.recording!!.id
        controller.start();mic.done(captured);untilQueued(held,1)
        // The Notes list reconciles the take before the write runs: it was still "transcribing" and no live session held it, so it is shown as stopped.
        local.modify(id) {it.copy(status="interrupted",message=RecordingMessages.TRANSCRIPTION_STOPPED)}
        finishWriteAndShowReady(held)
        val healed=local.get(id)
        assertEquals("complete",healed.status);assertEquals("the stale 'stopped' sentence is gone",NO_MESSAGE,healed.message)
        held.runAll();runCurrent()
        controller.close()
    }
    @Test fun aPrivateTakesAudioIsDeletedOffMainAfterReady()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer,temporary=true)}
        val folder=File(local.root,captured.recording!!.id)
        fun audioParts()=folder.listFiles().orEmpty().filter {it.name.startsWith("audio-")}
        controller.privateSession(true);controller.start();mic.done(captured);untilQueued(held,1)
        // A private take has no recording to mark complete: READY shows with only the bookkeeping job queued.
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertTrue("the audio is still there before the held job runs",audioParts().isNotEmpty())
        held.runAll()
        assertTrue("the audio is gone after the job ran",audioParts().isEmpty())
        assertTrue(buffer.all {it==0.toByte()});assertEquals(StudioPhase.READY,controller.state.value.phase)
        controller.close()
    }
    @Test fun aFailedDiscardOfPrivateAudioStillEndsReadyAndIsCleanedUpLater()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer,temporary=true)}
        val folder=File(local.root,captured.recording!!.id)
        // A non empty folder named like an audio part cannot be deleted with File.delete, so discardAudio throws.
        val stuck=File(folder,"audio-99").apply {mkdirs();File(this,"x").writeText("x")}
        controller.privateSession(true);controller.start();mic.done(captured);untilQueued(held,1)
        held.runAll();runCurrent()
        assertTrue("the audio in memory is wiped",buffer.all {it==0.toByte()})
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertTrue(controller.state.value.text!!.text.contains("hello there"))
        assertTrue("the failed discard left the folder behind for now",stuck.exists())
        // The cleanup path: closing the take disposes it, which deletes the whole throwaway recording.
        controller.cancel()
        assertFalse("cancel deletes the whole private recording",folder.exists());assertFalse(local.exists(captured.recording!!.id))
        controller.close()
    }

    /** The jobs the take started after READY, still running. They live in their own scope, which close never cancels. */
    private fun afterReadyJobs(controller:StudioController):List<Job> {
        val scope=StudioController::class.java.getDeclaredField("bookkeepingScope").apply {isAccessible=true}.get(controller) as CoroutineScope
        return scope.coroutineContext[Job]!!.children.toList()
    }
    /**
     * What this proves and what it does not. close() itself wipes the buffer and deletes a private take's folder (cancel, then resetAudio, then dispose), so
     * a wiped buffer or a missing folder after close() says nothing about the job after READY. Two things do: the job is still alive and not cancelled
     * after close(), and it ends by itself when its dispatcher runs it; and its body ran, which only it can show through the sync work, because the
     * capture callback's own enqueue happened before READY and is cancelled here before the close.
     */
    @Test fun closingTheSessionRightAfterReadyStillRunsTheWorkAfterReadyToItsEnd()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer)};val id=captured.recording!!.id
        val work=androidx.work.WorkManager.getInstance(c)
        controller.start();mic.done(captured);untilQueued(held,1)
        finishWriteAndShowReady(held)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals("complete",local.get(id).status)
        // Whatever enqueued the sync before READY is cancelled now. Work that already finished is not cancelled, so remember every id that exists here:
        // only a work item that is not in this set can have been enqueued by the job after READY.
        work.cancelUniqueWork(VoiceSyncWorker.WORK_NAME).result.get()
        val before=work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().map {it.id}.toSet()
        assertTrue("no sync is scheduled before the job runs",work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().none {it.state==androidx.work.WorkInfo.State.ENQUEUED})
        val job=afterReadyJobs(controller).single()
        controller.close()
        assertNotEquals("the session was cancelled",StudioPhase.READY,controller.state.value.phase)
        assertTrue("the job after READY is still alive and queued after close",job.isActive && !job.isCancelled && held.size==1)
        held.runAll();runCurrent()
        assertTrue("the job ran to its end and was never cancelled",job.isCompleted && !job.isCancelled)
        // A new work item, in any state but CANCELLED: WorkManager runs on real executors here, so a met constraint could move the work on to RUNNING or
        // SUCCEEDED, and an item that finished before the cancel above is neither cancelled nor enqueued, so only an id not seen before counts.
        assertTrue("the job's body ran: it scheduled the sync",work.getWorkInfosForUniqueWork(VoiceSyncWorker.WORK_NAME).get().any {it.id !in before && it.state!=androidx.work.WorkInfo.State.CANCELLED})
        assertTrue("the audio buffer is wiped",buffer.all {it==0.toByte()})
    }
    @Test fun closingTheSessionRightAfterReadyStillEndsTheWorkAfterReadyForAPrivateTake()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=controllerWith(local,mic,held)
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer,temporary=true)}
        val folder=File(local.root,captured.recording!!.id)
        controller.privateSession(true);controller.start();mic.done(captured);untilQueued(held,1)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        val job=afterReadyJobs(controller).single()
        controller.close()
        // close() already wiped the buffer and deleted the whole private take through dispose, before the job ran.
        assertFalse("close deleted the private take's folder",folder.exists())
        assertTrue("the job after READY is still alive and queued after close",job.isActive && !job.isCancelled && held.size==1)
        held.runAll();runCurrent()
        assertTrue("the job ran to its end on the already deleted take and was never cancelled",job.isCompleted && !job.isCancelled)
        assertFalse("the folder stays gone",folder.exists())
        assertTrue("the audio buffer is wiped",buffer.all {it==0.toByte()})
    }
    @Test fun theTestRuleWaitsForTheWorkAfterReady()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val controller=StudioController(c,history,{mic},RoutedSpeech(c),{route(FakeEngine {SpeechOutcome.Text("hello there",null)})},{true},bookkeeping=held)
        val captured=take(1,local)
        controller.start();mic.done(captured);untilQueued(held,1)
        finishWriteAndShowReady(held)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(1,held.size)
        // A second rule on the same test dispatcher: it must refuse to finish while the job after READY has not run. Its wait also covers the session
        // scope, which ends within a pass or two, so the budget is generous and the message must name the work after READY, not the session scope.
        val rule=MainDispatcherRule(dispatcher,waitMillis=2_000)
        rule.own(controller)
        val refused=try {assertThrows(AssertionError::class.java) {rule.apply(object:org.junit.runners.model.Statement() {override fun evaluate() {}},org.junit.runner.Description.EMPTY).evaluate()}}
            // The second rule resets Main and the inline source read when it finishes; give the outer rule's setting back.
            finally {Dispatchers.setMain(dispatcher);StudioSeams.sourceReadOffMain=false}
        assertTrue(refused.message,refused.message!!.contains("the work after READY"))
        assertEquals("the wait did not run or cancel the job",1,held.size)
        held.runAll();runCurrent()
        assertTrue(afterReadyJobs(controller).isEmpty())
    }

    // Retry after a service refused the model and the person picked another one (ADR 0017).
    private class Rec(private val refuse:Boolean):SpeechEngine {
        override val caps=EngineCaps(null,null,true,true,null,EngineNetwork.CLOUD)
        val seen=java.util.concurrent.CopyOnWriteArrayList<Int>()
        override suspend fun transcribe(req:SpeechRequest,deadline:StepDeadline):SpeechOutcome {
            seen+=req.pcm.size
            return if(refuse)SpeechOutcome.Failed(FailureKind.BAD_REQUEST,Delivery.NOT_SENT,null,400,"model refused",modelHint=true) else SpeechOutcome.Text("part",null)
        }
    }
    private fun svc(engine:SpeechEngine,model:String,url:String="https://a.example/v1",key:String="k1",target:String="svc",skip:Boolean=false,profile:String=target):RouteStep {
        val server=ServerConfig(baseUrl=url,model=model)
        val json=org.json.JSONObject().put("id",profile).put("base_url",url).put("model",model).toString()
        return RouteStep(FlowStep(target,addedAt=1,id="s-$target",model=model,skipInPrivate=skip),"Svc $target",model,engine,server,key,json)
    }
    private fun routeOf(vararg steps:RouteStep,run:FlowRun=FlowRun()):StudioRoute {
        val first=steps.first()
        return StudioRoute(false,first.model,first.name,first.server,first.key,steps=steps.toList(),run=run,fingerprint="fp:"+steps.joinToString {it.model})
    }
    /** A take whose only step refuses model m1; [fresh] is what the route provider answers when Retry captures again. */
    private suspend fun TestScope.refusedTake(fresh:(StudioRoute)->StudioRoute,privateTake:Boolean=false,first:(Rec)->StudioRoute={routeOf(svc(it,"m1"))}):Triple<StudioController,Rec,()->StudioRoute> {
        val mic=Mic();val refused=Rec(true)
        var current=first(refused)
        val captured=current
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{current},{true}))
        if(privateTake)controller.privateSession(true)
        controller.start();mic.done(if(privateTake)CapturedAudio(TestPcm.speech1s()) else take(1));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        assertTrue(controller.state.value.retry);assertTrue(controller.state.value.failure?.modelHint==true)
        current=fresh(captured)
        return Triple(controller,refused,{current})
    }
    @Test fun retryAfterTheModelWasChangedResendsTheSameAudioWithTheNewModel()=runTest(dispatcher) {
        val ok=Rec(false)
        val (controller,refused,_)=refusedTake({routeOf(svc(ok,"m2"))})
        controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals(1,refused.seen.size);assertEquals(listOf(refused.seen[0]),ok.seen.toList())
        controller.close()
    }
    @Test fun retryStillRefusesWhenAnythingButTheModelChanged()=runTest(dispatcher) {
        val variants:Map<String,(Rec)->RouteStep> = linkedMapOf(
            "address" to { e:Rec -> svc(e,"m2",url="https://b.example/v1") },
            "key" to { e:Rec -> svc(e,"m2",key="k2") },
            "connection" to { e:Rec -> svc(e,"m2",target="other",profile="other") },
            "profile" to { e:Rec -> svc(e,"m2",profile="svc2") },
        )
        for((name,make) in variants) {
            val ok=Rec(false)
            val (controller,refused,_)=refusedTake({routeOf(make(ok))})
            controller.retry();runCurrent()
            assertEquals(name,0,ok.seen.size);assertEquals(name,1,refused.seen.size)
            assertFalse(name,controller.state.value.retry);assertTrue(name,controller.state.value.message.contains("changed"))
            controller.close()
        }
    }
    @Test fun retryStillRefusesWhenTheFailureWasNotAModelRefusal()=runTest(dispatcher) {
        val mic=Mic();val bad=FakeEngine {failed(FailureKind.SERVER_ERROR)};val ok=Rec(false)
        var current=routeOf(svc(bad,"m1"))
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{current},{true}))
        controller.start();mic.done(take(1));runCurrent();settle(controller)
        current=routeOf(svc(ok,"m2"));controller.retry();runCurrent()
        assertEquals(0,ok.seen.size);assertFalse(controller.state.value.retry);controller.close()
    }
    @Test fun aPrivateTakeKeepsItsPrivacyGateOnTheRetryRoute()=runTest(dispatcher) {
        val skipped=Rec(false);val ok=Rec(false)
        // Step a may not run in a private take; step b refuses model m1. The fresh route captures both again and must still skip a.
        val (controller,refused,_)=refusedTake({routeOf(svc(skipped,"ma",target="a",skip=true),svc(ok,"m2",target="b"))},privateTake=true,
            first={routeOf(svc(Rec(false),"ma",target="a",skip=true),svc(it,"m1",target="b"))})
        controller.retry();runCurrent();settle(controller)
        assertEquals("nothing went to the step a private take may not use",0,skipped.seen.size)
        assertEquals(1,ok.seen.size);assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals(1,refused.seen.size)
        controller.close()
    }
    @Test fun aSecondRefusalOffersTheModelActionAgain()=runTest(dispatcher) {
        val again=Rec(true)
        val (controller,_,_)=refusedTake({routeOf(svc(again,"m2"))})
        controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        assertTrue(controller.state.value.failure?.modelHint==true);assertEquals("s-svc",controller.state.value.failure?.stepId)
        controller.close()
    }
}
