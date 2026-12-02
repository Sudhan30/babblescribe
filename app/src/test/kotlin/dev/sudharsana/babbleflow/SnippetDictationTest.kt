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

/**
 * ADR-010 BW-006 wired into dictation: snippets expand after polishing and its checks, only for what was said, never in a private field, and the
 * words that leave the phone (polishing, titles) never carry an expansion.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SnippetDictationTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val controllers=mutableListOf<StudioController>()
    private val audio=TestPcm.speech1s()
    private val link=Snippet("a","my meeting link","https://meet.example/abc",1,1)
    private val address=Snippet("b","home address","12 Rosewood Lane\nSpringfield",1,1)

    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"sn-h-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(app,"sn-v-${UUID.randomUUID()}.db"),cipher))
    }
    @After fun cleanup() {controllers.forEach {it.close()}}

    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {};override fun cancel() {}
    }
    private class Cleaner(var polished:(String)->String={it}):DictationCleaner {
        var calls=0;val seen=mutableListOf<String>()
        override suspend fun clean(document:CleanupDocument,route:DictationCleanupRoute,language:String,dictionary:List<String>,progress:(Int)->Unit):DictationCleanupResult {
            calls++;val raw=document.parts().joinToString("\n");seen+=raw
            return DictationCleanupResult(polished(raw),"cleaned",style=PolishStyles.LIGHT)
        }
    }
    private class Titles:TitleService {
        val texts=mutableListOf<String>()
        override suspend fun suggest(route:DictationCleanupRoute,text:String,language:String):String? {texts+=text;return "Meeting plans"}
    }
    private fun profile() {
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        app.saveConnection(p,"");PolishFlows.choose(app,true,p.id,p.model)
    }
    private var index:SnippetIndex?=SnippetIndex.build(listOf(link,address),"snippet")
    private fun controller(mic:Mic,spoken:String,cleaner:DictationCleaner,titles:TitleService=Titles(),snippets:(String?)->SnippetIndex?={index}):StudioController {
        val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true),automaticCleanup=CleanupRouting.capture(app))
        return main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText(spoken,language="en")},{route},{true},cleaner,titles=titles,snippets=snippets)).also {controllers+=it}
    }
    private fun waitUntil(what:String,test:()->Boolean) {
        val deadline=System.nanoTime()+10_000_000_000L
        while(System.nanoTime()<deadline) {dispatcher.scheduler.runCurrent();if(test())return;Thread.sleep(5)}
        fail(what)
    }
    private fun StudioController.take(mic:Mic,ephemeral:Boolean=false) {start(copyOnReady=true,ephemeral=ephemeral);mic.done(CapturedAudio(audio));waitUntil("ready") {state.value.phase==StudioPhase.READY}}

    @Test fun `a cue and trigger in the take expand in the shown text, the saved note and the copied text, and the recognition keeps what was said`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val raw="here is the link snippet my meeting link thanks"
        val c=controller(mic,raw,Cleaner {"Here is the link, snippet my meeting link, thanks."})
        c.take(mic);repo.pendingWork().joinAll()
        val s=c.state.value
        assertEquals("Here is the link, https://meet.example/abc, thanks.",s.text!!.text)
        assertEquals("Here is the link, snippet my meeting link, thanks.",s.text!!.spoken);assertEquals(1,s.text!!.snippetsUsed)
        val note=repo.entries().single()
        assertEquals("Here is the link, https://meet.example/abc, thanks.",note.text);assertEquals(raw,note.original);assertEquals(1,note.snippetsUsed)
        assertEquals("the text copied or inserted is the expansion","Here is the link, https://meet.example/abc, thanks.",c.consumeClipboardText())
        assertEquals(1,note.json().getInt("snippets_used"));assertTrue("1 snippet used" in transcriptMeta(org.robolectric.RuntimeEnvironment.getApplication(), note))
    }
    @Test fun `polishing is run on the spoken words and never sees an expansion`()=runTest(dispatcher) {
        profile();val mic=Mic();val cleaner=Cleaner {"$it."}
        controller(mic,"see snippet my meeting link now",cleaner).take(mic)
        assertEquals(1,cleaner.calls);assertTrue(cleaner.seen.none {"meet.example" in it})
    }
    @Test fun `a whole take trigger makes no polishing call at all`()=runTest(dispatcher) {
        profile();val mic=Mic();val cleaner=Cleaner()
        val c=controller(mic,"snippet my meeting link",cleaner);c.take(mic);repo.pendingWork().joinAll()
        assertEquals("a whole take trigger saves the polishing call",0,cleaner.calls)
        assertEquals("https://meet.example/abc",c.state.value.text!!.text);assertEquals("none",c.state.value.text!!.cleanupOutcome)
        assertEquals("https://meet.example/abc",repo.entries().single().text);assertEquals("snippet my meeting link",repo.entries().single().original)
    }
    @Test fun `an ordinary take is still polished once`()=runTest(dispatcher) {
        profile();val mic=Mic();val cleaner=Cleaner()
        val c=controller(mic,"I sent my meeting link yesterday",cleaner);c.take(mic)
        assertEquals(1,cleaner.calls);assertEquals("I sent my meeting link yesterday",c.state.value.text!!.text);assertEquals(0,c.state.value.text!!.snippetsUsed);assertNull(c.state.value.text!!.spoken)
    }
    @Test fun `a snippet the polishing model wrote on its own is never expanded`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"please share the details",Cleaner {"Please share the details at snippet home address."})
        c.take(mic)
        assertEquals("Please share the details at snippet home address.",c.state.value.text!!.text);assertEquals(0,c.state.value.text!!.snippetsUsed)
    }
    @Test fun `an incognito field take never expands`()=runTest(dispatcher) {
        profile();val mic=Mic();val cleaner=Cleaner()
        val c=controller(mic,"snippet my meeting link",cleaner);c.take(mic,ephemeral=true)
        assertEquals("snippet my meeting link",c.state.value.text!!.text);assertEquals(0,c.state.value.text!!.snippetsUsed)
        assertEquals("the polishing call is not skipped either",1,cleaner.calls);assertTrue(repo.entries().isEmpty())
    }
    @Test fun `a Private session take expands and saves nothing`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"snippet my meeting link",Cleaner());c.privateSession(true);c.take(mic)
        assertEquals("https://meet.example/abc",c.state.value.text!!.text);assertTrue(repo.entries().isEmpty());assertNull(c.state.value.entryId)
    }
    private fun nothingChanges(name:String) {
        val mic=Mic();val c=controller(mic,"snippet my meeting link",Cleaner());c.take(mic)
        assertEquals(name,"snippet my meeting link",c.state.value.text!!.text);assertEquals(name,0,c.state.value.text!!.snippetsUsed);assertNull(c.state.value.text!!.spoken)
    }
    @Test fun `switched off, nothing changes`()=runTest(dispatcher) {
        profile();app.appPrefs().edit().putBoolean(SnippetPrefs.ENABLED,false).commit();nothingChanges("switch off")
    }
    @Test fun `with no snippets, nothing changes`()=runTest(dispatcher) {
        profile();index=SnippetIndex.EMPTY;nothingChanges("no snippets")
    }
    @Test fun `with snippets unreadable, nothing changes and dictation still works`()=runTest(dispatcher) {
        profile();index=null;nothingChanges("no store")
    }
    @Test fun `a take with the voice command phrase is a command and no snippet touches it`()=runTest(dispatcher) {
        profile();app.appPrefs().edit().putBoolean("voice_commands_enabled",true).putString("command_trigger_phrase","BabbleScribe Command").commit()
        var asked:String?="unset"
        val mic=Mic();val c=controller(mic,"babblescribe command snippet my meeting link",Cleaner(),snippets={command->asked=command;SnippetIndex.build(listOf(link),"snippet",command)})
        c.take(mic)
        assertEquals("BabbleScribe Command",asked);assertEquals(0,c.state.value.text!!.snippetsUsed)
        assertTrue("babblescribe command" in c.state.value.text!!.text.lowercase())
    }
    private fun commandsOn(phrase:String) {profile();app.appPrefs().edit().putBoolean("voice_commands_enabled",true).putString("command_trigger_phrase",phrase).commit()}
    private fun live(mic:Mic,spoken:String,vararg items:Snippet,cleaner:Cleaner=Cleaner()):StudioController {
        return controller(mic,spoken,cleaner,snippets={command->SnippetIndex.build(items.toList(),"snippet",command)})
    }
    @Test fun `a take whose expansion would open with the command phrase is left as spoken`()=runTest(dispatcher) {
        commandsOn("BabbleScribe Command");val mic=Mic()
        // The build filter drops this snippet, so the index is empty of it; the take stays as spoken either way.
        val c=live(mic,"snippet my meeting link",Snippet("a","my meeting link","BabbleScribe Commands are listed at example.org",1,1));c.take(mic)
        assertEquals("snippet my meeting link",c.state.value.text!!.text.trimEnd('.'));assertEquals(0,c.state.value.text!!.snippetsUsed)
    }
    @Test fun `a take that starts with a longer word than the command phrase is never expanded`()=runTest(dispatcher) {
        commandsOn("BabbleScribe Command");val mic=Mic()
        val c=live(mic,"BabbleScribe Commandos, snippet my meeting link",link);c.take(mic)
        assertEquals(0,c.state.value.text!!.snippetsUsed);assertFalse("meet.example" in c.state.value.text!!.text)
    }
    @Test fun `an expansion that the detector reads as a command through a Tamil vowel sign is left as spoken`()=runTest(dispatcher) {
        commandsOn("கட்டள");val mic=Mic()
        val c=live(mic,"hello snippet my link",Snippet("a","my link","இது கட்டளை பட்டியல்",1,1));c.take(mic)
        assertEquals(0,c.state.value.text!!.snippetsUsed);assertFalse("பட்டியல்" in c.state.value.text!!.text)
    }
    @Test fun `an index that wrongly holds a command making expansion is stopped at the take`()=runTest(dispatcher) {
        commandsOn("கட்டள");val mic=Mic()
        // An index built without the command phrase keeps the entry; the take itself must still refuse the result.
        val bad=Snippet("a","my link","இது கட்டளை பட்டியல்",1,1)
        val c=controller(mic,"hello snippet my link thanks",Cleaner(),snippets={SnippetIndex.build(listOf(bad),"snippet",null)});c.take(mic)
        assertEquals(0,c.state.value.text!!.snippetsUsed)
    }
    @Test fun `the automatic title is made from the spoken words and still lands on the saved note`()=runTest(dispatcher) {
        profile();val mic=Mic();val titles=Titles()
        val filler=(1..60).joinToString(" ") {"word$it"}
        val raw="$filler snippet my meeting link end"
        val c=controller(mic,raw,Cleaner {"$filler, snippet my meeting link, end."},titles)
        c.take(mic)
        waitUntil("title") {runBlocking {repo.entries()}.any {it.title.isNotBlank()}};repo.pendingWork().joinAll()
        assertEquals(1,titles.texts.size);assertFalse("the title model never sees an expansion","meet.example" in titles.texts.single())
        assertTrue("snippet my meeting link" in titles.texts.single())
        val note=repo.entries().single();assertEquals("Meeting plans",note.title);assertTrue("https://meet.example/abc" in note.text)
    }
    @Test fun `retrying polishing expands again, from the spoken words, and counts once`()=runTest(dispatcher) {
        profile();val mic=Mic();var pass=0
        val cleaner=Cleaner {pass++;if(pass==1)"Here is snippet my meeting link." else "Here is, snippet my meeting link, again."}
        val c=controller(mic,"here is snippet my meeting link",cleaner)
        c.take(mic);assertEquals("Here is https://meet.example/abc.",c.state.value.text!!.text)
        val state=c.state.value.copy(text=c.state.value.text!!.copy(cleanupOutcome="raw_fallback"),cleanupRetry=true)
        // Put the take back into a retryable state, as a failed polish would leave it.
        val field=StudioController::class.java.getDeclaredField("mutable").apply {isAccessible=true}
        @Suppress("UNCHECKED_CAST") (field.get(c) as kotlinx.coroutines.flow.MutableStateFlow<StudioState>).value=state
        c.retryCleanup();waitUntil("retried") {cleaner.calls==2 && c.state.value.phase==StudioPhase.READY}
        repo.pendingWork().joinAll()
        assertEquals("Here is, https://meet.example/abc, again.",c.state.value.text!!.text);assertEquals(1,c.state.value.text!!.snippetsUsed)
        assertEquals("Here is, snippet my meeting link, again.",c.state.value.text!!.spoken)
        assertTrue(cleaner.seen.none {"meet.example" in it})
    }
    @Test fun `saving the shown text unchanged keeps the spoken words for Show as spoken`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"here is snippet my meeting link",Cleaner {"Here is snippet my meeting link."});c.take(mic)
        val shown=c.state.value.text!!.text
        c.acceptEdits(shown)
        assertEquals(1,c.state.value.text!!.snippetsUsed);assertEquals("Here is snippet my meeting link.",c.state.value.text!!.spoken)
    }
    @Test fun `an edit that changes the shown text drops Show as spoken so it cannot discard the edit`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"here is snippet my meeting link",Cleaner {"Here is snippet my meeting link."});c.take(mic)
        c.acceptEdits("My own words.")
        assertEquals("My own words.",c.state.value.text!!.text);assertEquals(0,c.state.value.text!!.snippetsUsed);assertNull(c.state.value.text!!.spoken)
    }
    @Test fun `saving an edited text drops Show as spoken too`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"here is snippet my meeting link",Cleaner {"Here is snippet my meeting link."});c.take(mic)
        c.saveResult("Edited words.");waitUntil("saved") {!c.state.value.saving && c.state.value.text!!.text=="Edited words."}
        assertEquals(0,c.state.value.text!!.snippetsUsed);assertNull(c.state.value.text!!.spoken)
    }
    @Test fun `a raw recognition that reads as a command is never expanded even when the polished text does not`()=runTest(dispatcher) {
        commandsOn("BabbleScribe Command");val mic=Mic()
        // Polishing dropped the phrase's prefix, so only the pre expansion check on the raw words can see the command.
        val c=live(mic,"BabbleScribe Commandos snippet my meeting link",link,cleaner=Cleaner {"Snippet my meeting link."});c.take(mic)
        assertEquals(0,c.state.value.text!!.snippetsUsed);assertFalse("meet.example" in c.state.value.text!!.text)
    }
    @Test fun `the command phrase is taken once when a take starts and expansion and delivery both use it`()=runTest(dispatcher) {
        commandsOn("BabbleScribe Command");val mic=Mic()
        var asked:String?="unset"
        val c=controller(mic,"snippet my meeting link",Cleaner(),snippets={command->asked=command;SnippetIndex.build(listOf(link),"snippet",command)})
        c.start(copyOnReady=true)
        // Settings change while the take is recorded.
        app.appPrefs().edit().putBoolean("voice_commands_enabled",false).putString("command_trigger_phrase","Other Phrase").commit()
        mic.done(CapturedAudio(audio));waitUntil("ready") {c.state.value.phase==StudioPhase.READY}
        assertEquals("BabbleScribe Command",asked);assertEquals("BabbleScribe Command",c.state.value.commandPhrase)
    }
    @Test fun `with voice commands off a take carries no command phrase`()=runTest(dispatcher) {
        profile();val mic=Mic();val c=controller(mic,"snippet my meeting link",Cleaner());c.take(mic)
        assertNull(c.state.value.commandPhrase)
    }
    @Test fun `editing a saved note's text clears its snippet count and an unchanged save keeps it`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"here is snippet my meeting link",Cleaner {"Here is snippet my meeting link."});c.take(mic);repo.pendingWork().joinAll()
        val note=repo.entries().single();assertEquals(1,note.snippetsUsed)
        repo.update(note.id,note.text,note.title,note.pinned)
        assertEquals(1,repo.entry(note.id)!!.snippetsUsed)
        repo.update(note.id,"My own words.",note.title,note.pinned)
        assertEquals(0,repo.entry(note.id)!!.snippetsUsed)
    }
    @Test fun `the store's own update clears the snippet count when the text changes`()=runTest(dispatcher) {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        val store=TranscriptStore(TranscriptDatabase(app,"sn-s-${UUID.randomUUID()}.db"),cipher)
        store.put(TranscriptEntry(id="n1",createdAt=1,text="Here is https://meet.example/abc",original="here is snippet my meeting link",snippetsUsed=1))
        assertEquals(1,store.update("n1","Here is https://meet.example/abc","",false)!!.snippetsUsed)
        assertEquals(0,store.update("n1","Different words","",false)!!.snippetsUsed)
    }
    @Test fun `a take that reads as a command under the phrase at its start is not expanded after the phrase changes mid take`()=runTest(dispatcher) {
        commandsOn("BabbleScribe Command");val mic=Mic()
        val c=controller(mic,"BabbleScribe Commandos, snippet my meeting link",Cleaner(),snippets={command->SnippetIndex.build(listOf(link),"snippet",command)})
        c.start(copyOnReady=true)
        app.appPrefs().edit().putBoolean("voice_commands_enabled",false).commit()
        mic.done(CapturedAudio(audio));waitUntil("ready") {c.state.value.phase==StudioPhase.READY}
        assertEquals(0,c.state.value.text!!.snippetsUsed);assertFalse("meet.example" in c.state.value.text!!.text)
    }
    @Test fun `using a version or the recognised words no longer claims the note used snippets`()=runTest(dispatcher) {
        profile();val mic=Mic()
        val c=controller(mic,"here is snippet my meeting link",Cleaner {"Here is snippet my meeting link."});c.take(mic);repo.pendingWork().joinAll()
        val note=repo.entries().single();assertEquals(1,note.snippetsUsed)
        repo.useRaw(note.id)
        assertEquals(0,repo.entry(note.id)!!.snippetsUsed)
        // An edit makes a version of the earlier text; going back to it must not bring the count back either.
        repo.update(note.id,"Other words.",note.title,note.pinned)
        val version=repo.versionsOf(note.id).first()
        assertEquals(0,repo.useVersion(note.id,version.id)!!.snippetsUsed)
    }
}
