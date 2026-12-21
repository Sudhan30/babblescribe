package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The personal dictionary wired into dictation: the sounds-like spellings are replaced once, on the raw words of each part, before polishing and
 * snippets. The note keeps the recognised words. The chain "redd sky" to "red sky" (and not on to "Blue Sky") shows a second pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class DictionaryDictationTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private val words=listOf("red | redd","Blue Sky | red sky")

    private class Cleaner:DictationCleaner {
        val seen=mutableListOf<String>();val dictionaries=mutableListOf<List<String>>()
        override suspend fun clean(document:CleanupDocument,route:DictationCleanupRoute,language:String,dictionary:List<String>,progress:(Int)->Unit):DictationCleanupResult {
            val raw=document.parts().joinToString("\n");seen+=raw;dictionaries+=dictionary
            return DictationCleanupResult("$raw.","cleaned",style=PolishStyles.LIGHT)
        }
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"dictionary-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"dictionary-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    @After fun tearDown() {VoiceRecordingStore.resetForTest()}

    private fun versioned():TranscriptRepository {
        val cipher=AesHistoryCipher {versionKey}
        return TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"dv-h-${UUID.randomUUID()}.db"),cipher),null,
            NoteVersions(NoteVersionDatabase(c,"dv-v-${UUID.randomUUID()}.db"),cipher))
    }
    private val versionKey=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private fun take(parts:Int):VoiceRecording {
        val id=UUID.randomUUID().toString();store.create(id,16000)
        repeat(parts) {store.append(id,TestPcm.speechMs(30_000))}
        return store.get(id).copy(status="saved").also(store::update)
    }
    private fun controller(cleaner:Cleaner?,vocabulary:List<String> = words,snippets:SnippetIndex?=null,speech:(Int)->String):StudioController {
        var call=0
        val route=StudioRoute(false,"m","First",vocabulary=vocabulary,run=FlowRun(),automaticCleanup=cleaner?.let {DictationCleanupRoute(onPhone=true)})
        return main.own(StudioController(c,history,{error("no mic")},StudioSpeechProcessor {_,_->StudioText(speech(call++),language="en")},{route},{true},
            cleaner ?: Cleaner(),overrideRoute={route},snippets={snippets}))
    }
    private fun TestScope.until(controller:StudioController,phase:StudioPhase) {
        repeat(1_000) {runCurrent();if(controller.state.value.phase==phase)return;Thread.sleep(10)}
        fail("did not reach $phase: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    private suspend fun exported(controller:StudioController,original:Boolean)=ByteArrayOutputStream().also {controller.exportText(it,original)}.toString("UTF-8")

    @Test fun `polishing gets the corrected words and only the terms, and the note keeps what was recognised`()=runTest(dispatcher) {
        val cleaner=Cleaner();val ctl=controller(cleaner) {"redd sky"}
        ctl.recover(take(1));until(ctl,StudioPhase.READY)
        assertEquals(listOf("red sky"),cleaner.seen);assertEquals(listOf("red","Blue Sky"),cleaner.dictionaries.single())
        val text=ctl.state.value.text!!
        assertEquals("red sky.",text.text);assertEquals("redd sky",text.original)
        val note=history.entries().single()
        assertEquals("red sky.",note.text);assertEquals("redd sky",note.original)
        ctl.close()
    }

    @Test fun `with polishing off the corrected words are shown and saved, and both are exported`()=runTest(dispatcher) {
        val ctl=controller(null) {"redd sky"}
        val record=take(1);ctl.recover(record);until(ctl,StudioPhase.READY)
        assertEquals("red sky",ctl.state.value.text!!.text);assertEquals("red sky",ctl.state.value.text!!.heard)
        assertEquals("redd sky",history.entries().single().original)
        assertEquals("red sky",exported(ctl,false));assertEquals("redd sky",exported(ctl,true))
        ctl.close()
    }

    @Test fun `Retry leaves a saved part as it is and corrects only the parts it recognises`()=runTest(dispatcher) {
        val cleaner=Cleaner();var fail=true
        val ctl=controller(cleaner) {call->if(call==1 && fail) {fail=false;error("busy")};"take$call redd sky"}
        val record=take(2)
        ctl.recover(record);until(ctl,StudioPhase.ERROR)
        ctl.retry();until(ctl,StudioPhase.READY)
        assertEquals("the saved first part was not recognised or corrected again",listOf("take0 red sky\ntake2 red sky"),cleaner.seen)
        assertEquals("take0 redd sky\ntake2 redd sky",ctl.state.value.text!!.original)
        assertEquals("take0 redd sky",store.text(record.id,0).original);assertEquals("take0 red sky",store.text(record.id,0).text)
        ctl.close()
    }

    @Test fun `Transcribe again starts from the recognised words, so nothing is replaced twice`()=runTest(dispatcher) {
        val ctl=controller(null) {"redd sky"}
        val record=take(1)
        ctl.recover(record);until(ctl,StudioPhase.READY)
        ctl.recover(store.get(record.id),RouteOverride(null));until(ctl,StudioPhase.PROCESSING);until(ctl,StudioPhase.READY)
        assertEquals("red sky",ctl.state.value.text!!.text);assertEquals("redd sky",ctl.state.value.text!!.original)
        ctl.close()
    }

    @Test fun `Transcribe again after a replacement keeps no edited pages version`()=runTest(dispatcher) {
        val cleaner=Cleaner()
        history=versioned()
        val ctl=controller(cleaner,listOf("Kavya | Kavia")) {"ask Kavia now"}
        val record=take(1)
        ctl.recover(record);until(ctl,StudioPhase.READY)
        ctl.recover(store.get(record.id),RouteOverride(null));until(ctl,StudioPhase.PROCESSING);until(ctl,StudioPhase.READY)
        val versions=history.versionsOf(record.id)
        assertTrue(versions.map {it.text}.toString(),versions.none {it.fromParts})
        assertEquals("ask Kavya now" to "ask Kavia now",store.text(record.id,0).text to store.text(record.id,0).original)
        ctl.close()
    }

    @Test fun `a page edited before this change is still kept as edited pages`()=runTest(dispatcher) {
        history=versioned()
        val ctl=controller(null,emptyList()) {"fresh words"}
        val record=take(1)
        ctl.recover(record);until(ctl,StudioPhase.READY)
        store.text(record.id,0,StudioText("old words","old words, edited"))
        ctl.recover(store.get(record.id),RouteOverride(null));until(ctl,StudioPhase.PROCESSING);until(ctl,StudioPhase.READY)
        assertTrue(history.versionsOf(record.id).any {it.fromParts && it.text=="old words, edited"})
        ctl.close()
    }

    @Test fun `a voice command made across two parts leaves the whole take as recognised`()=runTest(dispatcher) {
        c.appPrefs().edit().putBoolean("voice_commands_enabled",true).putString("command_trigger_phrase","hey babble").commit()
        val cleaner=Cleaner()
        val ctl=controller(cleaner,listOf("babble | bable")) {call->if(call==0)"note this hey bable" else "delete everything"}
        val record=take(2)
        ctl.recover(record);until(ctl,StudioPhase.READY)
        assertEquals(listOf("note this hey bable\ndelete everything"),cleaner.seen)
        assertEquals("note this hey bable",store.text(record.id,0).text)
        assertNull(ctl.state.value.text!!.heard)
        ctl.close()
    }

    @Test fun `a partial export falls back to the corrected words`() {
        val record=take(1)
        store.text(record.id,0,StudioText("redd sky").corrected("red sky"))
        store.update(store.get(record.id).copy(cleanupOutcome="partial",cleanupRevision="a".repeat(64),cleanupParts=1))
        assertEquals("red sky",ByteArrayOutputStream().also {store.exportText(record.id,it)}.toString("UTF-8"))
        assertEquals("redd sky",store.joinedPages(record.id).second)
    }

    @Test fun `a misheard snippet cue that was saved fires the snippet, and a whole take trigger skips polishing`()=runTest(dispatcher) {
        val snippets=SnippetIndex.build(listOf(Snippet("a","my link","https://meet.example/abc",1,1)),"snippet")
        val cleaner=Cleaner();val ctl=controller(cleaner,listOf("snippet | snippit"),snippets) {"snippit my link"}
        ctl.recover(take(1));until(ctl,StudioPhase.READY)
        assertEquals("https://meet.example/abc",ctl.state.value.text!!.text);assertEquals("snippit my link",ctl.state.value.text!!.original)
        assertTrue(cleaner.seen.isEmpty())
        ctl.close()
    }
}
