package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-009 S3: the style a note was polished with is stored on the note and its versions, and Studio, retry and the keyboard use the saved style. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PolishStylesHistoryTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val controllers=mutableListOf<StudioController>()
    private val audio=TestPcm.speech1s()
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"ps-h-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(app,"ps-v-${UUID.randomUUID()}.db"),cipher))
    }
    @After fun cleanup() {controllers.forEach {it.close()}}
    private fun waitUntil(what:String,test:()->Boolean) {
        val deadline=System.nanoTime()+10_000_000_000L
        while(System.nanoTime()<deadline) {if(test())return;Thread.sleep(5)}
        fail(what)
    }
    private fun style(id:String,prompt:String?=null) {
        app.appPrefs().edit().putString(PolishStyles.PREF_STYLE,id).apply {if(prompt!=null)putString(PolishStyles.PREF_CUSTOM_PROMPT,prompt)}.commit()
    }
    private fun entry(style:String?,outcome:String="cleaned",text:String="Hello.")=TranscriptEntry(id="n",createdAt=1_700_000_000_000,text=text,original="um hello",cleanupOutcome=outcome,cleanupStyle=style)

    // The note payload

    @Test fun `a note stores a non light style only when polishing ran, and light notes keep their old json`() {
        val custom=entry("custom").json()
        assertEquals("custom",custom.getString("cleanup_style"))
        for(outcome in listOf("cleaned","partial","empty"))assertTrue(outcome,entry("fillers",outcome).json().has("cleanup_style"))
        for(outcome in listOf("raw_fallback","none"))assertFalse(outcome,entry("custom",outcome).json().has("cleanup_style"))
        assertFalse(entry("light").json().has("cleanup_style"))
        assertEquals("a Light note's json has no new key",entry(null).json().toString(),entry("light").json().toString())
        assertEquals(entry(null).json().keys().asSequence().toSet()+"cleanup_style",custom.keys().asSequence().toSet())
    }
    @Test fun `a restored note accepts any lowercase id and drops anything else`() {
        fun restored(id:String?)=TranscriptEntry.fromJson(entry("custom").json().apply {remove("cleanup_style");id?.let {put("cleanup_style",it)}}).cleanupStyle
        assertEquals("custom",restored("custom"));assertEquals("later_style",restored("later_style"))
        for(bad in listOf("Custom","a-b","","x".repeat(41),"light","a b"))assertNull(bad,restored(bad))
        assertNull(restored(null))
        assertEquals("Polished",PolishStyles.displayName("later_style"));assertEquals("Custom",PolishStyles.displayName("custom"))
        assertEquals("Remove fillers only",PolishStyles.displayName("fillers"));assertEquals("Light polish",PolishStyles.displayName("light"))
    }
    @Test fun `the history line names a non light style and says nothing for light`() {
        assertFalse(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry(null)).contains("Custom"))
        assertEquals(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry(null)),transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry("light")))
        assertTrue(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry("custom")).endsWith("Polished · Custom"))
        assertTrue(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry("fillers","partial")).endsWith("Partly polished · Remove fillers only"))
        assertFalse(transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), entry("custom","raw_fallback")).contains("Custom"))
    }

    // Versions

    @Test fun `polish and transcription versions record the style and using a version brings it back`()=runTest(dispatcher) {
        val first=TranscriptEntry(id="n",text="um hello",original="um hello")
        assertTrue(repo.save(first,repo.policy()))
        assertTrue(repo.save(first.copy(text="- Hello",cleanupOutcome="cleaned",cleanupStyle="custom"),repo.policy(),VersionKind.POLISH))
        val saved=repo.entry("n")!!;assertEquals("custom",saved.cleanupStyle)
        val list=repo.versionsOf("n")
        val polish=list.single {it.kind==VersionKind.POLISH}
        assertEquals("custom",polish.style);assertEquals("cleaned",polish.polish?.outcome)
        assertTrue("the earlier text kept its own (no) style",list.filter {it.kind==VersionKind.TRANSCRIPTION}.all {it.style==null})
        // Back to the earlier text: no style. Forward again: custom.
        val earlier=list.first {it.kind==VersionKind.TRANSCRIPTION}
        assertNull(repo.useVersion("n",earlier.id)!!.cleanupStyle)
        assertEquals("custom",repo.useVersion("n",polish.id)!!.cleanupStyle)
        assertEquals("custom",repo.entry("n")!!.cleanupStyle)
    }
    @Test fun `retry polishing that returns the same text moves the style with it, and a rewrite never takes one`()=runTest(dispatcher) {
        val first=TranscriptEntry(id="n",text="um hello",original="um hello")
        assertTrue(repo.save(first,repo.policy()))
        assertTrue(repo.save(first.copy(text="- Hello",cleanupOutcome="cleaned",cleanupStyle="custom"),repo.policy(),VersionKind.POLISH))
        assertTrue(repo.save(repo.entry("n")!!.copy(cleanupStyle="polished"),repo.policy(),VersionKind.POLISH))
        assertEquals("polished",repo.entry("n")!!.cleanupStyle);assertEquals("polished",repo.versionsOf("n").single {it.kind==VersionKind.POLISH}.style)
        val rewritten=TranscriptEntry(id="m",text="draft",original="draft",cleanupOutcome="cleaned",cleanupStyle="custom")
        assertNull(rewritten.versionStyle(VersionKind.REWRITE));assertEquals("custom",rewritten.versionStyle(VersionKind.POLISH))
    }

    @Test fun `a rewrite version keeps its own style and a stored id must have the id shape`() {
        val note=entry("custom")
        val rewrite=NoteVersion("v","n",VersionKind.REWRITE,"r","t",style="email")
        assertEquals("email",rewrite.withStyleOf(note).style)
        assertEquals("custom",rewrite.copy(kind=VersionKind.POLISH,style=null).withStyleOf(note).style)
        assertNull(rewrite.copy(kind=VersionKind.POLISH,style="custom").withStyleOf(entry(null)).style)
        fun used(style:String?)=entry(null).withVersion(NoteVersion("v","n",VersionKind.POLISH,"r","t",style=style,polish=VersionPolish(outcome="cleaned"))).cleanupStyle
        assertEquals("custom",used("custom"));assertEquals("later_style",used("later_style"))
        for(bad in listOf("Bad Style!","x".repeat(41),"UPPER","a-b"))assertNull(bad,used(bad))
        assertNull(entry(null).withVersion(rewrite.copy(polish=VersionPolish(outcome="cleaned"))).cleanupStyle)
    }

    // Studio

    private fun profile() {
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        app.saveConnection(p,"");PolishFlows.choose(app,true,p.id,p.model)
    }
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {};override fun cancel() {}
    }
    private fun controller(mic:Mic,cleaner:DictationCleaner):StudioController {
        val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true),
            automaticCleanup=CleanupRouting.capture(app))
        return main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world")},{route},{true},cleaner)).also {controllers+=it}
    }
    private fun StudioController.take(mic:Mic) {start();mic.done(CapturedAudio(audio));waitUntil("ready") {dispatcher.scheduler.runCurrent();state.value.phase==StudioPhase.READY}}

    @Test fun `a take captures the saved style and the note records the style that ran`()=runTest(dispatcher) {
        profile();style(PolishStyles.CUSTOM,"Make it bullet points")
        assertEquals(PolishStyles.CUSTOM,CleanupRouting.capture(app)!!.style.id)
        val routes=mutableListOf<DictationCleanupRoute>();val mic=Mic()
        val c=controller(mic,DictationCleaner {_,r,_,_,_->routes+=r;DictationCleanupResult("- Hello world","cleaned",style=PolishStyles.CUSTOM)})
        c.take(mic)
        assertEquals(PolishStyles.CUSTOM,routes.single().style.id);assertEquals("custom",c.state.value.text?.cleanupStyle)
        waitUntil("saved") {dispatcher.scheduler.runCurrent();runBlocking {repo.entries()}.isNotEmpty()}
        assertEquals("custom",repo.entries().single().cleanupStyle)
    }
    @Test fun `a light result stores no style, and a paired server that ran light stores none even for Polished`()=runTest(dispatcher) {
        profile();style(PolishStyles.POLISHED)
        val mic=Mic()
        val c=controller(mic,DictationCleaner {_,r,_,_,_->assertEquals(PolishStyles.POLISHED,r.style.id);DictationCleanupResult("Hello world.","cleaned",style=PolishStyles.LIGHT)})
        c.take(mic)
        assertNull(c.state.value.text?.cleanupStyle)
        waitUntil("saved") {dispatcher.scheduler.runCurrent();runBlocking {repo.entries()}.isNotEmpty()}
        assertNull(repo.entries().single().cleanupStyle)
    }
    @Test fun `retry polishing uses the style saved now, not the one the take began with`()=runTest(dispatcher) {
        profile();val routes=mutableListOf<DictationCleanupRoute>();val mic=Mic()
        val c=controller(mic,DictationCleaner {doc,r,_,_,_->routes+=r;DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable")})
        c.take(mic)
        assertEquals(PolishStyles.LIGHT,routes.single().style.id)
        style(PolishStyles.CUSTOM,"Make it bullet points")
        c.retryCleanup();waitUntil("retry ran") {dispatcher.scheduler.runCurrent();routes.size==2 && c.state.value.phase==StudioPhase.READY}
        assertEquals(listOf(PolishStyles.LIGHT,PolishStyles.CUSTOM),routes.map {it.style.id})
        assertEquals("Make it bullet points",routes.last().style.customPrompt)
        style(PolishStyles.FILLERS)
        c.retryCleanup();waitUntil("second retry") {dispatcher.scheduler.runCurrent();routes.size==3 && c.state.value.phase==StudioPhase.READY}
        assertTrue(routes.last().onPhone)
    }
    @Test fun `a rejected custom style tells the user where to edit it, and whole note progress shows no part numbers`()=runTest(dispatcher) {
        profile();style(PolishStyles.CUSTOM,"Make it bullet points");val mic=Mic();val seen=mutableListOf<String>();val counts=mutableListOf<Int>()
        lateinit var c:StudioController
        c=controller(mic,DictationCleaner {doc,_,_,_,progress->
            seen+=c.state.value.message;counts+=c.state.value.sections;progress(0);seen+=c.state.value.message;counts+=c.state.value.sections;progress(2);seen+=c.state.value.message;counts+=c.state.value.sections
            DictationCleanupResult(doc.preview(true),"raw_fallback","Your custom style gave back nothing · original words kept",editStyleHint=true)
        })
        c.take(mic)
        assertEquals(listOf("Polishing with your style…","Polishing with your style…","Polishing · part 2…"),seen)
        assertEquals(0,counts[0]);assertEquals("a whole note request has no part count",0,counts[1]);assertEquals("a part request shows the count",1,counts[2])
        assertEquals("Your custom style gave back nothing · original words kept · Edit your style in Settings › Polishing › Polishing style",c.state.value.message)
        assertEquals("the saved warning stays the plain notice","Your custom style gave back nothing · original words kept",c.state.value.text?.warning)
        waitUntil("saved") {dispatcher.scheduler.runCurrent();runBlocking {repo.entries()}.isNotEmpty()}
        assertEquals("Your custom style gave back nothing · original words kept",repo.entries().single().cleanupWarning)
    }
    private fun TestScope.progressLine(id:String):String {
        profile();style(id);val mic=Mic();var line="";lateinit var c:StudioController
        c=controller(mic,DictationCleaner {doc,_,_,_,_->line=c.state.value.message;DictationCleanupResult(doc.preview(true),"cleaned",style=id)})
        c.take(mic);return line
    }
    @Test fun `light keeps the 0_18 progress line`()=runTest(dispatcher) {assertEquals("Polishing punctuation and filler words…",progressLine(PolishStyles.LIGHT))}
    @Test fun `polished keeps the 0_18 progress line`()=runTest(dispatcher) {assertEquals("Polishing punctuation and filler words…",progressLine(PolishStyles.POLISHED))}
    @Test fun `fillers say what they do`()=runTest(dispatcher) {assertEquals("Removing filler sounds…",progressLine(PolishStyles.FILLERS))}
    @Test fun `the notice line carries the hint only for a rejected custom style`() {
        assertEquals("warning",StudioText("a",warning="warning").noticeLine())
        assertEquals("warning · "+StudioText.EDIT_STYLE_HINT,StudioText("a",warning="warning",editStyleHint=true).noticeLine())
        assertEquals("",StudioText("a").noticeLine())
        assertEquals(JSONObject(entry("custom").json().toString()).getString("cleanup_style"),"custom")
    }
}
