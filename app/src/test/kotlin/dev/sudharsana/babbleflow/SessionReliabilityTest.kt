package dev.sudharsana.babbleflow

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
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

/**
 * BW-005: the single session rule at the StudioController / RecordingRuntime level. Every microphone entry point lands in
 * [StudioController.start], so these tests drive that door the way each surface does, and then recreate the observers around it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SessionReliabilityTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val controllers=mutableListOf<StudioController>()
    private val audio get()=CapturedAudio(TestPcm.speech1s())
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    private val runtimeField get()=RecordingRuntime::class.java.getDeclaredField("controller").apply {isAccessible=true}
    private val storeField get()=VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}

    /** Counts every capture the controller asks for, so a second session shows up as a second factory call. */
    private class Mics {
        var created=0;var stops=0;var cancels=0
        private val done=mutableListOf<(CapturedAudio)->Unit>()
        fun factory():StudioAudioSource=object:StudioAudioSource {
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {created++;done+=onComplete}
            override fun stop() {stops++}
            override fun cancel() {cancels++}
        }
        fun finish(data:CapturedAudio,which:Int=done.lastIndex) {done[which](data)}
    }

    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"reliability-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @After fun cleanup() {controllers.forEach {it.close()};runtimeField.set(null,null);storeField.set(null,null)}
    private fun controller(mics:Mics,speech:StudioSpeechProcessor=StudioSpeechProcessor {_,_->StudioText("Hello there")}):StudioController =
        // The bookkeeping after READY (marking the recording complete) runs on the unconfined dispatcher, so it has already run when READY shows: no waiting.
        main.own(StudioController(app,repo,{mics.factory()},speech,{route},{true},bookkeeping=Dispatchers.Unconfined)).also {controllers+=it}
    private suspend fun settle(c:StudioController) {while(c.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}}

    /** Each way the app can ask for a take: Recorder, Home CTA and bottom mic (quick take), floating mic, voice keyboard, guided practice. */
    private val entryPoints:List<Pair<String,(StudioController)->Unit>> = listOf(
        "recorder" to {c->c.start()},
        "quick take (Home Record, bottom mic)" to {c->c.start(copyOnReady=true)},
        "floating mic" to {c->c.start(copyOnReady=true,fromOverlay=true)},
        "voice keyboard" to {c->c.start(copyOnReady=true,source="keyboard",ephemeral=false)},
        "guided practice take" to {c->c.start(ephemeral=true)},
    )

    @Test fun `no entry point opens a second capture while a take is recording or processing`()=runTest(dispatcher) {
        for((first,_) in entryPoints) {
            val mics=Mics();val pending=CompletableDeferred<StudioText>();val c=controller(mics,StudioSpeechProcessor {_,_->pending.await()})
            entryPoints.first {it.first==first}.second(c)
            val session=c.state.value.sessionId
            assertEquals(first,StudioPhase.RECORDING,c.state.value.phase)
            for((other,start) in entryPoints) {start(c);assertEquals("$other during a $first take",1,mics.created);assertEquals(session,c.state.value.sessionId)}
            c.stop();mics.finish(audio);runCurrent()
            assertEquals(StudioPhase.PROCESSING,c.state.value.phase)
            for((other,start) in entryPoints) {start(c);assertEquals("$other while processing a $first take",1,mics.created);assertEquals(session,c.state.value.sessionId)}
            pending.complete(StudioText("done"));settle(c)
            assertEquals(StudioPhase.READY,c.state.value.phase)
            // Once the take is finished the door opens again, with a new session.
            c.start();assertEquals(2,mics.created);assertNotEquals(session,c.state.value.sessionId);c.cancel()
        }
    }

    @Test fun `the microphone lease admits one owner and only the owner can release it`() {
        assertTrue(RecordingLease.acquire("studio-a"))
        try {
            assertFalse(RecordingLease.acquire("overlay-b"));RecordingLease.release("overlay-b")
            assertFalse("a stranger cannot free the microphone",RecordingLease.acquire("overlay-b"))
        } finally {RecordingLease.release("studio-a")}
        assertTrue(RecordingLease.acquire("overlay-b"));RecordingLease.release("overlay-b")
    }

    @Test fun `a recreated view model observes the same runtime session and never starts another`()=runTest(dispatcher) {
        val mics=Mics();val pending=CompletableDeferred<StudioText>();val c=controller(mics,StudioSpeechProcessor {_,_->pending.await()})
        runtimeField.set(null,c)
        fun viewModel(store:ViewModelStore)=ViewModelProvider(store,StudioViewModel.Factory(app,repo))[StudioViewModel::class.java]
        val before=ViewModelStore();val first=viewModel(before)
        first.start(copyOnReady=true);val session=first.state.value.sessionId
        // Rotation: the activity and its view model are destroyed, a new pair is created.
        before.clear()
        assertEquals("destroying the screen does not own the microphone",StudioPhase.RECORDING,c.state.value.phase);assertEquals(0,mics.cancels)
        val second=viewModel(ViewModelStore())
        assertEquals(StudioPhase.RECORDING,second.state.value.phase);assertEquals(session,second.state.value.sessionId)
        second.start(copyOnReady=true);assertEquals(1,mics.created)
        second.stop();mics.finish(audio);runCurrent()
        val during=ViewModelStore();viewModel(during);during.clear()
        assertEquals(StudioPhase.PROCESSING,c.state.value.phase)
        val third=viewModel(ViewModelStore())
        pending.complete(StudioText("after rotation"));settle(c)
        assertEquals(StudioPhase.READY,third.state.value.phase);assertEquals("after rotation",third.state.value.text?.text)
        assertEquals(1,repo.entries().size)
    }

    @Test fun `hiding the app only locks a live recording and never ends processing or invents a take`()=runTest(dispatcher) {
        val mics=Mics();val pending=CompletableDeferred<StudioText>();val c=controller(mics,StudioSpeechProcessor {_,_->pending.await()})
        c.onHidden();assertEquals(StudioPhase.IDLE,c.state.value.phase);assertEquals(0,mics.created)
        c.start(copyOnReady=true)
        c.onHidden();c.onHidden()
        assertEquals(StudioPhase.RECORDING,c.state.value.phase);assertTrue(c.state.value.locked);assertEquals(0,mics.stops)
        c.stop();mics.finish(audio);runCurrent()
        c.onHidden();assertEquals(StudioPhase.PROCESSING,c.state.value.phase)
        pending.complete(StudioText("kept"));settle(c)
        c.onHidden();assertEquals(StudioPhase.READY,c.state.value.phase);assertEquals("kept",c.state.value.text?.text)
        assertEquals(1,mics.created)
    }

    @Test fun `stop is idempotent and ignored when nothing is recording`()=runTest(dispatcher) {
        val mics=Mics();val c=controller(mics)
        c.stop();assertEquals(StudioPhase.IDLE,c.state.value.phase);assertEquals(0,mics.stops)
        c.start();c.stop();c.stop();c.stop()
        assertEquals(1,mics.stops);assertEquals(StudioPhase.PROCESSING,c.state.value.phase)
        mics.finish(audio);runCurrent();settle(c)
        c.stop();assertEquals(1,mics.stops);assertEquals(StudioPhase.READY,c.state.value.phase);assertEquals(1,repo.entries().size)
    }

    @Test fun `cancelling a recording ends the session and a late completion changes nothing`()=runTest(dispatcher) {
        var calls=0;val mics=Mics();val c=controller(mics,StudioSpeechProcessor {_,_->calls++;StudioText("must not appear")})
        c.cancel();assertEquals(StudioPhase.IDLE,c.state.value.phase);assertEquals(0,mics.cancels)
        c.start();val old=c.state.value.sessionId;c.cancel()
        assertEquals(1,mics.cancels);assertEquals(StudioPhase.IDLE,c.state.value.phase)
        mics.finish(audio);runCurrent()
        assertEquals(StudioPhase.IDLE,c.state.value.phase);assertEquals(0,calls);assertTrue(repo.entries().isEmpty())
        // The cancelled capture finishing after a new session began must not feed the new one.
        c.start();val fresh=c.state.value.sessionId;assertNotEquals(old,fresh)
        mics.finish(audio,which=0);runCurrent()
        assertEquals(StudioPhase.RECORDING,c.state.value.phase);assertEquals(fresh,c.state.value.sessionId);assertEquals(0,calls)
        c.cancel()
    }

    @Test fun `a second retry while the first is running sends nothing more, and a dismissed failure cannot be retried`()=runTest(dispatcher) {
        var calls=0;val gate=CompletableDeferred<Unit>();val mics=Mics()
        val c=controller(mics,StudioSpeechProcessor {_,_->if(calls++==0)error("GPU busy");gate.await();StudioText("second try")})
        c.start();mics.finish(audio);runCurrent();settle(c)
        assertEquals(StudioPhase.ERROR,c.state.value.phase);assertTrue(c.state.value.retry)
        c.retry();c.retry();c.retry();runCurrent()
        while(calls<2) {delay(10);yield()}
        assertEquals(StudioPhase.PROCESSING,c.state.value.phase);assertEquals(2,calls)
        gate.complete(Unit);settle(c)
        assertEquals(StudioPhase.READY,c.state.value.phase);c.retry();runCurrent();assertEquals(2,calls)
        assertEquals(1,repo.entries().size)
        // Dismissed failure: the audio is gone from memory and Retry has nothing to resend.
        val deadMics=Mics();val broken=controller(deadMics,StudioSpeechProcessor {_,_->calls++;error("down")})
        broken.start();deadMics.finish(audio);runCurrent();settle(broken)
        assertEquals(StudioPhase.ERROR,broken.state.value.phase);assertEquals(3,calls)
        broken.dismissError(broken.state.value.sessionId);broken.retry();runCurrent()
        assertEquals(StudioPhase.IDLE,broken.state.value.phase);assertEquals(3,calls)
    }

    private fun savedRecording(chunksCached:Int,status:String):Pair<VoiceRecordingStore,VoiceRecording> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(File(app.cacheDir,"reliability-voices-${UUID.randomUUID()}"),AesHistoryCipher {key})
        val id=UUID.randomUUID().toString();store.create(id,16000)
        store.append(id,TestPcm.speech1s())
        repeat(chunksCached) {store.text(id,it,StudioText("cached words"))}
        store.update(store.get(id).copy(status=status))
        storeField.set(null,store)
        return store to store.get(id)
    }

    @Test fun `a recording left transcribing by a killed process can be recovered and finishes complete`()=runTest(dispatcher) {
        for(status in listOf("transcribing","interrupted","saved")) {
            val (store,record)=savedRecording(0,status);var calls=0
            val c=controller(Mics(),StudioSpeechProcessor {_,_->calls++;StudioText("recovered")})
            c.recover(record);runCurrent();settle(c)
            assertEquals(status,StudioPhase.READY,c.state.value.phase);assertEquals(1,calls)
            assertEquals("complete",store.get(record.id).status);assertTrue(status,repo.entries().any {it.recordingId==record.id})
            store.root.deleteRecursively()
        }
    }

    private fun twoPartRecording(cached:Int,status:String):Pair<VoiceRecordingStore,VoiceRecording> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(File(app.cacheDir,"reliability-voices-${UUID.randomUUID()}"),AesHistoryCipher {key})
        val id=UUID.randomUUID().toString();store.create(id,16000)
        repeat(7) {store.append(id,TestPcm.speechMs(5_000))} // 35 s: two speech chunks
        repeat(cached) {store.text(id,it,StudioText("cached part $it"))}
        store.update(store.get(id).copy(status=status));storeField.set(null,store)
        return store to store.get(id)
    }

    @Test fun `recovery sends only the missing parts of an unfinished recording and everything for a finished one`()=runTest(dispatcher) {
        for((status,cached,expected) in listOf(Triple("transcribing",1,1),Triple("saved",1,1),Triple("interrupted",1,1),Triple("complete",2,2),Triple("saved",0,2))) {
            val (store,record)=twoPartRecording(cached,status);var calls=0
            val c=controller(Mics(),StudioSpeechProcessor {_,_->calls++;StudioText("fresh")})
            c.recover(record);runCurrent();settle(c)
            assertEquals("$status with $cached cached",StudioPhase.READY,c.state.value.phase);assertEquals("$status with $cached cached",expected,calls)
            store.root.deleteRecursively()
        }
    }

    @Test fun `a stale transcribing or recording record becomes recoverable and keeps its audio and parts`() {
        val (store,record)=twoPartRecording(1,"transcribing")
        val fixed=staleReconciled(record) {false}!!
        assertEquals("interrupted",fixed.status);assertEquals("Transcription stopped. Tap Transcribe to continue.",fixed.message)
        store.update(fixed);val read=store.get(record.id)
        assertEquals(record.chunks,read.chunks);assertEquals(record.frames,read.frames);assertEquals(1,read.transcriptChunks);assertEquals("cached part 0",store.text(record.id,0).original)
        assertNull("a live session owns it",staleReconciled(record) {it==record.id})
        assertEquals("interrupted",staleReconciled(record.copy(status="recording")) {it=="other"}!!.status)
        for(s in listOf("saved","complete","interrupted","synthetic"))assertNull(s,staleReconciled(record.copy(status=s)) {false})
        store.root.deleteRecursively()
    }

    @Test fun `recovery refuses while a take is live and keeps the audio when the provider is down`()=runTest(dispatcher) {
        val (store,record)=savedRecording(0,"transcribing");val mics=Mics();val c=controller(mics,StudioSpeechProcessor {_,_->error("offline")})
        c.start();c.recover(record);assertEquals(StudioPhase.RECORDING,c.state.value.phase);assertEquals("transcribing",store.get(record.id).status);c.cancel()
        c.recover(record);runCurrent();settle(c)
        assertEquals(StudioPhase.ERROR,c.state.value.phase)
        assertEquals("saved",store.get(record.id).status);assertEquals(1,store.get(record.id).chunks)
        store.root.deleteRecursively()
    }
}
