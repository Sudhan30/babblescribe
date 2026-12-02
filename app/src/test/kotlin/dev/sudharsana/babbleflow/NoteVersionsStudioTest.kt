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

/** ADR-006 V2: Studio runs over a note that already exists must never delete it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NoteVersionsStudioTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private lateinit var versions:NoteVersions
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    private val storeField get()=VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}
    private val controllers=mutableListOf<StudioController>()
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        versions=NoteVersions(NoteVersionDatabase(app,"sv-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"studio-v-${UUID.randomUUID()}.db"),cipher),null,versions)
    }
    @After fun cleanup() {controllers.forEach {it.close()};storeField.set(null,null)}
    /** The work runs on real IO threads, so the deadline is on the real clock, not on the test's virtual time. */
    private fun waitUntil(what:String,test:()->Boolean) {
        val deadline=System.nanoTime()+10_000_000_000L
        while(System.nanoTime()<deadline) {if(test())return;Thread.sleep(5)}
        fail(what)
    }
    /** Waits for the repository worker's own jobs (such as a discard), so a wrong delete has certainly landed before looking. */
    private suspend fun letWorkersRun() {repo.pendingWork().joinAll()}

    @Test fun cancellingARecoveryNeverDeletesTheNoteThatAlreadyExists()=runTest(dispatcher) {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(File(app.cacheDir,"studio-v-${UUID.randomUUID()}"),AesHistoryCipher {key})
        val id=UUID.randomUUID().toString();store.create(id,16000);store.append(id,TestPcm.speech1s())
        store.update(store.get(id).copy(status="complete"));storeField.set(null,store)
        val note=TranscriptEntry(id=id,text="first words",recordingId=id,title="Mine")
        assertTrue(repo.save(note,repo.policy()))
        repo.update(id,"edited words","Mine",false,"v")
        val rowsBefore=repo.versionsOf(id).size;assertEquals(2,rowsBefore)
        var started=false;val pending=CompletableDeferred<StudioText>()
        val c=main.own(StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->started=true;pending.await()},{route},{true})).also {controllers+=it}
        c.recover(store.get(id));runCurrent()
        waitUntil("speech started") {runCurrent();started}
        c.cancel();pending.complete(StudioText("late"));runCurrent();letWorkersRun()
        assertEquals("edited words",repo.entry(id)?.text);assertEquals("Mine",repo.entry(id)?.title);assertEquals(rowsBefore,repo.versionsOf(id).size)
        store.root.deleteRecursively()
    }
    @Test fun aRetryThatComesBackBlankLeavesTheSavedNoteAlone()=runTest(dispatcher) {
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        app.saveConnection(p,"");PolishFlows.choose(app,true,p.id,p.model)
        val cleanupRoute=StudioRoute(false,"whisper-large-v3","Fixture GPU",automaticCleanup=CleanupRouting.capture(app))
        class Mic:StudioAudioSource {
            lateinit var done:(CapturedAudio)->Unit
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {};override fun cancel() {}
        }
        val mic=Mic();var clean=0
        val c=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world")},{cleanupRoute},{true},
            DictationCleaner {doc,_,_,_,_->clean++;if(clean==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult("","empty")})).also {controllers+=it}
        c.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent()
        waitUntil("ready") {runCurrent();c.state.value.phase==StudioPhase.READY}
        assertEquals(1,repo.entries().size)
        c.retryCleanup();runCurrent()
        waitUntil("retry finished") {runCurrent();clean==2 && c.state.value.phase==StudioPhase.READY}
        letWorkersRun()
        assertEquals(1,repo.entries().size);assertEquals("um hello world",repo.entries().single().text)
    }
}
