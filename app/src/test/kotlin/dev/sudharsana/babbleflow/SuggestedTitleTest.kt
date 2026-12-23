package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-006 T1: when a title is suggested after a take, and that a suggestion never overwrites what the user typed. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SuggestedTitleTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val controllers=mutableListOf<StudioController>()
    private val audio=TestPcm.speech1s()
    private fun words(n:Int)=(1..n).joinToString(" ") {"word$it"}

    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"st-h-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(app,"st-v-${UUID.randomUUID()}.db"),cipher))
    }
    @After fun cleanup() {controllers.forEach {it.close()}}

    // The repository rule

    private suspend fun saved(title:String="",source:String?=null,text:String="the note text"):TranscriptEntry {
        assertTrue(repo.save(TranscriptEntry(id="n",text=text,title=title,titleSource=source),repo.policy()));return repo.entry("n")!!
    }
    private val epoch get()=app.appPrefs().getLong("history_epoch",0)
    @Test fun `a blank title takes the suggestion and records where it came from`()=runTest(dispatcher) {
        val note=saved()
        assertTrue(repo.applySuggestedTitle("n","Rent and repairs",NoteLabels.hash(note.text),epoch))
        val after=repo.entry("n")!!;assertEquals("Rent and repairs",after.title);assertEquals(TranscriptEntry.TITLE_SUGGESTED,after.titleSource)
        assertEquals("suggested",after.json().getString("title_source"))
    }
    @Test fun `a typed title is never overwritten, by the automatic run or the button`()=runTest(dispatcher) {
        val note=saved("My own title")
        assertFalse(repo.applySuggestedTitle("n","Rent and repairs",NoteLabels.hash(note.text),epoch))
        assertFalse(repo.applySuggestedTitle("n","Rent and repairs",NoteLabels.hash(note.text),epoch,overwriteSuggested=true))
        assertEquals("My own title",repo.entry("n")!!.title);assertNull(repo.entry("n")!!.titleSource)
    }
    @Test fun `only the button may replace an earlier suggestion`()=runTest(dispatcher) {
        val note=saved("First idea",TranscriptEntry.TITLE_SUGGESTED);val hash=NoteLabels.hash(note.text)
        assertFalse(repo.applySuggestedTitle("n","Second idea",hash,epoch));assertEquals("First idea",repo.entry("n")!!.title)
        assertTrue(repo.applySuggestedTitle("n","Second idea",hash,epoch,overwriteSuggested=true));assertEquals("Second idea",repo.entry("n")!!.title)
    }
    @Test fun `a changed text, a changed epoch or a missing note writes nothing`()=runTest(dispatcher) {
        val note=saved();val hash=NoteLabels.hash(note.text)
        assertFalse(repo.applySuggestedTitle("n","A title",NoteLabels.hash("other text"),epoch))
        assertFalse(repo.applySuggestedTitle("n","A title",hash,epoch+1))
        assertFalse(repo.applySuggestedTitle("gone","A title",hash,epoch))
        assertFalse(repo.applySuggestedTitle("n","   ",hash,epoch))
        assertEquals("",repo.entry("n")!!.title)
        repo.update("n","edited text","",false)
        assertFalse("the hash of the sent text no longer matches",repo.applySuggestedTitle("n","A title",hash,epoch))
    }
    @Test fun `saving a changed title makes it typed, and an unchanged one keeps its source`()=runTest(dispatcher) {
        saved("Rent and repairs",TranscriptEntry.TITLE_SUGGESTED)
        repo.update("n","the note text","Rent and repairs",true)
        assertEquals("a pin change keeps the suggestion label",TranscriptEntry.TITLE_SUGGESTED,repo.entry("n")!!.titleSource)
        repo.update("n","the note text","Rent, repairs and tax",true)
        assertNull(repo.entry("n")!!.titleSource);assertEquals("Rent, repairs and tax",repo.entry("n")!!.title)
        assertFalse(repo.entry("n")!!.json().has("title_source"))
        assertFalse("a typed title is now protected",repo.applySuggestedTitle("n","Other",NoteLabels.hash("the note text"),epoch,overwriteSuggested=true))
    }

    // The automatic run

    private fun profile() {
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        app.saveConnection(p,"");PolishFlows.choose(app,true,p.id,p.model)
    }
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {};override fun cancel() {}
    }
    private class Calls:TitleService {
        val routes=mutableListOf<DictationCleanupRoute>();val texts=mutableListOf<String>();val languages=mutableListOf<String>()
        var gate:CompletableDeferred<Unit>?=null;var answer:String?="Rent and repairs"
        override suspend fun suggest(route:DictationCleanupRoute,text:String,language:String):String? {
            routes+=route;texts+=text;languages+=language;gate?.await();return answer
        }
    }
    private val queued=java.util.ArrayDeque<DictationCleanupResult>()
    private fun controller(mic:Mic,titles:TitleService,outcome:String="cleaned",wordCount:Int=50,route:StudioRoute?=null):StudioController {
        val r=route ?: StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true),automaticCleanup=CleanupRouting.capture(app))
        return main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world",language="en")},{r},{true},
            DictationCleaner {doc,_,_,_,_->queued.pollFirst() ?: if(outcome=="raw_fallback")DictationCleanupResult(words(wordCount),outcome,"unavailable") else DictationCleanupResult(words(wordCount),outcome)},
            titles=titles)).also {controllers+=it}
    }
    private fun waitUntil(what:String,test:()->Boolean) {
        val deadline=System.nanoTime()+10_000_000_000L
        while(System.nanoTime()<deadline) {dispatcher.scheduler.runCurrent();if(test())return;Thread.sleep(5)}
        fail(what)
    }
    private fun StudioController.take(mic:Mic) {start();mic.done(CapturedAudio(audio));waitUntil("ready") {state.value.phase==StudioPhase.READY}}
    private suspend fun settle() {waitUntil("saved") {runBlocking {repo.entries()}.isNotEmpty()};repo.pendingWork().joinAll()}

    @Test fun `49 words get no title`()=runTest(dispatcher) {
        profile();val few=Calls();val mic=Mic();controller(mic,few,wordCount=49).take(mic);settle()
        assertTrue(few.routes.isEmpty());assertEquals("",repo.entries().single().title)
    }
    @Test fun `50 words get one, from the route the polishing used`()=runTest(dispatcher) {
        profile();val enough=Calls();val mic=Mic();controller(mic,enough,wordCount=50).take(mic)
        waitUntil("title") {runBlocking {repo.entries()}.any {it.title.isNotBlank()}};repo.pendingWork().joinAll()
        assertEquals(1,enough.routes.size);assertEquals(words(50),enough.texts.single());assertEquals("cleanup",enough.routes.single().profile?.id)
        val titled=repo.entries().single {it.title.isNotBlank()}
        assertEquals("Rent and repairs",titled.title);assertEquals(TranscriptEntry.TITLE_SUGGESTED,titled.titleSource)
        assertEquals("en",enough.languages.single())
    }
    @Test fun `a failed polish makes no call`()=runTest(dispatcher) {
        profile();val failed=Calls();val mic=Mic();controller(mic,failed,outcome="raw_fallback").take(mic);settle()
        assertTrue(failed.routes.isEmpty())
    }
    @Test fun `an unpolished note makes no call`()=runTest(dispatcher) {
        val none=Calls();val mic=Mic()
        controller(mic,none,route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))).take(mic);settle()
        assertTrue("polishing off has no polishing to follow",none.routes.isEmpty())
    }
    @Test fun `a private take makes no call and saves nothing`()=runTest(dispatcher) {
        profile();val calls=Calls();val mic=Mic();val c=controller(mic,calls)
        c.privateSession(true);c.take(mic);repo.pendingWork().joinAll()
        assertTrue(calls.routes.isEmpty());assertTrue(repo.entries().isEmpty())
    }
    @Test fun `a title typed while the call is in flight survives`()=runTest(dispatcher) {
        profile();val calls=Calls().apply {gate=CompletableDeferred()};val mic=Mic();controller(mic,calls).take(mic)
        waitUntil("call started") {calls.routes.isNotEmpty()}
        val note=repo.entries().single()
        repo.update(note.id,note.text,"Typed by me",false)
        calls.gate!!.complete(Unit);waitUntil("worker done") {repo.pendingWork().isEmpty()}
        val after=repo.entries().single();assertEquals("Typed by me",after.title);assertNull(after.titleSource)
    }
    @Test fun `a note edited while the call is in flight gets no title for the old text`()=runTest(dispatcher) {
        profile();val calls=Calls().apply {gate=CompletableDeferred()};val mic=Mic();controller(mic,calls).take(mic)
        waitUntil("call started") {calls.routes.isNotEmpty()}
        val note=repo.entries().single();repo.update(note.id,note.text+" and more","",false)
        calls.gate!!.complete(Unit);waitUntil("worker done") {repo.pendingWork().isEmpty()}
        assertEquals("",repo.entries().single().title)
    }
    @Test fun `a refused or missing title leaves the note untitled`()=runTest(dispatcher) {
        profile();val calls=Calls().apply {answer=null};val mic=Mic();controller(mic,calls).take(mic);settle();repo.pendingWork().joinAll()
        assertEquals(1,calls.routes.size);assertEquals("",repo.entries().single().title)
    }

    // Remove fillers only makes no automatic title call

    @Test fun `a Remove fillers only take makes no title call even when a polishing step would qualify`()=runTest(dispatcher) {
        profile();PolishStyles.save(app,PolishStyles.FILLERS)
        app.saveConnection(ProviderProfile("sp","Speech box","speech","transcription","https://speech.local/v1","w",allowNoKey=true),"")
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("sp",addedAt=1,model="w"))))
        val route=StudioRoute.capture(app)
        assertTrue(route.automaticCleanup!!.onPhone)
        val calls=Calls();val mic=Mic();controller(mic,calls,route=route).take(mic);settle();repo.pendingWork().joinAll()
        assertTrue("nothing leaves the phone from a fillers take",calls.routes.isEmpty());assertEquals("",repo.entries().single().title)
    }
    @Test fun `retry polishing follows the same rule, with the route it was retried on`()=runTest(dispatcher) {
        profile();val calls=Calls();val mic=Mic()
        val c=controller(mic,calls,outcome="raw_fallback");c.take(mic);settle()
        assertTrue(calls.routes.isEmpty())
        queued+=DictationCleanupResult(words(50),"cleaned")
        c.retryCleanup();waitUntil("retry title") {calls.routes.isNotEmpty()};repo.pendingWork().joinAll()
        assertEquals("cleanup",calls.routes.single().profile?.id);assertEquals("Rent and repairs",repo.entries().single().title)
    }
    @Test fun `retry polishing under Remove fillers only makes no call`()=runTest(dispatcher) {
        profile();val calls=Calls();val mic=Mic()
        val c=controller(mic,calls,outcome="raw_fallback");c.take(mic);settle()
        PolishStyles.save(app,PolishStyles.FILLERS);queued+=DictationCleanupResult(words(50),"cleaned")
        c.retryCleanup();waitUntil("retried") {c.state.value.phase==StudioPhase.READY && !c.state.value.cleanupRetry};repo.pendingWork().joinAll()
        assertTrue(calls.routes.isEmpty())
    }
    @Test fun `the title chip writes only the title`()=runTest(dispatcher) {
        val note=saved("",null,"the note text")
        repo.update("n","edited since the screen opened","",true)
        assertTrue(repo.setTypedTitle("n","  My title  "))
        val after=repo.entry("n")!!;assertEquals("My title",after.title);assertNull(after.titleSource)
        assertEquals("edited since the screen opened",after.text);assertTrue(after.pinned)
        assertFalse(repo.setTypedTitle("n","   "));assertFalse(repo.setTypedTitle("gone","x"));assertFalse(repo.setTypedTitle("n","x".repeat(201)))
        assertEquals("the note's text is untouched, and so are its versions",note.text,repo.versionsOf("n").single {it.baseline}.text)
        assertEquals("a title change alone adds no version",2,repo.versionsOf("n").size)
    }
}
