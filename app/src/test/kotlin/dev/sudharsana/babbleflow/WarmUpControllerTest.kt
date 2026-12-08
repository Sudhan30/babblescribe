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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** onphone-speed S3a at the controller: when a take sends the polishing warm-up, and when it must not. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class WarmUpControllerTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private val gib=1024L*1024*1024
    private val sent=CopyOnWriteArrayList<String>()
    private var memory=8*gib to 4*gib
    private var skip:LocalPolishPlan.Skip?=null
    private val modelId=LocalPolishModels.GEMMA_4_E2B.id
    private class Mic:StudioAudioSource {
        private var done:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
        fun finish(data:CapturedAudio) {done!!(data)}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        awaitNoRecognizers()
        c.appPrefs().edit().clear().commit();SpeedFlags.warmUp=true;SpeedFlags.preload=true;PhoneOnly.set(c,false)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"warm-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    /** A take preloads only while no other recognizer is alive, so every test starts from none and says so if one was left behind. */
    private fun awaitNoRecognizers() {
        val end=System.nanoTime()+60_000_000_000L;while(TakeRecognizer.alive.get()!=0 && System.nanoTime()<end)Thread.sleep(10)
        assertEquals("recognizers still counted",0,TakeRecognizer.alive.get())
    }
    @After fun tearDown() {
        SpeedFlags.warmUp=true;SpeedFlags.preload=true;PhoneOnly.set(c,false)
        awaitNoRecognizers()
    }

    private val phoneStep=DictationCleanupRoute(phoneModel=true,phoneModelId=modelId)
    private val cloudProfile=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true)
    private fun route(cleanup:DictationCleanupRoute?,speechPhone:Boolean=false)=StudioRoute(false,"m","First",automaticCleanup=cleanup,
        steps=if(speechPhone)listOf(RouteStep(FlowStep(PHONE_TARGET,addedAt=0,id="p"),"This phone","phone-model",PhoneEngine(c,"phone-model"))) else emptyList(),run=FlowRun())
    private val speech=StudioSpeechProcessor {_,_->StudioText("hello world")}
    private val cleaner=DictationCleaner {_,_,_,_,_->DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT,cleanedSections=1,totalSections=1)}
    private fun controller(route:StudioRoute,mic:Mic=Mic(),speechProcessor:StudioSpeechProcessor=speech,sender:suspend (String,String,()->Boolean)->Unit={id,_,_->sent+=id},
        loader:(RecognizerKey,Int)->AutoCloseable?={_,_->AutoCloseable {}},
        meetingStore:(()->MeetingStore?)?=null)=
        main.own(StudioController(c,history,{mic},speechProcessor,{route},{true},cleaner,
            recognizerLoader=loader,lowMemory={false},warmUpSender=sender,memoryFacts={memory},warmSkip={skip}))
    private fun TestScope.awaitSent(n:Int) {awaitTrue("$n warm-up(s) sent",seen={"sent ${sent.toList()}"}) {runCurrent();sent.size>=n}}
    private fun TestScope.assertNoneSent() {Thread.sleep(200);runCurrent();Thread.sleep(50);runCurrent();assertTrue("a warm-up was sent: $sent",sent.isEmpty())}

    @Test fun `a take whose first polishing step is This phone sends one warm-up for that model`()=runTest(dispatcher) {
        val ctl=controller(route(phoneStep));ctl.start();awaitSent(1);assertEquals(listOf(modelId),sent.toList());ctl.close()
    }

    @Test fun `a cloud or server first eligible step sends no warm-up, even with This phone behind it`()=runTest(dispatcher) {
        // The G7 guard of the polishing side: nothing loads early unless the first eligible polishing step is This phone.
        val cloudFirst=cloudProfile.let {DictationCleanupRoute(profile=it,key="k",then=listOf(phoneStep))}
        val a=controller(route(cloudFirst));a.start();assertNoneSent();a.close()
        val serverFirst=DictationCleanupRoute(paired=ServerConfig("https://speech.example","m","auto",true,allowNoKey=true),then=listOf(phoneStep))
        val b=controller(route(serverFirst));b.start();assertNoneSent();b.close()
    }

    @Test fun `a private take drops its cloud step, so This phone becomes the first eligible one and warms`()=runTest(dispatcher) {
        val cloudFirst=DictationCleanupRoute(profile=cloudProfile,key="k",then=listOf(phoneStep))
        val ctl=controller(route(cloudFirst));ctl.privateSession(true);ctl.start();awaitSent(1);assertEquals(listOf(modelId),sent.toList());ctl.close()
    }

    @Test fun `a meeting sends no warm-up`()=runTest(dispatcher) {
        val library=MeetingTestSupport.library()
        val ctl=main.own(StudioController(c,history,{Mic()},speech,{route(phoneStep)},{true},cleaner,
            meetingStore={MeetingTestSupport.meetings(c)},recordings={library},visible={true},
            lowMemory={false},warmUpSender={id,_,_->sent+=id},memoryFacts={memory},warmSkip={skip}))
        try {
            assertEquals(MeetingStart.Started,ctl.startMeeting());runCurrent()
            assertEquals("meeting",ctl.state.value.source);assertNoneSent()
        } finally {ctl.close();RecordingLease.release("none")}
    }

    @Test fun `no warm-up while the phone is small, short of memory, hot, or the switch or flag is off, or the style is custom`()=runTest(dispatcher) {
        memory=6*gib to 4*gib;controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        memory=8*gib to 2*gib;controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        memory=8*gib to 4*gib;skip=LocalPolishPlan.Skip.entries.first();controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        skip=null;c.appPrefs().edit().putBoolean(SpeedFlags.PREF,false).commit();controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF,true).commit();SpeedFlags.warmUp=false;controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        SpeedFlags.warmUp=true;controller(route(phoneStep.copy(style=PolishStyle(PolishStyles.CUSTOM,"Write it formally")))).also {it.start();assertNoneSent();it.close()}
        controller(route(null)).also {it.start();assertNoneSent();it.close()}
    }

    @Test fun `it waits for the speech preload to finish, and a Stop before that sends none`()=runTest(dispatcher) {
        val release=CountDownLatch(1);val entered=CountDownLatch(1)
        val slow:(RecognizerKey,Int)->AutoCloseable?={_,_->entered.countDown();release.await(120,TimeUnit.SECONDS);AutoCloseable {}}
        val first=controller(route(phoneStep,speechPhone=true),loader=slow);first.start()
        assertTrue(entered.await(60,TimeUnit.SECONDS));assertNoneSent()                   // the model is still loading: no warm-up yet
        release.countDown();awaitSent(1);first.close();awaitNoRecognizers()      // a take preloads only once the last recognizer is gone
        // Stop while the preload is still running: by the time it finishes the take is no longer recording, so nothing is sent.
        sent.clear();val release2=CountDownLatch(1);val entered2=CountDownLatch(1);val mic=Mic()
        val second=controller(route(phoneStep,speechPhone=true),mic,loader={_,_->entered2.countDown();release2.await(120,TimeUnit.SECONDS);AutoCloseable {}})
        second.start();assertTrue(entered2.await(60,TimeUnit.SECONDS));second.stop();mic.finish(CapturedAudio(TestPcm.speech1s()))
        release2.countDown();assertNoneSent();second.close()
    }

    @Test fun `phone speech with no preload or a failed load sends no warm-up, and cloud speech with phone polishing does`()=runTest(dispatcher) {
        // The polishing engine loads only after this take's speech model has loaded: no phone has both models loading at once.
        SpeedFlags.preload=false
        controller(route(phoneStep,speechPhone=true)).also {it.start();assertNoneSent();it.close()}
        SpeedFlags.preload=true
        controller(route(phoneStep,speechPhone=true),loader={_,_->null}).also {it.start();assertNoneSent();it.close()}
        controller(route(phoneStep,speechPhone=true),loader={_,_->error("native")}).also {it.start();assertNoneSent();it.close()}
        // Cloud speech: no speech model loads in this take, so there is nothing to wait for.
        val cloudSpeech=StudioRoute(false,"m","First",automaticCleanup=phoneStep,
            steps=listOf(RouteStep(FlowStep("cloud",addedAt=1),"Cloud","whisper",FakeEngine())),run=FlowRun())
        controller(cloudSpeech).also {it.start();awaitSent(1);it.close()}
        awaitNoRecognizers()
        // And phone speech whose model did load warms (the loader here returns a model at once).
        sent.clear();awaitNoRecognizers()      // the controllers above are closing their recognizers in the background
        controller(route(phoneStep,speechPhone=true)).also {it.start();awaitSent(1);it.close()}
    }

    @Test fun `a cancelled take cancels a warm-up that is still running, and a failing warm-up shows no error`()=runTest(dispatcher) {
        val started=CountDownLatch(1);var cancelled=false
        val hang:suspend (String,String,()->Boolean)->Unit={_,_,_->started.countDown();try {awaitCancellation()} catch(e:CancellationException) {cancelled=true;throw e}}
        val a=controller(route(phoneStep),sender=hang);a.start()
        awaitTrue("the warm-up started",seen={"started.count=${started.count}"}) {runCurrent();started.count==0L}
        assertEquals(0L,started.count);a.cancel();runCurrent();assertTrue("the warm-up was cancelled with the take",cancelled);a.close()
        val b=controller(route(phoneStep),sender={id,_,_->sent+=id;error("engine failed")});b.start();awaitSent(1);runCurrent()
        assertEquals(StudioPhase.RECORDING,b.state.value.phase);assertNull(b.state.value.failure);b.close()
    }

    @Test fun `a Stop during the readiness check means nothing is sent`()=runTest(dispatcher) {
        val gate=CompletableDeferred<Unit>();val checking=CountDownLatch(1);val polished=java.util.concurrent.atomic.AtomicInteger()
        val runner=object:LocalPhoneRunner {
            override suspend fun verified(modelId:String)=true
            override suspend fun ready(modelId:String):Boolean {checking.countDown();gate.await();return true}
            override fun engineProbablyWarm()=false
            override suspend fun polish(modelId:String,system:String,user:String,maxTokens:Int,deadlineMs:Long):LocalPolishHost.Result {polished.incrementAndGet();return LocalPolishHost.Result(1,LocalPolishHost.Kind.OK)}
            override fun conditions()=LocalPolishPlan.Conditions(0,80,false,false,false)
        }
        val mic=Mic();val ctl=controller(route(phoneStep),mic,sender={id,style,wanted->LocalPolishWarmup.send(runner,id,style,wanted)})
        ctl.start();awaitTrue("the readiness check started",seen={"checking.count=${checking.count}"}) {runCurrent();checking.count==0L}
        assertEquals(0L,checking.count);ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()))
        gate.complete(Unit);Thread.sleep(200);runCurrent();Thread.sleep(50);runCurrent()
        assertEquals("nothing was sent after Stop",0,polished.get());ctl.close()
    }

    @Test fun `a speech failure cancels a warm-up that is still running`()=runTest(dispatcher) {
        val started=CountDownLatch(1);var cancelled=false
        val hang:suspend (String,String,()->Boolean)->Unit={_,_,_->started.countDown();try {awaitCancellation()} catch(e:CancellationException) {cancelled=true;throw e}}
        val mic=Mic();val ctl=controller(route(phoneStep),mic,speechProcessor=StudioSpeechProcessor {_,_->error("speech failed")},sender=hang)
        ctl.start();awaitTrue("the warm-up started",seen={"started.count=${started.count}"}) {runCurrent();started.count==0L}
        assertEquals(0L,started.count);ctl.stop();mic.finish(CapturedAudio(TestPcm.speech1s()))
        awaitTrue("the take to end in ERROR",seen={"${ctl.state.value.phase} ${ctl.state.value.message}"}) {runCurrent();ctl.state.value.phase==StudioPhase.ERROR}
        runCurrent();assertEquals(StudioPhase.ERROR,ctl.state.value.phase)
        assertTrue("polishing will not run, so the warm-up was cancelled",cancelled);ctl.close()
    }

    @Test fun `a later phone step in the speech list counts, no warm-up without a preload even when the first step is a server`()=runTest(dispatcher) {
        // Speech is "server, then This phone": if the server is offline at Stop the speech model loads then, so the polishing engine must not be loading.
        val serverThenPhone=StudioRoute(false,"m","First",automaticCleanup=phoneStep,run=FlowRun(),steps=listOf(
            RouteStep(FlowStep("cloud",addedAt=1),"Cloud","whisper",FakeEngine()),
            RouteStep(FlowStep(PHONE_TARGET,addedAt=0,id="p"),"This phone","phone-model",PhoneEngine(c,"phone-model"))))
        controller(serverThenPhone).also {it.start();assertNoneSent();it.close()}
        // With On this phone only on, the server step is not eligible and This phone is the first one: it preloads, and then the warm-up goes.
        PhoneOnly.set(c,true)
        controller(serverThenPhone).also {it.start();awaitSent(1);it.close()}
    }

    @Test fun `the controller asks for the free memory of the model on the phone`()=runTest(dispatcher) {
        val need=LocalPolishWarmup.requiredAvailableBytes(LocalPolishModels.find(modelId)!!.bytes)
        memory=8*gib to need-1
        controller(route(phoneStep)).also {it.start();assertNoneSent();it.close()}
        memory=8*gib to need
        controller(route(phoneStep)).also {it.start();awaitSent(1);it.close()}
    }
}
