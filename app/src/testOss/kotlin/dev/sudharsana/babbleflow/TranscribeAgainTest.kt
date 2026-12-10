package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-006 V4: Transcribe again. Capture rules first, then the run sequence on a real recording store and note store. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class TranscribeAgainTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    /** Encrypts for the versions store only; flipping [fail] makes every version write throw while notes still save. */
    private class Switch(private val inner:HistoryCipher):HistoryCipher {
        var fail=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {check(!fail) {"disk full"};return inner.encrypt(bytes,aad)}
        override fun decrypt(bytes:ByteArray,aad:ByteArray)=inner.decrypt(bytes,aad)
    }
    private val versionCipher=Switch(cipher)
    private lateinit var repo:TranscriptRepository
    private lateinit var versions:NoteVersions
    private lateinit var labels:NoteLabels
    private lateinit var store:VoiceRecordingStore
    private val controllers=mutableListOf<StudioController>()
    private val fixedRoute=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    private val audio=TestPcm.speech1s()

    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        versions=NoteVersions(NoteVersionDatabase(app,"ta-v-${UUID.randomUUID()}.db"),versionCipher)
        labels=NoteLabels(NoteLabelDatabase(app,"ta-l-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"ta-h-${UUID.randomUUID()}.db"),cipher),labels,versions)
        store=VoiceRecordingStore.createForTest(File(app.cacheDir,"ta-${UUID.randomUUID()}"),cipher)
    }
    @After fun cleanup() {controllers.forEach {it.close()};VoiceRecordingStore.resetForTest();store.root.deleteRecursively()}

    /** [seen] is read only when the wait fails, so the message shows the state at the failure and not the state when the wait began. */
    private fun waitUntil(what:String,seen:()->String={"nothing recorded"},test:()->Boolean) {
        // The controller works on real IO threads, so the wait is wall clock time. The budget is generous because CI shares one host with other jobs; a pass still ends the wait at once.
        val deadline=System.nanoTime()+60_000_000_000L
        while(System.nanoTime()<deadline) {if(test())return;Thread.sleep(5)}
        fail("gave up waiting for $what; last seen: ${seen()}")
    }
    /** A complete recording with [parts] 30 second chunks of audio and the given transcript pages (original to shown text). */
    private fun recording(pages:List<Pair<String,String>>,parts:Int=pages.size.coerceAtLeast(1),status:String="complete"):VoiceRecording {
        val id=UUID.randomUUID().toString();store.create(id,16000)
        repeat(parts) {store.append(id,TestPcm.speechMs(30_000))}
        pages.forEachIndexed {i,(original,shown)->store.text(id,i,StudioText(original,shown))}
        return store.update(store.get(id).copy(status=status)).let {store.get(id)}
    }
    private suspend fun savedNote(record:VoiceRecording,text:String="first words"):TranscriptEntry {
        val note=TranscriptEntry(id=record.id,createdAt=1_700_000_000_000,text=text,title="Rent",titleSource=TranscriptEntry.TITLE_SUGGESTED,pinned=true,
            source="overlay",recordingId=record.id,provider="Fixture GPU",model="whisper-large-v3")
        assertTrue(repo.save(note,repo.policy()));return repo.entry(note.id)!!
    }
    private fun controller(speech:StudioSpeechProcessor,route:StudioRoute=fixedRoute,overrideRoute:(RouteOverride)->StudioRoute={route},
                           cleaner:DictationCleaner=DictationCleaner {doc,_,_,_,_->DictationCleanupResult(doc.preview(true),"cleaned")}) =
        main.own(StudioController(app,repo,{error("no mic")},speech,{route},{true},cleaner,{},overrideRoute)).also {controllers+=it}
    /** A take that fails while this waits for another phase fails the test at once with the real message, not after the full wait. */
    private fun StudioController.await(phase:StudioPhase) {
        waitUntil("phase $phase",seen={"now ${state.value.phase} ${state.value.message}"}) {
            dispatcher.scheduler.runCurrent()
            val now=state.value
            if(now.phase==StudioPhase.ERROR && phase!=StudioPhase.ERROR) fail("the take failed while waiting for phase $phase: ${now.message}")
            now.phase==phase
        }
    }

    // Capture rules

    private fun cloud(id:String="groq",name:String="Groq")=ProviderProfile(id,name,"speech","transcription","https://api.groq.com/openai/v1","whisper-large-v3",allowNoKey=true)
    private fun nas()=ProviderProfile("nas","NAS","speech","transcription","https://nas.local/v1","whisper-large-v3",allowNoKey=true)
    private fun flow(cloudAllowed:Boolean=true,vararg ids:String) {
        SpeechFlows.save(app, SpeechFlow(2,ids.map {FlowStep(it,addedAt=10,id="s-$it",model="whisper-large-v3")})); assertTrue(SpeechFlows.setCloudAllowed(app, cloudAllowed))
    }
    private val choice=SpeechChoice("groq","whisper-large-v3",null)

    @Test fun `a cloud choice under Phone and my server only is refused at capture and allowed with the switch off`() {
        app.saveConnection(nas());app.saveConnection(cloud())
        flow(false,"nas")
        val refused=assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(choice,consentAt=5))}
        assertEquals(RouteRefused.CLOUD_OFF,refused.message)
        flow(true,"nas")
        val route=StudioRoute.capture(app,RouteOverride(choice,consentAt=5))
        assertEquals(listOf("groq"),route.steps.map {it.step.target})
        // A private address is not cloud, so the same switch lets it through.
        flow(false,"nas")
        assertEquals(listOf("nas"),StudioRoute.capture(app,RouteOverride(SpeechChoice("nas","whisper-large-v3",null),consentAt=5)).steps.map {it.step.target})
    }
    @Test fun `a cloud polishing choice is refused under the switch and so is a connection outside the flow without the tap`() {
        app.saveConnection(nas());flow(false,"nas")
        val text=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true);app.saveConnection(text)
        val step=PolishChoice.Step("or","m")
        assertEquals(RouteRefused.CLOUD_OFF,assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(null,step,consentAt=5))}.message)
        flow(true,"nas")
        assertEquals(RouteRefused.NEEDS_CONSENT,assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(null,step))}.message)
        val route=StudioRoute.capture(app,RouteOverride(null,step,consentAt=5))
        assertEquals("m",route.automaticCleanup?.profile?.model)
    }
    @Test fun `a connection outside the flow needs the tap and the tap is never written to a flow`() {
        app.saveConnection(nas());app.saveConnection(cloud());flow(true,"nas")
        val before=SpeechFlows.load(app).json().toString()
        assertEquals(RouteRefused.NEEDS_CONSENT,assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(choice))}.message)
        assertEquals("a stamp of zero is no consent",RouteRefused.NEEDS_CONSENT,assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(choice,consentAt=0))}.message)
        val route=StudioRoute.capture(app,RouteOverride(choice,consentAt=77))
        assertEquals(77L,route.steps.single().step.addedAt)
        assertEquals(before,SpeechFlows.load(app).json().toString())
        assertEquals(listOf("nas"),SpeechFlows.load(app).steps.map {it.target})
    }
    @Test fun `a connection already in the flow needs nothing more and keeps its own consent time`() {
        app.saveConnection(nas());app.saveConnection(cloud());flow(true,"nas","groq")
        val route=StudioRoute.capture(app,RouteOverride(SpeechChoice("groq","whisper-large-v3",null)))
        assertEquals(10L,route.steps.single().step.addedAt)
        assertTrue(TranscribeAgainPlan.needsConsent(app,SpeechChoice("groq","whisper-large-v3",null),PolishChoice.AsNow).isEmpty())
        // A held step lost its consent when the host changed.
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3"),FlowStep("groq",addedAt=10,id="s-groq",model="whisper-large-v3",held=true))))
        assertEquals(listOf("groq"),TranscribeAgainPlan.needsConsent(app,choice,PolishChoice.AsNow).map {it.id})
    }
    @Test fun `a speech choice is one step with no fallback and no phone last resort`() {
        app.saveConnection(nas());app.saveConnection(cloud());flow(true,"nas","groq")
        val route=StudioRoute.capture(app,RouteOverride(SpeechChoice("nas","whisper-large-v3","ta")))
        assertEquals(1,route.steps.size);assertFalse(route.steps.single().local);assertEquals(OnEmpty.STOP,route.onEmpty)
        assertEquals("ta",route.steps.single().step.language)
        // The one step runs on the single step deadline.
        val engine=FakeEngine(EngineNetwork.PRIVATE)
        val only=RouteStep(route.steps.single().step,"NAS","m",engine)
        runBlocking {FlowExecutor().execute(route.copy(steps=listOf(only)),listOf(only),FlowRun(),SpeechRequest(audio,setOf("en"),emptyList()),1)}
        assertEquals(listOf(StepDeadline.SINGLE_STEP),engine.deadlines);assertEquals(190_000,StepDeadline.SINGLE_STEP.callMs)
    }
    @Test fun `the saved flow is untouched by a phone choice and a phone choice needs no tap`() {
        app.saveConnection(nas());flow(true,"nas")
        val failure=assertThrows(Exception::class.java) {StudioRoute.capture(app,RouteOverride(SpeechChoice(PHONE_TARGET,"",null)))}
        assertFalse("the phone is asked for its model, not for consent",failure is RouteRefused)
    }
    @Test fun `polishing as now off or a step`() {
        app.saveConnection(nas());flow(true,"nas")
        val text=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true);app.saveConnection(text)
        val other=ProviderProfile("g","Gemma","text","chat","https://nas.local/v1","gemma",allowNoKey=true);app.saveConnection(other)
        PolishFlows.choose(app,true,"or","m")
        val now=StudioRoute.capture(app,RouteOverride(null,PolishChoice.AsNow))
        assertEquals(CleanupRouting.capture(app)?.profile?.id,now.automaticCleanup?.profile?.id)
        val off=StudioRoute.capture(app,RouteOverride(null,PolishChoice.Off))
        assertNull(off.automaticCleanup);assertNull("off is not a warning",off.cleanupWarning)
        val step=StudioRoute.capture(app,RouteOverride(null,PolishChoice.Step("g","gemma"),consentAt=5))
        assertEquals("g",step.automaticCleanup?.profile?.id);assertEquals("gemma",step.automaticCleanup?.profile?.model)
        // Polishing stays as it was saved.
        assertEquals("or",PolishFlows.load(app).steps.single().target)
    }
    @Test fun `two captures of one override agree so a retry is not a settings change`() {
        app.saveConnection(nas());flow(true,"nas")
        val override=RouteOverride(SpeechChoice("nas","whisper-large-v3",null),PolishChoice.Off)
        assertEquals(StudioRoute.capture(app,override).fingerprint,StudioRoute.capture(app,override).fingerprint)
        assertNotEquals(StudioRoute.capture(app,override).fingerprint,StudioRoute.capture(app,override.copy(speech=SpeechChoice("nas","other-model",null))).fingerprint)
    }

    // Sheet wording

    @Test fun `the sheet line says where the audio goes and what it may cost`() {
        app.saveConnection(nas());app.saveConnection(cloud(),"")
        val groq=Connection("groq","Groq",ConnectionKind.OPENAI_COMPATIBLE,"https://api.groq.com/openai/v1",allowNoKey=true,preset="Groq");Connections.save(app,groq,"")
        val ms=270_000L
        assertEquals("Sends 4 min 30 s of audio to Groq (api.groq.com). Their terms apply. May be charged.",TranscribeAgainPlan.speechLine(app,choice,ms,null))
        assertEquals(TranscribeAgainPlan.goesToServer(app),TranscribeAgainPlan.speechLine(app,SpeechChoice("nas","m",null),ms,null))
        assertEquals(TranscribeAgainPlan.staysOnPhone(app),TranscribeAgainPlan.speechLine(app,SpeechChoice(PHONE_TARGET,"",null),ms,null))
        val prices=PriceTable.parse("""{"version":"v1","entries":[{"preset":"Groq","model":"whisper-large-v3","unit":"audio_hour","amount_micros":111000,"min_billed_s":10}]}""")
        val line=TranscribeAgainPlan.speechLine(app,choice,ms,prices)
        assertTrue(line,line.startsWith("Sends 4 min 30 s of audio to Groq (api.groq.com). Their terms apply. May be charged."))
        assertTrue(line,line.endsWith("Estimate: about \$0.008."))
        assertEquals("45 s",TranscribeAgainPlan.audioLabel(app,45_000));assertEquals("5 min",TranscribeAgainPlan.audioLabel(app,300_000))
        assertEquals("Send to Groq",TranscribeAgainPlan.confirmLabel(app,listOf(groq)));assertEquals("Transcribe again",TranscribeAgainPlan.confirmLabel(app,emptyList()))
    }
    @Test fun `the action shows only for a note with its recording and says why history is needed`() {
        assertEquals(RerunAvailability.HIDDEN,rerunAvailability(null,true,true))
        assertEquals(RerunAvailability.HIDDEN,rerunAvailability("r",false,true))
        assertEquals(RerunAvailability.HIDDEN,rerunAvailability("r",false,false))
        assertEquals(RerunAvailability.HISTORY_OFF,rerunAvailability("r",true,false))
        assertEquals(RerunAvailability.AVAILABLE,rerunAvailability("r",true,true))
        assertEquals("Turn on Save notes in history to keep versions",TranscribeAgainPlan.historyOff(app))
    }

    // The run

    @Test fun `title pin source and time survive and the note switches to the new version while edited pages become a version`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words, edited by hand"))
        val note=savedNote(record)
        labels.put(NoteLabel(note.id,NoteLabels.hash("first words"),themes=listOf(LabelTheme("money","rent")),tone="calm"),repo.policy().epoch)
        assertEquals(1,labels.all().size)
        val c=controller(StudioSpeechProcessor {_,_->StudioText("brand new words")})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        val now=repo.entry(note.id)!!
        assertEquals("brand new words",now.text);assertEquals("Rent",now.title);assertEquals(TranscriptEntry.TITLE_SUGGESTED,now.titleSource);assertTrue(now.pinned)
        assertEquals(1_700_000_000_000,now.createdAt);assertEquals("overlay",now.source);assertEquals(record.id,now.recordingId)
        val list=repo.versionsOf(note.id)
        assertEquals(setOf("first words","first words, edited by hand","brand new words"),list.map {it.text}.toSet());assertEquals(3,list.size)
        val pages=list.single {it.text=="first words, edited by hand"}
        assertEquals(VersionKind.EDIT,pages.kind);assertTrue(pages.fromParts);assertEquals("first words",pages.raw)
        val active=list.single {it.id==now.activeVersionId};assertEquals(VersionKind.TRANSCRIPTION,active.kind);assertEquals("brand new words",active.text)
        assertTrue("the label row went with the old text",labels.all().isEmpty())
        assertEquals(StudioController.RERUN_SAVED_MESSAGE,c.state.value.message);assertEquals("Saved as a new version · See versions",c.state.value.message)
        assertEquals(note.id,c.state.value.entryId)
        assertEquals("complete",store.get(record.id).status);assertEquals("brand new words",store.text(record.id,0).text)
    }
    @Test fun `pages the user never edited add no edit version`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words"));val note=savedNote(record)
        val c=controller(StudioSpeechProcessor {_,_->StudioText("brand new words")})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        assertEquals(listOf(VersionKind.TRANSCRIPTION,VersionKind.TRANSCRIPTION),repo.versionsOf(note.id).map {it.kind})
    }
    @Test fun `if the current version cannot be kept nothing changes not even the manifest`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words, edited by hand"));val note=savedNote(record)
        val manifest=String(store.read(record.id,"manifest"));var spoke=0
        versionCipher.fail=true
        val c=controller(StudioSpeechProcessor {_,_->spoke++;StudioText("brand new words")})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.ERROR)
        assertEquals("Could not keep the current version · nothing changed",c.state.value.message);assertFalse(c.state.value.retry)
        assertEquals(0,spoke)
        assertEquals("the manifest is byte for byte what it was",manifest,String(store.read(record.id,"manifest")))
        assertEquals("first words, edited by hand",store.text(record.id,0).text)
        assertEquals(note,repo.entry(note.id));versionCipher.fail=false;assertTrue(repo.versionsOf(note.id).isEmpty())
    }
    @Test fun `a failed pass leaves the note untouched and a retry continues only from this pass`()=runTest(dispatcher) {
        val record=recording(listOf("old zero" to "old zero","old one" to "old one"));val note=savedNote(record,"old zero\nold one")
        val calls=mutableListOf<Int>();var failSecond=true
        val c=controller(StudioSpeechProcessor {a,_->
            calls+=a.chunkIndex
            if(a.chunkIndex==1 && failSecond)throw SpeechFailed(FailureKind.SERVER_ERROR,Delivery.NOT_SENT,"down")
            StudioText(if(a.chunkIndex==0)"new zero" else "new one")
        })
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.ERROR)
        assertEquals(listOf(0,1),calls);assertTrue(c.state.value.retry)
        assertEquals("the note is untouched","old zero\nold one",repo.entry(note.id)!!.text)
        assertEquals("this pass's parts only",1,store.get(record.id).transcriptChunks);assertEquals("new zero",store.text(record.id,0).text)
        failSecond=false;c.retry();c.await(StudioPhase.READY)
        assertEquals("part 0 is not sent again",listOf(0,1,1),calls)
        assertEquals("new zero\nnew one",repo.entry(note.id)!!.text);assertEquals(2,store.get(record.id).transcriptChunks)
        assertEquals("new one",store.text(record.id,1).text)
    }
    @Test fun `retry uses the override so it does not report that settings changed`()=runTest(dispatcher) {
        val record=recording(listOf("old zero" to "old zero"));savedNote(record,"old zero")
        val picked=fixedRoute.copy(model="picked-model",provider="Picked",fingerprint="picked")
        var fail=true
        val c=controller(StudioSpeechProcessor {_,_->if(fail)throw SpeechFailed(FailureKind.SERVER_ERROR,Delivery.NOT_SENT,"down") else StudioText("new")},
            route=fixedRoute.copy(fingerprint="saved"),overrideRoute={picked})
        c.recover(store.get(record.id),RouteOverride(SpeechChoice("x","picked-model",null)));c.await(StudioPhase.ERROR)
        fail=false;c.retry()
        assertFalse(c.state.value.message,c.state.value.message.startsWith("Speech connection settings changed"))
        c.await(StudioPhase.READY)
    }
    @Test fun `every resume keeps the edits made to a page`()=runTest(dispatcher) {
        val record=recording(listOf("part zero" to "part zero, my edit"),parts=2,status="saved")
        val calls=mutableListOf<Int>()
        val c=controller(StudioSpeechProcessor {a,_->calls+=a.chunkIndex;StudioText("part one")})
        c.recover(store.get(record.id));c.await(StudioPhase.READY)
        assertEquals("only the missing part is sent",listOf(1),calls)
        assertEquals("the cached part is not written back as its original","part zero, my edit",store.text(record.id,0).text)
        assertEquals("part zero",store.text(record.id,0).original)
        assertEquals("part zero, my edit\npart one",repo.entry(record.id)!!.text)
    }
    @Test fun `private audio is never transcribed again and a private session refuses before touching anything`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words, edited"));val note=savedNote(record);val manifest=String(store.read(record.id,"manifest"))
        var spoke=0
        val c=controller(StudioSpeechProcessor {_,_->spoke++;StudioText("new")})
        c.privateSession(true);c.recover(store.get(record.id),RouteOverride(null));dispatcher.scheduler.runCurrent()
        assertEquals(StudioController.PRIVATE_RECOVER_MESSAGE,c.state.value.message);assertEquals(StudioPhase.IDLE,c.state.value.phase)
        assertEquals(0,spoke);assertEquals(manifest,String(store.read(record.id,"manifest")));assertEquals(note,repo.entry(note.id));assertTrue(repo.versionsOf(note.id).isEmpty())
    }
    @Test fun `a note that is gone gets a new note under the recording id and no versions`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words"))
        val c=controller(StudioSpeechProcessor {_,_->StudioText("brand new words")})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        assertEquals("brand new words",repo.entry(record.id)?.text);assertTrue(repo.versionsOf(record.id).isEmpty())
        assertEquals("Saved on this phone",c.state.value.message)
    }
    @Test fun `an unfinished recording continues with the saved flow and no override`()=runTest(dispatcher) {
        val record=recording(listOf("part zero" to "part zero"),parts=2,status="saved");var asked=0
        val c=controller(StudioSpeechProcessor {_,_->StudioText("part one")},overrideRoute={asked++;fixedRoute})
        c.recover(store.get(record.id));c.await(StudioPhase.READY)
        assertEquals(0,asked);assertEquals(2,store.get(record.id).transcriptChunks)
    }
    @Test fun `a cloud choice under the switch fails through the controller before any audio is sent`()=runTest(dispatcher) {
        app.saveConnection(nas());app.saveConnection(cloud());flow(false,"nas")
        val record=recording(listOf("first words" to "first words, edited"));val note=savedNote(record);val manifest=String(store.read(record.id,"manifest"))
        var spoke=0
        val c=main.own(StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->spoke++;StudioText("new")},{fixedRoute},{true})).also {controllers+=it}
        c.recover(store.get(record.id),RouteOverride(choice,consentAt=5));dispatcher.scheduler.runCurrent()
        assertEquals(StudioPhase.ERROR,c.state.value.phase);assertEquals(RouteRefused.CLOUD_OFF,c.state.value.message)
        assertEquals(0,spoke);assertEquals(manifest,String(store.read(record.id,"manifest")));assertEquals(note,repo.entry(note.id))
    }
    @Test fun `polishing off runs no cleanup and warns about nothing and the re-run calls reach the usage sink`()=runTest(dispatcher) {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hello again"}"""));server.start()
            val profile=ProviderProfile("mine","Mine","speech","transcription",server.url("/v1").toString(),"whisper-large-v3",allowHttp=true,allowNoKey=true)
            app.saveConnection(profile);flow(true,"mine")
            val polish=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true);app.saveConnection(polish);PolishFlows.choose(app,true,"or","m")
            app.appPrefs().edit().putString(FlowNotice.LAST_PRODUCER,"Earlier").commit()
            val record=recording(listOf("first words" to "first words"));val note=savedNote(record)
            val rows=mutableListOf<UsageCall>()
            val sink=object:UsageSink {override fun record(call:UsageCall) {rows+=call};override fun recordPrivate(usage:PrivateUsage) {}}
            var cleaned=0
            val c=main.own(StudioController(app,repo,{error("no mic")},RoutedSpeech(app,FlowExecutor(sink)),{fixedRoute},{true},
                DictationCleaner {doc,_,_,_,_->cleaned++;DictationCleanupResult(doc.preview(true),"cleaned")})).also {controllers+=it}
            c.recover(store.get(record.id),RouteOverride(SpeechChoice("mine","whisper-large-v3",null),PolishChoice.Off));c.await(StudioPhase.READY)
            assertEquals(0,cleaned);assertEquals("none",c.state.value.text?.cleanupOutcome);assertNull(c.state.value.text?.warning)
            assertEquals("hello again",repo.entry(note.id)!!.text);assertEquals("none",repo.entry(note.id)!!.cleanupOutcome)
            assertEquals(1,rows.size);assertEquals("speech",rows.single().feature);assertEquals("mine",rows.single().connectionId)
            assertEquals("a one off choice does not change what normal takes compare against","Earlier",app.appPrefs().getString(FlowNotice.LAST_PRODUCER,null))
        }
    }
    @Test fun `a polishing step runs through the cleaner with the re-run's own usage identity`()=runTest(dispatcher) {
        app.saveConnection(nas());flow(true,"nas")
        val other=ProviderProfile("g","Gemma","text","chat","https://nas.local/v1","gemma",allowNoKey=true);app.saveConnection(other)
        val record=recording(listOf("first words" to "first words"));savedNote(record)
        var seen:DictationCleanupRoute?=null
        val c=main.own(StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->StudioText("um hello there")},{fixedRoute},{true},
            DictationCleaner {doc,route,_,_,_->seen=route;DictationCleanupResult("Hello there.","cleaned",model="gemma")},{},
            {o->fixedRoute.copy(automaticCleanup=CleanupRouting.captureChoice(app,"g","gemma",o.consentAt,true))})).also {controllers+=it}
        c.recover(store.get(record.id),RouteOverride(null,PolishChoice.Step("g","gemma"),consentAt=5));c.await(StudioPhase.READY)
        assertEquals("g",seen?.profile?.id);assertEquals(false,seen?.report?.privateTake);assertNotNull(seen?.report?.runId)
        assertEquals("Hello there.",repo.entry(record.id)!!.text)
    }

    // Audit fixes

    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {};override fun cancel() {}
    }
    private fun orConnection() {
        app.saveConnection(ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true))
    }
    private val rawFallback=DictationCleanupResult("um hello","raw_fallback","Polishing unavailable")

    @Test fun `retry polishing never sends to the cloud once Phone and my server only is on, for a normal take`()=runTest(dispatcher) {
        app.saveConnection(nas());flow(true,"nas");orConnection();PolishFlows.choose(app,true,"or","m")
        val mic=Mic();val routes=mutableListOf<DictationCleanupRoute>()
        val c=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world")},{StudioRoute.capture(app)},{true},
            DictationCleaner {_,r,_,_,_->routes+=r;rawFallback})).also {controllers+=it}
        c.start();mic.done(CapturedAudio(audio));c.await(StudioPhase.READY)
        assertEquals(1,routes.size);assertTrue(c.state.value.cleanupRetry)
        flow(false,"nas")
        c.retryCleanup();dispatcher.scheduler.runCurrent()
        assertEquals("nothing was sent",1,routes.size);assertEquals(CleanupRouting.CLOUD_OFF_NOTICE,c.state.value.message)
        flow(true,"nas")
        c.retryCleanup();c.await(StudioPhase.READY);assertEquals("with the switch off again it goes ahead",2,routes.size)
    }
    @Test fun `retry polishing never sends to the cloud once the switch is on, for a re-run with a cloud step`()=runTest(dispatcher) {
        app.saveConnection(nas());flow(true,"nas");orConnection()
        val record=recording(listOf("first words" to "first words"));savedNote(record);val routes=mutableListOf<DictationCleanupRoute>()
        val c=main.own(StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->StudioText("um hello world")},{fixedRoute},{true},
            DictationCleaner {_,r,_,_,_->routes+=r;rawFallback})).also {controllers+=it}
        c.recover(store.get(record.id),RouteOverride(null,PolishChoice.Step("or","m"),consentAt=5));c.await(StudioPhase.READY)
        assertEquals("or",routes.single().profile?.id)
        flow(false,"nas")
        c.retryCleanup();dispatcher.scheduler.runCurrent()
        assertEquals(1,routes.size);assertEquals(RouteRefused.CLOUD_OFF,c.state.value.message)
    }
    @Test fun `retry polishing in a re-run uses the chosen step, and a later take does not inherit it`()=runTest(dispatcher) {
        app.saveConnection(nas());flow(true,"nas");orConnection();PolishFlows.choose(app,true,"or","m")
        app.saveConnection(ProviderProfile("g","Gemma","text","chat","https://nas.local/v1","gemma",allowNoKey=true))
        val record=recording(listOf("first words" to "first words"));savedNote(record);val routes=mutableListOf<DictationCleanupRoute>()
        val mic=Mic()
        val c=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world")},{StudioRoute.capture(app)},{true},
            DictationCleaner {_,r,_,_,_->routes+=r;rawFallback})).also {controllers+=it}
        c.recover(store.get(record.id),RouteOverride(null,PolishChoice.Step("g","gemma"),consentAt=5));c.await(StudioPhase.READY)
        c.retryCleanup();c.await(StudioPhase.READY)
        assertEquals(listOf("g","g"),routes.map {it.profile?.id})
        // A new take starts clean: its retry follows the saved polishing flow, not the old one off choice.
        c.start();mic.done(CapturedAudio(audio));c.await(StudioPhase.READY)
        c.retryCleanup();c.await(StudioPhase.READY)
        assertEquals(listOf("g","g","or","or"),routes.map {it.profile?.id})
    }
    @Test fun `cancel forgets the one off choice`()=runTest(dispatcher) {
        app.saveConnection(nas());flow(true,"nas")
        val record=recording(listOf("first words" to "first words"))
        val c=controller(StudioSpeechProcessor {_,_->StudioText("x")})
        c.recover(store.get(record.id),RouteOverride(null,consentAt=5));c.await(StudioPhase.READY)
        val field=StudioController::class.java.getDeclaredField("override").apply {isAccessible=true}
        assertNotNull(field.get(c));c.cancel();assertNull(field.get(c))
    }
    @Test fun `recover updates the note named by noteId and creates no second note`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words"))
        val note=TranscriptEntry(id="copy-1",text="first words",title="Mine",recordingId=record.id)
        assertTrue(repo.save(note,repo.policy()))
        val c=controller(StudioSpeechProcessor {_,_->StudioText("brand new words")})
        c.recover(store.get(record.id),RouteOverride(null),noteId="copy-1");c.await(StudioPhase.READY)
        assertEquals("brand new words",repo.entry("copy-1")?.text);assertEquals("Mine",repo.entry("copy-1")?.title)
        assertNull("no second note under the recording id",repo.entry(record.id));assertEquals(1,repo.entries().size)
    }
    @Test fun `a held step has lost its consent in both routes`() {
        app.saveConnection(nas());app.saveConnection(cloud())
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3"),FlowStep("groq",addedAt=11,id="s-groq",model="whisper-large-v3",held=true))))
        assertEquals(RouteRefused.NEEDS_CONSENT,assertThrows(RouteRefused::class.java) {StudioRoute.capture(app,RouteOverride(choice))}.message)
        assertEquals("the fresh tap, not the held step's old stamp",99L,StudioRoute.capture(app,RouteOverride(choice,consentAt=99)).steps.single().step.addedAt)
        orConnection();PolishFlows.choose(app,true,"or","m");PolishFlows.hold(app,"or")
        assertTrue(PolishFlows.load(app).steps.single().held)
        assertEquals(RouteRefused.NEEDS_CONSENT,assertThrows(RouteRefused::class.java) {CleanupRouting.captureChoice(app,"or","m",null,true)}.message)
    }
    @Test fun `a polishing step keeps its words on the user's own network when the switch is on`() {
        app.saveConnection(nas());app.saveConnection(ProviderProfile("g","Gemma","text","chat","https://nas.local/v1","gemma",allowNoKey=true))
        assertTrue(CleanupRouting.captureChoice(app,"g","gemma",5,false).ownNetworkOnly)
        assertFalse(CleanupRouting.captureChoice(app,"g","gemma",5,true).ownNetworkOnly)
    }
    @Test fun `the message says what was saved`()=runTest(dispatcher) {
        val record=recording(listOf("first words" to "first words"));val note=savedNote(record,"first words")
        var next="first words"
        val c=controller(StudioSpeechProcessor {_,_->StudioText(next)})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        assertEquals(StudioController.RERUN_SAME_MESSAGE,c.state.value.message)
        next="second words";c.cancel();c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        assertEquals(StudioController.RERUN_SAVED_MESSAGE,c.state.value.message)
        next="first words";c.cancel();c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.READY)
        assertEquals("text that matches an older version switches to it",StudioController.RERUN_SWITCHED_MESSAGE,c.state.value.message)
        assertEquals("first words",repo.entry(note.id)!!.text)
    }
    @Test fun `a retry after a failed re-run keeps the re-run message`()=runTest(dispatcher) {
        val record=recording(listOf("old zero" to "old zero"));savedNote(record,"old zero");var fail=true
        val c=controller(StudioSpeechProcessor {_,_->if(fail)throw SpeechFailed(FailureKind.SERVER_ERROR,Delivery.NOT_SENT,"down") else StudioText("new")})
        c.recover(store.get(record.id),RouteOverride(null));c.await(StudioPhase.ERROR)
        fail=false;c.retry();c.await(StudioPhase.READY)
        assertEquals(StudioController.RERUN_SAVED_MESSAGE,c.state.value.message)
    }
    @Test fun `polishing lines cover as now, a step and the cloud wording`() {
        orConnection();app.saveConnection(nas());flow(true,"nas");PolishFlows.choose(app,true,"or","m")
        val line=TranscribeAgainPlan.polishLine(app,PolishChoice.AsNow)!!
        assertEquals("Sends the words to OpenRouter (openrouter.ai) to polish them. Their terms apply. May be charged.",line)
        assertEquals(line,TranscribeAgainPlan.polishLine(app,PolishChoice.Step("or","m")))
        assertNull(TranscribeAgainPlan.polishLine(app,PolishChoice.Off))
        flow(false,"nas");assertNull("the saved cloud route is dropped under the switch",TranscribeAgainPlan.polishLine(app,PolishChoice.AsNow))
        val words=TranscribeAgainPlan.consentCopy(app,Connection("or","OpenRouter",ConnectionKind.OPENAI_COMPATIBLE,"https://openrouter.ai/api/v1"),audio=false,words=true)
        assertTrue(words,words.startsWith("Your words go to OpenRouter"))
        val audio=TranscribeAgainPlan.consentCopy(app,Connection("or","OpenRouter",ConnectionKind.OPENAI_COMPATIBLE,"https://openrouter.ai/api/v1"),audio=true,words=false)
        assertTrue(audio,audio.startsWith("Your audio goes to OpenRouter"))
        val gemini=Connection("gm","Gemini",ConnectionKind.GEMINI,"https://generativelanguage.googleapis.com/v1beta")
        assertEquals("On Google's free tier, Google may use your words to improve its products, and people may review them",DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), gemini,words=true))
    }
}
