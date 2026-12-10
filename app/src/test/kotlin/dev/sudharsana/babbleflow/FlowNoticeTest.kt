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
import javax.xml.parsers.DocumentBuilderFactory

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class FlowNoticeTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val request=SpeechRequest(TestPcm.speech1s(),setOf("en"),emptyList())
    private fun longAudio()=CapturedAudio(TestPcm.speechMs(65_000)) // three chunks; the pipeline wipes it, so one per take

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"notice-test-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    private fun step(name:String,engine:SpeechEngine)=RouteStep(FlowStep(name,addedAt=1),name,"m",engine)
    private fun ok()=FakeEngine()
    private fun down(kind:FailureKind=FailureKind.OFFLINE,note:String="note")=FakeEngine {failed(kind,note=note)}

    /** Runs one chunk through the executor so the run holds what a take would. */
    private fun take(steps:List<RouteStep>,privateTake:Boolean=false,cloudAllowed:Boolean=true,chunks:Int=1):FlowRun {
        val route=StudioRoute(false,"m","p",steps=steps,run=FlowRun(),privateTake=privateTake,cloudAllowed=cloudAllowed)
        repeat(chunks) {runBlocking {FlowExecutor {}.execute(route,steps,route.run!!,request,it+1)}}
        return route.run!!
    }

    @Test fun `a switch names the new step and why in plain words`() {
        val run=take(listOf(step("ElevenLabs",down()),step("Groq",ok())))
        val n=FlowNotice.of(run,"ElevenLabs",null)!!
        assertEquals("Using Groq for this one, ElevenLabs is unavailable",n.text())
    }
    @Test fun `reason words follow the failure kind`() {
        fun text(engine:SpeechEngine)=FlowNotice.of(take(listOf(step("A",engine),step("B",ok()))),"A",null)!!.text()
        assertEquals("Using B for this one, A key rejected",text(down(FailureKind.KEY_REJECTED)))
        assertEquals("Using B for this one, A free allowance used up",text(down(FailureKind.QUOTA_EXHAUSTED)))
        assertEquals("Using B for this one, A is unavailable",text(down(FailureKind.SERVER_ERROR)))
        assertEquals("Using B for this one, A is unavailable",text(down(FailureKind.RATE_LIMITED)))
        assertEquals("Using B for this one, A is not on your private network",
            text(FakeEngine {OpenAiTranscriptionEngine.addressRefused("A")}))
    }
    private fun refused(kind:FailureKind=FailureKind.BAD_REQUEST,status:Int=404)=FakeEngine {SpeechOutcome.Failed(kind,Delivery.NOT_SENT,status=status,note="raw note",modelHint=true)}
    private val contextLengthBody="""{"error":{"message":"This model's maximum context length is 4097 tokens","param":"messages","code":"context_length_exceeded"}}"""

    @Test fun `a refused model reads needs setup in the switch notice, and a look alike reads unavailable`() {
        assertEquals("Using B for this one, A needs setup",FlowNotice.of(take(listOf(step("A",refused()),step("B",ok()))),"A",null)!!.text())
        // The real classifier on the loose cases: not a refusal, so the words stay as on main.
        val lookAlike=listOf(
            contextLengthBody to 400,
            """{"error":{"message":"No endpoints found matching your data policy for this model"}}""" to 404,
            """{"error":{"message":"Unsupported language xx for model m","param":"language"}}""" to 400,
        )
        for((body,status) in lookAlike) {
            val engine=FakeEngine {OpenAiTranscriptionEngine.classify(status,okhttp3.Headers.headersOf(),body,model="m")}
            assertEquals(body,"Using B for this one, A is unavailable",FlowNotice.of(take(listOf(step("A",engine),step("B",ok()))),"A",null)!!.text())
        }
        // The real classifier on a refusal.
        val real=FakeEngine {OpenAiTranscriptionEngine.classify(404,okhttp3.Headers.headersOf(),"""{"error":{"code":"model_not_found"}}""",model="m")}
        assertEquals("Using B for this one, A needs setup",FlowNotice.of(take(listOf(step("A",real),step("B",ok()))),"A",null)!!.text())
    }
    @Test fun `a busy or failing service never reads needs setup, whatever its body says`() {
        // The real classifier: a refusal is a client error, so a 429 or a 5xx with the refusal's own code or param stays "unavailable".
        val bodies=listOf("""{"error":{"code":"model_not_found"}}""","""{"error":{"param":"model","message":"Invalid model"}}""","""{"error":{"message":"model m not found"}}""")
        for(status in listOf(429,500,502,503,504)) for(body in bodies) {
            val engine=FakeEngine {OpenAiTranscriptionEngine.classify(status,okhttp3.Headers.headersOf(),body,model="m")}
            assertEquals("$status $body","Using B for this one, A is unavailable",FlowNotice.of(take(listOf(step("A",engine),step("B",ok()))),"A",null)!!.text())
        }
        // The same bodies at a 400 or a 404 are a refused model.
        for(status in listOf(400,404)) {
            val engine=FakeEngine {OpenAiTranscriptionEngine.classify(status,okhttp3.Headers.headersOf(),bodies[0],model="m")}
            assertEquals("Using B for this one, A needs setup",FlowNotice.of(take(listOf(step("A",engine),step("B",ok()))),"A",null)!!.text())
        }
        // A 401 or 403 with the code reads as the key, as built: the key reason comes first.
        for(status in listOf(401,403)) {
            val engine=FakeEngine {OpenAiTranscriptionEngine.classify(status,okhttp3.Headers.headersOf(),bodies[0],model="m")}
            assertEquals("$status","Using B for this one, A key rejected",FlowNotice.of(take(listOf(step("A",engine),step("B",ok()))),"A",null)!!.text())
        }
    }
    @Test fun `reasonOf answers SETUP only for the strict flag and after every other cause`() {
        fun f(kind:FailureKind,hint:Boolean,address:Boolean=false)=SpeechOutcome.Failed(kind,Delivery.NOT_SENT,status=404,note="",modelHint=hint,addressRefused=address)
        assertEquals(FlowNotice.Reason.SETUP,FlowNotice.reasonOf(f(FailureKind.BAD_REQUEST,true)))
        assertEquals("a look alike stays unavailable",FlowNotice.Reason.UNAVAILABLE,FlowNotice.reasonOf(f(FailureKind.BAD_REQUEST,false)))
        assertEquals(FlowNotice.Reason.KEY,FlowNotice.reasonOf(f(FailureKind.KEY_REJECTED,true)))
        assertEquals(FlowNotice.Reason.USED_UP,FlowNotice.reasonOf(f(FailureKind.QUOTA_EXHAUSTED,true)))
        assertEquals(FlowNotice.Reason.NETWORK,FlowNotice.reasonOf(f(FailureKind.BAD_REQUEST,true,address=true)))
        assertNull(FlowNotice.reasonOf(f(FailureKind.CANCELLED,true)))
        assertNull(FlowNotice.reasonOf(f(FailureKind.EMPTY,true)))
    }
    @Test fun `a step that cannot be set up is named`() {
        val run=FlowRun()
        SpeechFlows.save(app,SpeechFlow(steps=listOf(FlowStep(PHONE_TARGET,addedAt=0))))
        val keyless=ProviderProfile("k","Keyed","speech","transcription","https://k.example.com/v1","m")
        app.saveConnection(keyless.copy(allowNoKey=true),"")
        app.appPrefs().edit().putString("provider_profiles",org.json.JSONArray().put(keyless.json()).toString()).commit() // now it needs a key it lacks
        runCatching {SpeechFlows.resolve(app,SpeechFlow(steps=listOf(FlowStep("k",addedAt=1))),run)}
        run.observeOk("this phone",1000)
        assertEquals("Using this phone for this one, Keyed needs setup",FlowNotice.of(run,"Keyed",null)!!.text())
    }
    @Test fun `no notice when the first step succeeds`() {
        val run=take(listOf(step("A",ok()),step("B",ok())))
        assertNull(FlowNotice.of(run,"A",null));assertNull(FlowNotice.of(run,"A","A"))
    }
    @Test fun `several chunk switches still make one notice per take`() {
        val a=down();val run=take(listOf(step("A",a),step("B",ok())),chunks=5)
        assertEquals(1,a.calls) // sticky: later chunks never retry the failed step
        assertEquals("Using B for this one, A is unavailable",FlowNotice.of(run,"A",null)!!.text())
        assertNull(FlowNotice.of(run,"A","B")) // the next take that lands on B says nothing
    }
    @Test fun `coming back to the first step says so once`() {
        val run=take(listOf(step("A",ok()),step("B",ok())))
        assertEquals("Back on A",FlowNotice.of(run,"A","B")!!.text())
        assertNull(FlowNotice.of(run,"A","A"))
        assertNull(FlowNotice.of(take(listOf(step("A",ok()),step("B",ok())),chunks=1),"B","C")) // not the first step, nothing wrong: silent
    }
    @Test fun `finish remembers the producer so the second take is silent`() {
        val prefs=app.appPrefs()
        val steps={listOf(step("A",down()),step("B",ok()))}
        fun finish(run:FlowRun)=FlowNotice.decide(run,"A",prefs).also {run.noticeProducer()?.let {p->FlowNotice.remember(prefs,p)}}
        assertNotNull(finish(take(steps())))
        assertNull(finish(take(steps())))
        assertEquals("Back on A",finish(take(listOf(step("A",ok()),step("B",ok()))))!!.text())
    }
    @Test fun `private takes still get the notice though they keep no trace`() {
        val run=take(listOf(step("A",down()),step("B",ok())),privateTake=true)
        assertTrue(run.trace().isEmpty())
        assertEquals("Using B for this one, A is unavailable",FlowNotice.of(run,"A",null)!!.text())
    }
    @Test fun `the notice never carries keys hosts provider messages or words`() {
        val secrets="sk-SECRET-123 https://evil.example/v1?key=abc the patient said hello"
        val run=take(listOf(step("A",down(note=secrets)),step("B",FakeEngine {SpeechOutcome.Text("my secret transcript",null)})))
        val n=FlowNotice.of(run,"A",null)!!
        for(bad in listOf("sk-","SECRET","evil","key=","patient","transcript","https","/v1")) assertFalse(bad,n.text().contains(bad))
        assertEquals("Using B for this one, A is unavailable",n.text())
        assertTrue(FlowNotice.nameOf(step("x".repeat(200),ok())).length<=40)
    }

    // Surfaces.
    private val notice=FlowNotice(FlowNotice.Kind.SWITCHED,"Groq","ElevenLabs",FlowNotice.Reason.UNAVAILABLE)

    @Test fun `the studio state carries one notice for a three chunk take and none for a quiet one`()=runTest(dispatcher) {
        val shown={vm:StudioViewModel->vm.noticeShown(vm.state.value.sessionId)}
        val first=runTake(listOf(step("ElevenLabs",down()),step("Groq",ok())),vmOut=shown)
        assertEquals(StudioPhase.READY,first.phase)
        assertEquals("Using Groq for this one, ElevenLabs is unavailable",first.flowNotice?.text())
        assertNull(runTake(listOf(step("ElevenLabs",down()),step("Groq",ok())),vmOut=shown).flowNotice)
        assertEquals("Back on ElevenLabs",runTake(listOf(step("ElevenLabs",ok()),step("Groq",ok())),vmOut=shown).flowNotice?.text())
        assertNull(runTake(listOf(step("ElevenLabs",ok()),step("Groq",ok())),vmOut=shown).flowNotice)
    }

    private suspend fun TestScope.runTake(steps:List<RouteStep>,privateTake:Boolean=false,quick:Boolean=false,vmOut:((StudioViewModel)->Unit)?=null):StudioState {
        val mic=StudioViewModelTest.FakeMic()
        val route=StudioRoute(false,"m","p",steps=steps,run=FlowRun(),privateTake=privateTake)
        val vm=main.own(StudioViewModel(app,repo,{mic},RoutedSpeech(app,FlowExecutor {}),{route},{true}))
        if(privateTake)vm.privateSession(true)
        vm.start(copyOnReady=quick);mic.finish(longAudio());runCurrent()
        while(vm.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        vmOut?.invoke(vm)
        return vm.state.value.also {vm.cancel()}
    }
    @Test fun `a refused model reaches the failed take with its step and stores nothing, and the message is unchanged`()=runTest(dispatcher) {
        val refusedTake=runTake(listOf(step("A",refused())))
        val plainTake=runTake(listOf(step("A",down(FailureKind.BAD_REQUEST))))
        assertEquals(StudioPhase.ERROR,refusedTake.phase)
        assertEquals(FailureKind.BAD_REQUEST,refusedTake.failure?.kind)
        assertTrue(refusedTake.failure!!.modelHint);assertEquals("s-A",refusedTake.failure?.stepId)
        assertFalse("a failure that is not a refusal carries no flag",plainTake.failure!!.modelHint)
        assertEquals("the sentence is today's",plainTake.message,refusedTake.message)
        assertTrue("nothing of a refusal is saved",app.appPrefs().all.values.none {it.toString().contains("s-A")})
    }
    @Test fun `the step that failed is the one the take reports, not a lower ranked one`()=runTest(dispatcher) {
        val s=runTake(listOf(step("A",refused()),step("B",down(FailureKind.OFFLINE))))
        assertTrue(s.failure!!.modelHint);assertEquals("s-A",s.failure?.stepId)
        val keyWins=runTake(listOf(step("A",refused()),step("B",down(FailureKind.KEY_REJECTED))))
        assertFalse(keyWins.failure!!.modelHint);assertEquals("s-B",keyWins.failure?.stepId)
    }
    private val last get()=app.appPrefs().getString(FlowNotice.LAST_PRODUCER,null)
    private fun switched()=listOf(step("ElevenLabs",down()),step("Groq",ok()))

    @Test fun `a notice nobody showed is not remembered so the next take shows it`()=runTest(dispatcher) {
        assertNotNull(runTake(switched()).flowNotice);assertNull(last)
        assertNotNull(runTake(switched()).flowNotice)
    }
    @Test fun `a shown notice is remembered and the next take is quiet`()=runTest(dispatcher) {
        val first=runTake(switched()) {vm->vm.noticeShown(vm.state.value.sessionId)}
        assertNotNull(first.flowNotice);assertEquals("Groq",last)
        assertNull(runTake(switched()).flowNotice)
    }
    @Test fun `a stale session cannot confirm a notice`()=runTest(dispatcher) {
        runTake(switched()) {vm->vm.noticeShown("some other session")}
        assertNull(last)
    }
    @Test fun `private takes show the notice but never write where audio went`()=runTest(dispatcher) {
        val s=runTake(switched(),privateTake=true) {vm->vm.noticeShown(vm.state.value.sessionId)}
        assertEquals("Using Groq for this one, ElevenLabs is unavailable",s.flowNotice?.text());assertNull(last)
        runTake(listOf(step("ElevenLabs",ok()),step("Groq",ok())),privateTake=true)
        assertNull(last)
    }
    @Test fun `a quiet take is remembered at once`()=runTest(dispatcher) {
        runTake(listOf(step("ElevenLabs",ok()),step("Groq",ok())))
        assertEquals("ElevenLabs",last)
    }
    @Test fun `the in app quick capture banner carries the notice and confirms it`()=runTest(dispatcher) {
        val s=runTake(switched(),quick=true) {vm->vm.clipboardFinished(true)}
        assertNotNull(s.flowNotice)
        assertEquals("Groq",last)
    }
    @Test fun `a failed copy shows no notice so nothing is remembered`()=runTest(dispatcher) {
        runTake(switched(),quick=true) {vm->vm.clipboardFinished(false)}
        assertNull(last)
    }

    @Test fun `the floating mic shows the switch first and the cleanup warning after it`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("hello",warning="Polishing unavailable",cleanupOutcome="raw_fallback"),flowNotice=notice)
        val first=OverlayPill.forSession(ready,overlayTestWords,PillDone.INSERTED)
        assertEquals(overlayTestWords.flow(notice),first.text);assertEquals(OverlayPill.FLOW_NOTICE_MS,first.holdMs);assertEquals(notice,first.flow)
        val second=first.then!!
        assertEquals(PillState(PillKind.NOTICE,overlayTestWords.stored("Polishing unavailable"),holdMs=OverlayPill.NOTICE_MS),second)
        assertNull(second.then)
        assertEquals(PillState(PillKind.NOTICE,overlayTestWords.stored("Polishing unavailable"),holdMs=OverlayPill.NOTICE_MS),OverlayPill.forSession(ready.copy(flowNotice=null),overlayTestWords,PillDone.INSERTED))
    }
    @Test fun `a provider notice reads from the same resources as the keyboard panel, with this phone in the phone's language`() {
        val words={id:Int,args:Array<out Any>->"[$id${args.joinToString(",","(",")")}]"}
        assertEquals("[${R.string.flow_back}([${R.string.flow_this_phone}()])]",FlowNoticeWords.render(FlowNotice(FlowNotice.Kind.BACK,FlowNotice.PHONE_NAME),words))
        val n=FlowNotice(FlowNotice.Kind.SWITCHED,"Groq","ElevenLabs",FlowNotice.Reason.KEY)
        assertEquals("[${R.string.flow_switched}(Groq,[${R.string.flow_reason_key}(ElevenLabs)])]",FlowNoticeWords.render(n,words))
        // Every reason has its own resource.
        val reasons=FlowNotice.Reason.values().map {FlowNoticeWords.render(n.copy(reason=it),words)}
        assertEquals(FlowNotice.Reason.values().size,reasons.toSet().size)
    }
    @Test fun `the keyboard panel maps the notice to its own strings`() {
        val ui=KeyboardPanel.map(PanelInput(StudioState(),null,FieldPolicy(),true,false,LocalNotice(PillKind.NOTICE,StatusId.FLOW_SWITCHED,holdMs=1,flow=notice)))
        assertEquals(StatusId.FLOW_SWITCHED,ui.status);assertEquals(notice,ui.flow);assertEquals(PillKind.NOTICE,ui.icon)
    }
    @Test fun `every locale has the notice strings with matching placeholders`() {
        val res=generateSequence(File("").absoluteFile) {it.parentFile}.first {File(it,"app/src/main/res").exists()}.let {File(it,"app/src/main/res")}
        val dirs=res.listFiles {f->f.name=="values" || (f.name.startsWith("values-") && File(f,"strings.xml").exists() && f.name!="values-night" && f.name!="values-v31")}!!
        assertEquals(9,dirs.size)
        fun strings(d:File)=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(d,"strings.xml")).getElementsByTagName("string").let {n->
            (0 until n.length).associate {n.item(it).attributes.getNamedItem("name").nodeValue to n.item(it).textContent}
        }
        val keys=listOf("flow_switched","flow_back","flow_reason_unavailable","flow_reason_key","flow_reason_used_up","flow_reason_network","flow_reason_setup","flow_this_phone")
        for(d in dirs) {
            val s=strings(d)
            for(k in keys) assertTrue("${d.name} $k",!s[k].isNullOrBlank())
            assertTrue(d.name,s["flow_switched"]!!.contains("%1\$s") && s["flow_switched"]!!.contains("%2\$s"))
            assertTrue(d.name,s["flow_back"]!!.contains("%1\$s"))
            for(banned in listOf("quota ","threshold","fallback","breaker")) keys.forEach {assertFalse("${d.name} $it",s[it]!!.contains(banned,true))}
        }
    }
}
