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
import javax.crypto.KeyGenerator

/** onphone-speed S2a: when a take may load the speech model early, and that the model never outlives the take. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SpeechPreloadTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private class Fake:AutoCloseable {@Volatile var closed=false;override fun close() {closed=true}}
    private val made=java.util.Collections.synchronizedList(mutableListOf<Fake>())
    private var low=false
    private class Mic:StudioAudioSource {
        private var done:((CapturedAudio)->Unit)?=null;var fail:((String)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete;fail=onError}
        override fun stop() {}
        override fun cancel() {}
        fun finish(data:CapturedAudio) {done!!(data)}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit();SpeedFlags.preload=true;PhoneOnly.set(c,false)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"preload-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @After fun tearDown() {
        SpeedFlags.preload=true;PhoneOnly.set(c,false)
        // No test may leave a recognizer counted: a leak would turn preloading off for the rest of the process.
        val end=System.nanoTime()+60_000_000_000L;while(TakeRecognizer.alive.get()!=0 && System.nanoTime()<end)Thread.sleep(10)
        assertEquals("recognizers still counted after the test",0,TakeRecognizer.alive.get())
    }
    private fun awaitIdle() {val end=System.nanoTime()+60_000_000_000L;while(TakeRecognizer.alive.get()!=0 && System.nanoTime()<end)Thread.sleep(10);assertEquals(0,TakeRecognizer.alive.get())}

    private fun cloud()=RouteStep(FlowStep("cloud",addedAt=1),"Cloud","whisper",FakeEngine())
    private fun phone()=RouteStep(FlowStep(PHONE_TARGET,addedAt=0,id="p"),"This phone","phone-model",PhoneEngine(c,"phone-model"))
    private fun route(vararg steps:RouteStep,cleanup:Boolean=false)=StudioRoute(false,"m","First",steps=steps.toList(),run=FlowRun(),
        automaticCleanup=if(cleanup)DictationCleanupRoute(onPhone=true) else null)
    private val speech=StudioSpeechProcessor {_,_->StudioText("hello world")}
    private val plainCleaner=DictationCleaner {_,_,_,_,_->DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)}
    private fun controller(route:StudioRoute,mic:Mic,processor:StudioSpeechProcessor=speech,cleaner:DictationCleaner=plainCleaner)=
        main.own(StudioController(c,history,{mic},processor,{route},{true},cleaner,
            recognizerLoader={_,_->Fake().also {made+=it}},lowMemory={low}))
    private fun TestScope.settle(controller:StudioController) {
        awaitTrue("the take to leave PROCESSING and RECORDING",seen={"${controller.state.value.phase} ${controller.state.value.message}"}) {
            runCurrent();controller.state.value.phase!=StudioPhase.PROCESSING && controller.state.value.phase!=StudioPhase.RECORDING
        }
    }
    private fun awaitLoaded(n:Int) {val end=System.nanoTime()+60_000_000_000L;while(made.size<n && System.nanoTime()<end)Thread.sleep(10);assertEquals(n,made.size)}
    private fun awaitClosed(f:Fake) {val end=System.nanoTime()+60_000_000_000L;while(!f.closed && System.nanoTime()<end)Thread.sleep(10);assertTrue("closed",f.closed)}

    // ---- the conditions ---------------------------------------------------------------------------------------------------------------
    @Test fun `This phone first does start one load`()=runTest(dispatcher) {
        val ctl=controller(route(phone(),cloud()),Mic());ctl.start()
        assertTrue(ctl.preloading);awaitLoaded(1);ctl.close()
    }
    @Test fun `the preload gets the core count read once, and its holder remembers it`()=runTest(dispatcher) {
        var reads=0;var passed=-1
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            recognizerLoader={_,t->passed=t;Fake().also {made+=it}},lowMemory={false},speechThreads={reads++;3}))
        ctl.start();awaitLoaded(1);assertEquals(1,reads);assertEquals(3,passed);ctl.close()
    }
    @Test fun `a cloud or server first eligible step starts no preload, even with This phone behind it`()=runTest(dispatcher) {
        // The G7 guard: nothing loads before Stop unless the first eligible step is This phone.
        val ctl=controller(route(cloud(),phone()),Mic());ctl.start()
        assertFalse(ctl.preloading);Thread.sleep(150);assertTrue(made.isEmpty());ctl.close()
    }
    @Test fun `a cloud step that the flow skips for a reason known at the start lets This phone behind it preload`()=runTest(dispatcher) {
        PhoneOnly.set(c,true)
        val ctl=controller(route(cloud(),phone()),Mic());ctl.start()
        assertTrue(ctl.preloading);awaitLoaded(1);ctl.close()
    }
    @Test fun `a route with no steps preloads only when it is the phone`()=runTest(dispatcher) {
        val none=controller(StudioRoute(false,"m","Cloud",server=null),Mic());none.start();assertFalse(none.preloading);none.close()
        val local=controller(StudioRoute(true,"phone-model","This phone"),Mic());local.start();assertTrue(local.preloading);awaitLoaded(1);local.close()
    }
    @Test fun `low memory starts none`()=runTest(dispatcher) {
        low=true;val ctl=controller(route(phone()),Mic());ctl.start()
        assertFalse(ctl.preloading);Thread.sleep(150);assertTrue(made.isEmpty());ctl.close()
    }
    @Test fun `the user switch off starts none, and so does the flag off`()=runTest(dispatcher) {
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF,false).commit()
        val off=controller(route(phone()),Mic());off.start();assertFalse(off.preloading);off.close()
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF,true).commit();SpeedFlags.preload=false
        val flagOff=controller(route(phone()),Mic());flagOff.start();assertFalse(flagOff.preloading);flagOff.close()
        Thread.sleep(150);assertTrue(made.isEmpty())
    }
    @Test fun `a meeting starts none`()=runTest(dispatcher) {
        // A real meeting start: visible screen, a meeting store and a library, so the start is accepted and does everything it does.
        val library=MeetingTestSupport.library()
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            meetingStore={MeetingTestSupport.meetings(c)},recordings={library},visible={true},
            recognizerLoader={_,_->Fake().also {made+=it}},lowMemory={false}))
        try {
            assertEquals(MeetingStart.Started,ctl.startMeeting());runCurrent()
            assertEquals("meeting",ctl.state.value.source)
            assertFalse(ctl.preloading);Thread.sleep(150);assertTrue(made.isEmpty())
        } finally {ctl.close();RecordingLease.release("none")}
    }
    @Test fun `memory that cannot be read counts as low, so nothing loads early`()=runTest(dispatcher) {
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            recognizerLoader={_,_->Fake().also {made+=it}},lowMemory={error("cannot read")}))
        ctl.start();assertFalse(ctl.preloading);Thread.sleep(150);assertTrue(made.isEmpty());ctl.close()
    }
    @Test fun `On this phone only switched off during the take releases the early load, which the flow would no longer use`()=runTest(dispatcher) {
        PhoneOnly.set(c,true)
        val mic=Mic();val ctl=controller(route(cloud(),phone()),mic);ctl.start();assertTrue(ctl.preloading);awaitLoaded(1)
        PhoneOnly.set(c,false)    // the cloud step is first again when audio is sent
        ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(ctl)
        awaitClosed(made.single());ctl.close()
    }

    // ---- the recognizer never outlives its take ----------------------------------------------------------------------------------------
    @Test fun `it is handed to the speech step and closed when speech is done, before polishing starts`()=runTest(dispatcher) {
        val mic=Mic();var seen:TakeRecognizer?=null;var closedAtPolish:Boolean?=null
        val ctl=controller(route(phone(),cleanup=true),mic,{a,_->seen=a.recognizer;StudioText("hello world")},
            DictationCleaner {_,_,_,_,_->closedAtPolish=made.single().closed;DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)})
        ctl.start();awaitLoaded(1);ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(ctl)
        assertEquals(StudioPhase.READY,ctl.state.value.phase);assertNotNull(seen);assertEquals(true,closedAtPolish)
        ctl.close()
    }
    @Test fun `cancel closes it`()=runTest(dispatcher) {
        val ctl=controller(route(phone()),Mic());ctl.start();awaitLoaded(1);ctl.cancel()
        awaitClosed(made.single());assertFalse(ctl.preloading)
    }
    @Test fun `cancel while a load is still running closes it when the load finishes`()=runTest(dispatcher) {
        val release=java.util.concurrent.CountDownLatch(1);val entered=java.util.concurrent.CountDownLatch(1);val slow=Fake()
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            recognizerLoader={_,_->entered.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS);slow},lowMemory={false}))
        ctl.start();assertTrue("the load is running",entered.await(60,java.util.concurrent.TimeUnit.SECONDS))
        ctl.cancel();assertFalse(slow.closed);release.countDown();awaitClosed(slow)
    }
    @Test fun `cancel before the load has started means the loader is never called`()=runTest(dispatcher) {
        val loads=java.util.concurrent.atomic.AtomicInteger();val busy=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        // Keep the one shared load thread busy with something that is not a take, so the take's load is still queued when the cancel lands.
        CoroutineScope(TakeRecognizer.LOAD_THREAD).launch {busy.countDown();release.await(120,java.util.concurrent.TimeUnit.SECONDS)}
        assertTrue(busy.await(60,java.util.concurrent.TimeUnit.SECONDS))
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            recognizerLoader={_,_->loads.incrementAndGet();Fake()},lowMemory={false}))
        ctl.start();assertTrue(ctl.preloading);ctl.cancel()
        release.countDown();awaitIdle();Thread.sleep(100)
        assertEquals("a load queued for a cancelled take never calls the loader",0,loads.get())
    }

    // ---- no preload while another recognizer is alive, and the count never leaks -------------------------------------------------------
    @Test fun `while the last take's recognizer is still closing, the next take starts no preload, and after the close it preloads again`()=runTest(dispatcher) {
        val closing=java.util.concurrent.CountDownLatch(1);val closeEntered=java.util.concurrent.CountDownLatch(1)
        val slowClose=object:AutoCloseable {override fun close() {closeEntered.countDown();closing.await(120,java.util.concurrent.TimeUnit.SECONDS)}}
        var first=true
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,
            recognizerLoader={_,_->if(first){first=false;slowClose} else Fake().also {made+=it}},lowMemory={false}))
        ctl.start();val end=System.nanoTime()+60_000_000_000L;while(TakeRecognizer.alive.get()==0 && System.nanoTime()<end)Thread.sleep(5)
        Thread.sleep(100);ctl.cancel()                                   // the close of take 1 is now blocked in the background
        assertTrue(closeEntered.await(60,java.util.concurrent.TimeUnit.SECONDS))
        ctl.start();assertFalse("take 2 must not preload next to a model that is still closing",ctl.preloading);Thread.sleep(100);assertTrue(made.isEmpty())
        ctl.cancel();closing.countDown();awaitIdle()
        ctl.start();assertTrue(ctl.preloading);awaitLoaded(1);ctl.close()
    }
    @Test fun `a stuck load in one take does not make the next take wait, it loads at Stop`()=runTest(dispatcher) {
        val stuck=java.util.concurrent.CountDownLatch(1);val entered=java.util.concurrent.CountDownLatch(1);var first=true
        val mic=Mic();var seen:TakeRecognizer?=null
        val ctl=main.own(StudioController(c,history,{mic},{a,_->seen=a.recognizer;StudioText("hello world")},{route(phone())},{true},plainCleaner,
            recognizerLoader={_,_->if(first){first=false;entered.countDown();stuck.await(120,java.util.concurrent.TimeUnit.SECONDS)};Fake()},lowMemory={false}))
        try {
            ctl.start();assertTrue(entered.await(60,java.util.concurrent.TimeUnit.SECONDS));ctl.cancel()
            ctl.start();assertFalse(ctl.preloading)
            ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(ctl)
            assertEquals("take 2 finished while take 1's load is still stuck",StudioPhase.READY,ctl.state.value.phase);assertNull(seen)
        } finally {stuck.countDown()}
        awaitIdle();ctl.close()
    }
    @Test fun `the count returns to zero after speech done, after a cancel, and after a failed load`()=runTest(dispatcher) {
        // load then speech done
        val mic=Mic();val a=controller(route(phone()),mic);a.start();awaitLoaded(1);assertEquals(1,TakeRecognizer.alive.get())
        a.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(a);awaitIdle();a.close()
        // load then cancel
        val b=controller(route(phone()),Mic());b.start();awaitLoaded(2);b.cancel();awaitIdle();b.close()
        // a failed load, by an exception and by nothing
        val boom=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,recognizerLoader={_,_->error("native")},lowMemory={false}))
        boom.start();awaitIdle();boom.cancel()
        val none=main.own(StudioController(c,history,{Mic()},speech,{route(phone())},{true},plainCleaner,recognizerLoader={_,_->null},lowMemory={false}))
        none.start();awaitIdle();none.cancel();awaitIdle()
    }
    @Test fun `a recording error closes it`()=runTest(dispatcher) {
        val mic=Mic();val ctl=controller(route(phone()),mic);ctl.start();awaitLoaded(1)
        mic.fail!!("Microphone lost");runCurrent()
        assertEquals(StudioPhase.ERROR,ctl.state.value.phase);awaitClosed(made.single());ctl.close()
    }
    @Test fun `a take with no speech heard closes it`()=runTest(dispatcher) {
        val mic=Mic();val ctl=controller(route(phone()),mic);ctl.start();awaitLoaded(1)
        ctl.stop();mic.finish(CapturedAudio(TestPcm.silence(1000)));settle(ctl)
        assertEquals(StudioPhase.ERROR,ctl.state.value.phase);awaitClosed(made.single());ctl.close()
    }
    @Test fun `a refused start closes it`()=runTest(dispatcher) {
        val ctl=controller(route(phone()),Mic());ctl.start();awaitLoaded(1)
        ctl.startRefused(ForegroundStartRefused(SecurityException("no")));awaitClosed(made.single());ctl.close()
    }
    @Test fun `a speech failure closes it, and a retry loads one for its own run`()=runTest(dispatcher) {
        val mic=Mic();var calls=0;var seenByRetry:TakeRecognizer?=null
        val ctl=controller(route(phone()),mic,{a,_->if(calls++==0)error("busy");seenByRetry=a.recognizer
            // The run's load starts on its own thread: the take is not over until that load has finished, or the take could end before the load ever began.
            runBlocking {assertTrue("the run's load finished",a.recognizer!!.awaitLoaded())}
            StudioText("hello world")})
        ctl.start();awaitLoaded(1);ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()));settle(ctl)
        assertEquals(StudioPhase.ERROR,ctl.state.value.phase);awaitClosed(made.first());awaitIdle()    // the retry preloads only once the last recognizer is gone
        ctl.retry();settle(ctl);assertEquals(StudioPhase.READY,ctl.state.value.phase)
        assertNotNull("the retry's run holds its own recognizer",seenByRetry);assertEquals(2,made.size);awaitClosed(made[1]);assertNotSame(made[0],made[1]);ctl.close()
    }
    @Test fun `starting the next take closes the last one and the controller close closes it`()=runTest(dispatcher) {
        val ctl=controller(route(phone()),Mic());ctl.start();awaitLoaded(1)
        ctl.cancel();awaitClosed(made[0]);awaitIdle()      // a take preloads only once the last recognizer is gone
        ctl.start();awaitLoaded(2);assertFalse(made[1].closed)
        ctl.close();awaitClosed(made[1])
    }
    @Test fun `a take ended by the recording service stop closes it`()=runTest(dispatcher) {
        // The service's non user stop (stop(measured=false)) runs the take like any other stop, and speech done closes it.
        val mic=Mic();val ctl=controller(route(phone()),mic);ctl.start();awaitLoaded(1)
        ctl.stop(measured=false);mic.finish(CapturedAudio(TestPcm.speech1s()));settle(ctl)
        assertEquals(StudioPhase.READY,ctl.state.value.phase);awaitClosed(made.single());ctl.close()
    }
}
