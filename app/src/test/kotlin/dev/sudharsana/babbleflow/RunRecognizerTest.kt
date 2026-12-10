package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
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
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator

/**
 * reliability-02: a run with no recognizer of its own (Retry after the first pass ended, a recovered recording, Transcribe again) loads the phone
 * speech model once for every part of the run, under the same guards as the preload of a live take, and closes it with the run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class RunRecognizerTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore

    /** A recognizer that answers every part and notes how often it was asked and whether it was closed. */
    private class Fake:SpeechTranscriber {
        @Volatile var closed=false;val decodes=AtomicInteger()
        @Volatile var onDecode:()->Unit={}
        override fun transcribeDetailed(samples:FloatArray,sampleRate:Int,wantTimes:Boolean,language:String,cancelled:()->Boolean):LocalTranscriber.Recognition {
            decodes.incrementAndGet();onDecode();return LocalTranscriber.Recognition("part","en")
        }
        override fun close() {closed=true}
    }
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }

    /** Loads made by the run's recognizer (the controller's loader) and by a part's own engine load. */
    private val runLoads=AtomicInteger()
    private val ownLoads=AtomicInteger()
    private val shared=java.util.Collections.synchronizedList(mutableListOf<Fake>())
    private val owned=java.util.Collections.synchronizedList(mutableListOf<Fake>())
    private var low=false
    private val keys=java.util.Collections.synchronizedList(mutableListOf<RecognizerKey>())
    /** What the run's loader does, and what a part's own load does. */
    private var runLoader:()->AutoCloseable?={Fake().also {shared+=it}}
    private var ownLoader:()->SpeechTranscriber?={Fake().also {owned+=it}}

    @After fun tearDown() {
        VoiceRecordingStore.resetForTest()
        // No test may leave a recognizer counted: a leak would turn preloading off for the rest of the process.
        awaitRecognizersGone()
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit();SpeedFlags.preload=true;PhoneOnly.set(c,false)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"run-recognizer-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"run-recognizer-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun take(parts:Int):CapturedAudio {
        val id=UUID.randomUUID().toString();store.create(id,16000)
        repeat(parts) {store.append(id,TestPcm.speechMs(30_000))}
        return CapturedAudio(recording=store.get(id).copy(status="saved"),store=store)
    }
    private fun phoneStep(model:String="phone-model")=RouteStep(FlowStep(PHONE_TARGET,addedAt=0,id="p"),"This phone",model,PhoneEngine(c,model) {_,_,_->ownLoads.incrementAndGet();ownLoader()})
    private val plainCleaner=DictationCleaner {_,_,_,_,_->DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)}
    private fun controller(mic:Mic=Mic(),steps:List<RouteStep> = listOf(phoneStep()),memory:()->Boolean={low},languages:Set<String>?=null,flipped:Boolean=false,cleaner:DictationCleaner?=null):StudioController {
        val base=StudioRoute(false,"m","First",steps=steps,run=FlowRun(),automaticCleanup=if(cleaner!=null)DictationCleanupRoute(onPhone=true) else null)
        val r=base.copy(languages=languages ?: base.languages,flipped=flipped)
        return main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},cleaner ?: plainCleaner,overrideRoute={r},recognizerLoader={key,_->keys+=key;runLoads.incrementAndGet();runLoader()},lowMemory=memory))
    }
    private fun TestScope.untilPhase(controller:StudioController,phase:StudioPhase) {
        repeat(500) {runCurrent();if(controller.state.value.phase==phase)return;Thread.sleep(10)}
        fail("take did not reach $phase: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    private fun TestScope.settle(controller:StudioController) {
        repeat(500) {runCurrent();if(controller.state.value.phase!=StudioPhase.PROCESSING && controller.state.value.phase!=StudioPhase.RECORDING)return;Thread.sleep(10)}
        fail("take did not leave PROCESSING: ${controller.state.value.phase}")
    }
    /** Before a second run starts: every recognizer an earlier run of this test held is closed and the count is back to 0, or the second run's load is refused. */
    private fun awaitEarlierRunsGone()=awaitRecognizersGone(*shared.toList().map {f->{f.closed}}.toTypedArray())
    private fun awaitClosed(f:Fake) {val end=System.nanoTime()+60_000_000_000L;while(!f.closed && System.nanoTime()<end)Thread.sleep(10);assertTrue("closed",f.closed)}

    @Test fun `a recovered recording of three parts loads the phone model once`()=runTest(dispatcher) {
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(1,runLoads.get());assertEquals("no part loaded its own",0,ownLoads.get())
        assertEquals(3,shared.single().decodes.get());awaitClosed(shared.single())
        ctl.close()
    }
    @Test fun `Transcribe again of three parts loads the phone model once`()=runTest(dispatcher) {
        val ctl=controller()
        ctl.recover(take(3).recording!!,RouteOverride(null));untilPhase(ctl,StudioPhase.READY)
        assertEquals(1,runLoads.get());assertEquals(0,ownLoads.get());assertEquals(3,shared.single().decodes.get());awaitClosed(shared.single())
        ctl.close()
    }
    @Test fun `a Retry of a take that had no early load loads the phone model once for all its parts`()=runTest(dispatcher) {
        // The first pass could not preload (the phone was short of memory) and its first part failed to load: nothing was kept, so the retry sends all three.
        low=true;ownLoader={throw ModelLoadException(ModelLoadFailure.MEMORY)}
        val mic=Mic();val ctl=controller(mic)
        ctl.start();mic.done(take(3));settle(ctl)
        assertEquals(StudioPhase.ERROR,ctl.state.value.phase);assertTrue(ctl.state.value.retry)
        assertEquals("a low memory phone starts no run load",0,runLoads.get());assertEquals(1,ownLoads.get())
        low=false;ownLoader={Fake().also {owned+=it}}
        awaitEarlierRunsGone()
        ctl.retry();untilPhase(ctl,StudioPhase.READY)
        assertEquals(1,runLoads.get());assertEquals("the retry's parts loaded nothing of their own",1,ownLoads.get())
        assertEquals(3,shared.single().decodes.get());awaitClosed(shared.single())
        ctl.close()
    }
    @Test fun `a Retry of a failed Transcribe again pass loads the phone model once, whatever the copy of the recording says`()=runTest(dispatcher) {
        // A finished recording keeps transcriptChunks=3 in the copy the take holds, while Transcribe again sets the stored count back to zero for its fresh pass.
        // Part 2 fails: the Retry must not read the old copy as "every part is saved" and send its parts to engines that each load their own model.
        val pcm=take(3);val id=pcm.recording!!.id
        repeat(3) {store.text(id,it,StudioText("part"))}
        store.modify(id) {it.copy(status="complete")}
        runLoader={Fake().also {f->if(shared.isEmpty())f.onDecode={if(f.decodes.get()==2)error("busy")};shared+=f}}
        val ctl=controller()
        ctl.recover(store.get(id),RouteOverride(null));untilPhase(ctl,StudioPhase.ERROR)
        assertTrue(ctl.state.value.retry);assertEquals(1,runLoads.get())
        awaitEarlierRunsGone()    // the failed pass closes its model on a background thread, after it published ERROR
        ctl.retry();untilPhase(ctl,StudioPhase.READY)
        assertEquals("the retry loaded the model once for its own run",2,runLoads.get());assertEquals("no part loaded its own",0,ownLoads.get())
        assertEquals("the retry sent the parts the pass had not saved",2,shared[1].decodes.get())
        awaitClosed(shared[1])
        ctl.close()
    }
    @Test fun `a flipped recording on multilingual Whisper loads one model under auto and every part uses it`()=runTest(dispatcher) {
        val whisper=ModelFixtures.WHISPER_BASE
        val ctl=controller(steps=listOf(phoneStep(whisper)),languages=setOf("ta"),flipped=true)
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(listOf(RecognizerKey.of(c,whisper,"")),keys.toList());assertEquals("the key is the one the parts ask for",0,ownLoads.get())
        assertEquals(3,shared.single().decodes.get())
        ctl.close()
    }
    @Test fun `with the speed switch off every part loads its own model, as before`()=runTest(dispatcher) {
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF,false).commit()
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(0,runLoads.get());assertEquals(3,ownLoads.get());assertTrue(shared.isEmpty())
        owned.forEach {assertEquals(1,it.decodes.get())}
        ctl.close()
    }
    @Test fun `with the phone short of memory every part loads its own model, as before`()=runTest(dispatcher) {
        low=true
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(0,runLoads.get());assertEquals(3,ownLoads.get())
        ctl.close()
    }
    @Test fun `a memory reading that fails starts no run load`()=runTest(dispatcher) {
        val ctl=controller(memory={error("cannot read")})
        ctl.recover(take(2).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(0,runLoads.get());assertEquals(2,ownLoads.get())
        ctl.close()
    }
    @Test fun `another recognizer that is still alive means no run load, and the parts load their own`()=runTest(dispatcher) {
        val holder=TakeRecognizer();holder.preload(RecognizerKey("other-model","","x")) {Fake()}
        try {
            val end=System.nanoTime()+60_000_000_000L;while(TakeRecognizer.alive.get()==0 && System.nanoTime()<end)Thread.sleep(5)
            val ctl=controller()
            ctl.recover(take(2).recording!!);untilPhase(ctl,StudioPhase.READY)
            assertEquals(0,runLoads.get());assertEquals(2,ownLoads.get())
            ctl.close()
        } finally {holder.close()}
    }
    @Test fun `a run whose first step is a cloud step loads nothing early`()=runTest(dispatcher) {
        val cloud=RouteStep(FlowStep("cloud",addedAt=1),"Cloud","whisper",FakeEngine {SpeechOutcome.Text("part",null)})
        val ctl=controller(steps=listOf(cloud,phoneStep()),memory={false})
        ctl.recover(take(2).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals("audio and the model never go to a step the user did not choose first",0,runLoads.get());assertEquals(0,ownLoads.get())
        ctl.close()
    }
    @Test fun `a cancel during the run closes the recognizer and gives the count back`()=runTest(dispatcher) {
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        runLoader={Fake().also {f->f.onDecode={entered.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS);Unit};shared+=f}}
        val ctl=controller()
        try {
            ctl.recover(take(3).recording!!)
            // The test thread is the main thread of the controller: let it run while waiting for the decode.
            var waited=0;while(entered.count>0L && waited++<500) {runCurrent();Thread.sleep(10)}
            assertEquals("a decode started",0L,entered.count)
            ctl.cancel()
            // Closed while the decode is still blocked: it is Cancel that closed it, not the run's own end.
            awaitClosed(shared.single())
        } finally {release.countDown()}
        ctl.close()
    }
    @Test fun `a cancel while the run's load is still running closes its result when it ends`()=runTest(dispatcher) {
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        runLoader={entered.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS);Fake().also {shared+=it}}
        val ctl=controller()
        try {
            ctl.recover(take(3).recording!!)
            var waited=0;while(entered.count>0L && waited++<500) {runCurrent();Thread.sleep(10)}
            assertEquals("the run's load started",0L,entered.count)
            ctl.cancel()
        } finally {release.countDown()}
        // The load ends after the cancel: it must close what it loaded, and no part may ever reach it. tearDown checks that the count returns to 0.
        val end=System.nanoTime()+60_000_000_000L;while(shared.isEmpty() && System.nanoTime()<end)Thread.sleep(10)
        awaitClosed(shared.single())
        assertEquals(0,shared.single().decodes.get());assertEquals(1,runLoads.get());assertEquals(0,ownLoads.get())
        ctl.close()
    }
    @Test fun `a cancel after the first part closes the recognizer and sends no further part`()=runTest(dispatcher) {
        val second=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        runLoader={Fake().also {f->f.onDecode={if(f.decodes.get()==2) {second.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS)};Unit};shared+=f}}
        val ctl=controller();var job:Job?=null
        try {
            ctl.recover(take(4).recording!!)
            var waited=0;while(second.count>0L && waited++<500) {runCurrent();Thread.sleep(10)}
            assertEquals("the second part is being decoded",0L,second.count)
            job=ctl.processingJobForTest();assertNotNull("a processing job was running",job)
            ctl.cancel()
            awaitClosed(shared.single())
        } finally {release.countDown()}
        // The blocked decode ends after the close; the run is cancelled, so no third part is sent. Wait for what can be seen: the processing job is over.
        val end=System.nanoTime()+60_000_000_000L;while(!job!!.isCompleted && System.nanoTime()<end) {runCurrent();Thread.sleep(1)}
        assertTrue("the processing job ended",job.isCompleted)
        assertEquals(2,shared.single().decodes.get());assertEquals(1,runLoads.get());assertEquals(0,ownLoads.get())
        ctl.close()
    }
    @Test fun `a run whose parts are all saved loads no model, and polishing starts with nothing loaded`()=runTest(dispatcher) {
        // The app was ended during phone polishing: the recording is left transcribing with every part saved. The recovery sends no part.
        val pcm=take(3);val id=pcm.recording!!.id
        repeat(3) {store.text(id,it,StudioText("part"))}
        store.modify(id) {it.copy(status="transcribing")}
        var loadsAtPolish=-1
        val ctl=controller(cleaner=DictationCleaner {_,_,_,_,_->loadsAtPolish=runLoads.get()+ownLoads.get();DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)})
        ctl.recover(store.get(id));untilPhase(ctl,StudioPhase.READY)
        assertEquals("polishing ran",0,loadsAtPolish);assertEquals(0,runLoads.get());assertEquals(0,ownLoads.get())
        ctl.close()
    }
    @Test fun `starting a run reads no recording from the store on the main thread`()=runTest(dispatcher) {
        // The store decrypts under a lock that a writer holds across an fsync: process() runs on the main thread and must not wait for it.
        val mainThread=Thread.currentThread();var watching=false
        val reads=java.util.Collections.synchronizedList(mutableListOf<String>())
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val inner=AesHistoryCipher {key}
        val cipher=object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray)=inner.encrypt(bytes,aad)
            override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {if(watching && Thread.currentThread()===mainThread)reads+=String(aad);return inner.decrypt(bytes,aad)}
        }
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"run-recognizer-main-${UUID.randomUUID()}"),cipher)
        val ctl=controller()
        // A recovered recording that still has parts to send, and one whose parts are all saved.
        val partial=take(3)
        watching=true;ctl.recover(partial.recording!!);watching=false
        assertEquals("recover read the store on the main thread: $reads",emptyList<String>(),reads.toList())
        untilPhase(ctl,StudioPhase.READY)
        awaitEarlierRunsGone()
        val saved=take(2);repeat(2) {store.text(saved.recording!!.id,it,StudioText("part"))};store.modify(saved.recording!!.id) {it.copy(status="transcribing")}
        val recovered=store.get(saved.recording!!.id)
        watching=true;ctl.recover(recovered);watching=false
        assertEquals("recover read the store on the main thread: $reads",emptyList<String>(),reads.toList())
        untilPhase(ctl,StudioPhase.READY)
        ctl.close()
    }
    @Test fun `Retry reads no recording from the store on the main thread`()=runTest(dispatcher) {
        val mainThread=Thread.currentThread();var watching=false
        val reads=java.util.Collections.synchronizedList(mutableListOf<String>())
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val inner=AesHistoryCipher {key}
        val cipher=object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray)=inner.encrypt(bytes,aad)
            override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {if(watching && Thread.currentThread()===mainThread)reads+=String(aad);return inner.decrypt(bytes,aad)}
        }
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"run-recognizer-main-${UUID.randomUUID()}"),cipher)
        low=true;ownLoader={throw ModelLoadException(ModelLoadFailure.MEMORY)}
        val mic=Mic();val ctl=controller(mic)
        ctl.start();mic.done(take(3));settle(ctl)
        assertEquals(StudioPhase.ERROR,ctl.state.value.phase);assertTrue(ctl.state.value.retry)
        low=false;ownLoader={Fake().also {owned+=it}}
        awaitEarlierRunsGone()
        watching=true;ctl.retry();watching=false
        assertEquals("Retry read the store on the main thread: $reads",emptyList<String>(),reads.toList())
        untilPhase(ctl,StudioPhase.READY)
        assertEquals(1,runLoads.get())
        ctl.close()
    }
    @Test fun `polishing waits for a run load that no part used, so the two models are never loaded together`()=runTest(dispatcher) {
        // Part 1 is saved and part 2 is silent: a part is missing from the store, so the run loads, but nothing is ever sent to the engine.
        // A load that has not begun when the run ends is skipped on purpose, so the run must not read a part before its load has begun: the store holds every
        // read off the main thread until the loader was entered, and the test then waits for what it can see and not for how fast the load thread starts.
        val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val mainThread=Thread.currentThread()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val inner=AesHistoryCipher {key}
        val gated=object:HistoryCipher {
            override fun encrypt(bytes:ByteArray,aad:ByteArray)=inner.encrypt(bytes,aad)
            override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {if(Thread.currentThread()!==mainThread)entered.await(60,java.util.concurrent.TimeUnit.SECONDS);return inner.decrypt(bytes,aad)}
        }
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"run-recognizer-gated-${UUID.randomUUID()}"),gated)
        val id=UUID.randomUUID().toString();store.create(id,16000)
        store.append(id,TestPcm.speechMs(5_000));store.append(id,TestPcm.silence(25_000));store.append(id,TestPcm.silence(30_000))
        store.text(id,0,StudioText("part"));store.modify(id) {it.copy(status="transcribing")}
        runLoader={entered.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS);Fake().also {shared+=it}}
        val polishing=java.util.concurrent.CountDownLatch(1);var closedAtPolish:Boolean?=null
        val ctl=controller(cleaner=DictationCleaner {_,_,_,_,_->closedAtPolish=shared.singleOrNull()?.closed;polishing.countDown();DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)})
        try {
            ctl.recover(store.get(id))
            var waited=0;while(entered.count>0L && waited++<500) {runCurrent();Thread.sleep(10)}
            assertEquals("the run's load started",0L,entered.count)
            // The one bounded negative check of this file: something that must not happen has nothing to wait for, so the main thread is run for 300 ms and polishing must still be waiting.
            repeat(30) {runCurrent();Thread.sleep(10)}
            assertEquals("polishing must not start while the speech model is still loading",1L,polishing.count)
        } finally {release.countDown()}
        untilPhase(ctl,StudioPhase.READY)
        assertEquals("the model was gone when polishing started",true,closedAtPolish);assertEquals(0,ownLoads.get())
        ctl.close()
    }
    @Test fun `the end of a live recording whose early load was skipped still loads per part`()=runTest(dispatcher) {
        // Only Retry, a recovered recording and Transcribe again load once for the run: a live take that could not preload at its start is unchanged.
        low=true
        val mic=Mic();val ctl=controller(mic)
        ctl.start();low=false
        mic.done(take(2));untilPhase(ctl,StudioPhase.READY)
        assertEquals(0,runLoads.get());assertEquals(2,ownLoads.get())
        ctl.close()
    }

    // ---- a failed load of the run's recognizer is reported once, with its reason ----------------------------------------------------------
    @Test fun `a run recognizer that runs out of memory reports it once, with its reason`()=runTest(dispatcher) {
        runLoader={throw ModelLoadException(ModelLoadFailure.MEMORY)};ownLoader={throw ModelLoadException(ModelLoadFailure.MEMORY)}
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.ERROR)
        assertEquals(c.getString(R.string.speech_model_out_of_memory),ctl.state.value.message)
        assertEquals(ModelLoadFailure.MEMORY,ctl.state.value.failure?.loadFailure)
        assertEquals(1,runLoads.get());assertEquals("the first part reported it and the run stopped: no load per part",1,ownLoads.get())
        ctl.close()
    }
    @Test fun `a run recognizer whose files are unusable reports it once, with its reason`()=runTest(dispatcher) {
        runLoader={null};ownLoader={null}
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.ERROR)
        assertEquals(c.getString(R.string.speech_model_files_unusable),ctl.state.value.message)
        assertEquals(ModelLoadFailure.FILES,ctl.state.value.failure?.loadFailure)
        assertEquals(1,runLoads.get());assertEquals(1,ownLoads.get())
        ctl.close()
    }
    @Test fun `a run recognizer that cannot start the speech library reports the generic failure once`()=runTest(dispatcher) {
        runLoader={throw ModelLoadException(ModelLoadFailure.RUNTIME)};ownLoader={throw ModelLoadException(ModelLoadFailure.RUNTIME)}
        val ctl=controller()
        ctl.recover(take(3).recording!!);untilPhase(ctl,StudioPhase.ERROR)
        assertEquals(ModelLoadFailure.RUNTIME,ctl.state.value.failure?.loadFailure)
        assertEquals(1,runLoads.get());assertEquals("the first part reported it and the run stopped: no load per part",1,ownLoads.get())
        // No reason of its own: downloading the model again would not help, so the take shows the generic speech failure.
        val shown=ctl.state.value.message
        assertNotEquals(c.getString(R.string.speech_model_out_of_memory),shown);assertNotEquals(c.getString(R.string.speech_model_files_unusable),shown)
        assertEquals(Problems.speech(ctl.state.value.failure?.kind),shown)
        ctl.close()
    }
    @Test fun `when only the run recognizer fails to load, the first part's own load carries the run`()=runTest(dispatcher) {
        // The run's early load is an optimisation: when it fails the part loads its own, exactly as without it, and that one succeeds.
        runLoader={throw ModelLoadException(ModelLoadFailure.MEMORY)}
        val ctl=controller()
        ctl.recover(take(1).recording!!);untilPhase(ctl,StudioPhase.READY)
        assertEquals(1,runLoads.get());assertEquals(1,ownLoads.get());assertEquals(1,owned.single().decodes.get())
        ctl.close()
    }
}
