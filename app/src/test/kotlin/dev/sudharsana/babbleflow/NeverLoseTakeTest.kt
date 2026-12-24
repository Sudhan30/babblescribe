package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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

/** A take that is the only copy of something is not dropped by a settings change, a save still running or a list that hides it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class NeverLoseTakeTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main=MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private lateinit var notes:TranscriptDatabase
    @Volatile private var notesWillNotOpen=false
    private val gate=Gate()
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))

    /** Holds the next write of the history, inside the save and before its last check. */
    private class Gate:HistoryCipher {
        private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        private val inner=AesHistoryCipher {key}
        @Volatile var armed=false
        val reached=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        @Volatile var writeFails=false
        @Volatile var readFails=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(writeFails)throw java.io.IOException("disk full")
            if(armed) {armed=false;reached.countDown();check(release.await(20,java.util.concurrent.TimeUnit.SECONDS))}
            return inner.encrypt(bytes,aad)
        }
        override fun decrypt(bytes:ByteArray,aad:ByteArray):ByteArray {if(readFails)throw java.io.IOException("unreadable");return inner.decrypt(bytes,aad)}
    }
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        LiveWork.clearForTest()
        history=TranscriptRepository(c,TranscriptStore(notesDatabase(),gate))
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        store=VoiceRecordingStore.createForTest(File(c.cacheDir,"nlt-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    @After fun restore() {gate.release.countDown();VoiceRecordingStore.resetForTest()}

    private fun historyOn(on:Boolean) {c.appPrefs().edit().putBoolean("save_history",on).commit()}
    private fun take(id:String=UUID.randomUUID().toString()):CapturedAudio {
        store.create(id,16000);store.append(id,TestPcm.speech1s())
        return CapturedAudio(recording=store.modify(id) {it.copy(status="saved")},store=store)
    }
    private fun controller(mic:Mic,speech:StudioSpeechProcessor,provider:()->StudioRoute={route},cleaner:DictationCleaner?=null)=main.own(
        StudioController(c,history,{mic},speech,provider,{true},cleaner ?: AndroidDictationCleaner(c),recordings={store},bookkeeping=Dispatchers.Unconfined))
    private fun TestScope.until(what:String,test:()->Boolean) {
        val end=System.nanoTime()+20_000_000_000L
        while(System.nanoTime()<end) {runCurrent();if(test())return;Thread.yield()}
        fail(what)
    }
    private fun TestScope.settle(controller:StudioController) =until("still processing") {controller.state.value.phase!=StudioPhase.PROCESSING}
    /** The jobs that run after a take or a close, so their result can be read without waiting on a clock. */
    private fun afterwards(controller:StudioController) {
        val scope=StudioController::class.java.getDeclaredField("bookkeepingScope").apply {isAccessible=true}.get(controller) as CoroutineScope
        runBlocking {withTimeout(20_000) {scope.coroutineContext[Job]!!.children.toList().joinAll()}}
    }

    // Item 29: a changed setting

    private fun settingsChange(private:Boolean) = runTest(dispatcher) {
        val mic=Mic();var current=route;var calls=0
        val controller=controller(mic,StudioSpeechProcessor {_,_->if(calls++==0)throw SpeechFailed(FailureKind.KEY_REJECTED,Delivery.NOT_SENT,"Key rejected");StudioText("Recovered words")},{current})
        if(private)controller.privateSession(true) else historyOn(false)
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s(),temporary=true));settle(controller)
        current=route.copy(model="another-model");controller.retry();runCurrent()
        assertEquals("nothing is sent to the changed route",1,calls)
        assertEquals(c.getString(R.string.studio_settings_changed_retry),controller.state.value.message)
        assertTrue(controller.state.value.retry)
        assertEquals(TakeHold.TEMPORARY_AUDIO,controller.takeHeldFor(SURFACE_OVERLAY))
        current=route;controller.retry();settle(controller)
        assertEquals("Recovered words",controller.state.value.text?.text)
        assertNull(controller.state.value.entryId);assertTrue(history.entries().isEmpty())
    }
    @Test fun `a private take keeps Retry when the settings changed, and is still never stored`()=settingsChange(private=true)
    @Test fun `a take with history off keeps Retry when the settings changed`()=settingsChange(private=false)

    // Item 40 and PR 21 (b): a close during a save

    @Test fun `a close during the save of Retry polishing does not bring the result back`()=runTest(dispatcher) {
        val profile=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        c.saveConnection(profile,"");PolishFlows.choose(c,true,profile.id,profile.model)
        val polished=route.copy(automaticCleanup=CleanupRouting.capture(c))
        val mic=Mic();var clean=0
        val controller=controller(mic,StudioSpeechProcessor {_,_->StudioText("um hello world")},{polished},
            DictationCleaner {doc,_,_,_,_->if(++clean==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult("Hello world.","cleaned")})
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));settle(controller)
        gate.armed=true;controller.retryCleanup()
        until("the save was never reached") {gate.reached.count==0L}
        val job=controller.processingJobForTest()!!
        controller.cancel();gate.release.countDown()
        until("the run never ended") {job.isCompleted}
        assertEquals(StudioPhase.IDLE,controller.state.value.phase);assertNull(controller.state.value.text)
        assertEquals("the note keeps what it had","um hello world",history.entries().single().text)
    }

    @Test fun `a close after Save as note wrote the note but before it returned keeps the audio`()=runTest(dispatcher) {
        val mic=Mic();val audio=take()
        val controller=controller(mic,StudioSpeechProcessor {_,_->historyOn(false);StudioText("kept words")})
        controller.start();mic.done(audio);settle(controller);afterwards(controller)
        val id=audio.recording!!.id
        assertEquals("history went off during the take, so it is marked",VoiceRecording.DISCARDED,store.get(id).status)
        historyOn(true)
        val before=history.changes.value
        controller.saveResult();runCurrent()
        // The write has finished; its return to the controller waits on the test's main dispatcher, which has not run.
        runBlocking {withTimeout(20_000) {history.changes.first {it>before}}}
        controller.cancel();afterwards(controller)
        assertEquals("the note names this audio",id,history.entries().single().recordingId)
        assertTrue("its audio is still there",store.exists(id))
        assertEquals("complete",store.get(id).status)
    }

    @Test fun `closing a marked take that no note names still deletes its audio`()=runTest(dispatcher) {
        val mic=Mic();val audio=take()
        val controller=controller(mic,StudioSpeechProcessor {_,_->historyOn(false);StudioText("not kept")})
        controller.start();mic.done(audio);settle(controller);afterwards(controller)
        controller.cancel();afterwards(controller)
        assertFalse(store.exists(audio.recording!!.id));assertTrue(history.entries().isEmpty())
    }

    @Test fun `Retry polishing with history off does not count as a save that began`()=runTest(dispatcher) {
        val profile=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        c.saveConnection(profile,"");PolishFlows.choose(c,true,profile.id,profile.model)
        val polished=route.copy(automaticCleanup=CleanupRouting.capture(c))
        val mic=Mic();val audio=take();var clean=0
        // A note that names this audio and, once unreadable, holds it back: only asked after a save of the take began.
        history.save(TranscriptEntry(id="restore-other",text="another note",recordingId=audio.recording!!.id),history.policy())
        val controller=controller(mic,StudioSpeechProcessor {_,_->historyOn(false);StudioText("um not kept")},{polished},
            DictationCleaner {doc,_,_,_,_->if(++clean==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult("Not kept.","cleaned")})
        controller.start();mic.done(audio);settle(controller);afterwards(controller)
        controller.retryCleanup();until("polishing did not run again") {clean==2};settle(controller)
        // A note that cannot be read might name the audio only if a save had begun.
        gate.readFails=true
        controller.cancel();afterwards(controller)
        assertFalse(store.exists(audio.recording!!.id))
    }

    // History switched off WHILE recording: the take is handled like one started with history off

    private fun uploads()=ArrayList<String>().also {up->runBlocking {VoiceSyncWorker.syncRecords(store,{false}) {up+=it}}}
    private fun assertNotKept(controller:StudioController,id:String) {
        assertTrue("nothing is saved to Notes",runBlocking {history.entries()}.isEmpty())
        assertNull(controller.state.value.entryId)
        assertFalse("nothing is synced",id in uploads())
        if(store.exists(id))assertEquals(VoiceRecording.DISCARDED,store.get(id).status)
    }
    private fun switchedOffWhileRecording(alreadyMarked:Boolean)=runTest(dispatcher) {
        val mic=Mic();var calls=0
        val controller=controller(mic,StudioSpeechProcessor {_,_->calls++;StudioText("spoken words")})
        controller.start();historyOn(false);controller.stop()
        var audio=take();val id=audio.recording!!.id
        // What the capture thread writes when it sees history off as the take ends.
        if(alreadyMarked)audio=audio.copy(recording=store.modify(id) {it.copy(status=VoiceRecording.DISCARDED)})
        mic.done(audio);settle(controller);afterwards(controller)
        assertEquals(1,calls);assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertEquals("spoken words",controller.state.value.text?.text)
        assertEquals(c.getString(R.string.l10n_fin_a_not_saved),controller.state.value.message)
        assertNotKept(controller,id)
        controller.cancel();afterwards(controller)
        assertFalse("the audio goes when the result is closed",store.exists(id))
    }
    @Test fun `history switched off while recording still gives the words and keeps nothing`()=switchedOffWhileRecording(alreadyMarked=false)
    @Test fun `a take the capture thread marked is transcribed too`()=switchedOffWhileRecording(alreadyMarked=true)

    @Test fun `a take switched off while recording keeps Retry on failure and stays out of Notes with history on again`()=runTest(dispatcher) {
        val mic=Mic();var calls=0
        val controller=controller(mic,StudioSpeechProcessor {_,_->if(calls++==0)throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection");StudioText("second time")})
        controller.start();historyOn(false)
        val audio=take();val id=audio.recording!!.id
        mic.done(audio);settle(controller);afterwards(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        assertTrue(store.exists(id));assertNotKept(controller,id)
        assertEquals(TakeHold.TEMPORARY_AUDIO,controller.takeHeldFor(SURFACE_KEYBOARD))
        historyOn(true)
        controller.retry();settle(controller);afterwards(controller)
        assertEquals("second time",controller.state.value.text?.text)
        assertNotKept(controller,id)
        controller.cancel();afterwards(controller)
        assertFalse(store.exists(id));assertTrue(history.entries().isEmpty())
    }

    @Test fun `history switched on again before the words arrive saves nothing`()=runTest(dispatcher) {
        val mic=Mic();val pending=CompletableDeferred<StudioText>()
        val controller=controller(mic,StudioSpeechProcessor {_,_->pending.await()})
        controller.start();historyOn(false)
        val audio=take();val id=audio.recording!!.id
        mic.done(audio);until("not transcribing") {store.get(id).status==VoiceRecording.DISCARDED}
        assertTrue("Stop transcription asks first",controller.stopLosesAudio())
        historyOn(true);pending.complete(StudioText("late words"));settle(controller);afterwards(controller)
        assertEquals("late words",controller.state.value.text?.text)
        assertNotKept(controller,id)
    }

    @Test fun `a close during the transcription of a take switched off while recording deletes it`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(mic,StudioSpeechProcessor {_,_->awaitCancellation()})
        controller.start();historyOn(false)
        val audio=take();val id=audio.recording!!.id
        mic.done(audio);until("not transcribing") {controller.stopLosesAudio() && store.get(id).status==VoiceRecording.DISCARDED}
        historyOn(true);controller.cancel();afterwards(controller)
        assertFalse(store.exists(id));assertTrue(history.entries().isEmpty())
    }

    @Test fun `audio left by a stopped app is deleted at the next start`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(mic,StudioSpeechProcessor {_,_->StudioText("words")})
        controller.start();historyOn(false)
        val audio=take();val id=audio.recording!!.id
        mic.done(audio);settle(controller);afterwards(controller)
        assertTrue("the result is still open",store.exists(id))
        // Android stops the app: nothing closes the take, and the next start has no job for it, with history on again.
        historyOn(true);LiveWork.clearForTest();DiscardedTakes.sweep(c)
        assertFalse(store.exists(id));assertTrue(history.entries().isEmpty())
    }

    @Test fun `an empty take switched off while recording is deleted at once`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(mic,StudioSpeechProcessor {_,_->StudioText("words")})
        controller.start();historyOn(false)
        val id=UUID.randomUUID().toString();store.create(id,16000)
        mic.done(CapturedAudio(recording=store.modify(id) {it.copy(status="saved")},store=store));runCurrent();afterwards(controller)
        assertEquals(StudioFault.NO_SPEECH,controller.state.value.failure?.fault)
        assertFalse(store.exists(id))
    }

    @Test fun `no speech on a marked take does not say it is in Notes, with history on again`()=runTest(dispatcher) {
        val mic=Mic();val pending=CompletableDeferred<StudioText>()
        val controller=controller(mic,StudioSpeechProcessor {_,_->pending.await()})
        controller.start();historyOn(false)
        val audio=take();val id=audio.recording!!.id
        mic.done(audio);until("not transcribing") {store.get(id).status==VoiceRecording.DISCARDED && controller.stopLosesAudio()}
        historyOn(true);pending.complete(StudioText(""));settle(controller)
        val said=controller.state.value.message
        assertFalse(said,said.contains(c.getString(R.string.studio_no_speech_kept)) || said.contains(c.getString(R.string.studio_nothing_kept)))
    }

    @Test fun `a take started with history off is as before`()=runTest(dispatcher) {
        historyOn(false)
        val mic=Mic();val controller=controller(mic,StudioSpeechProcessor {_,_->StudioText("off words")})
        controller.start();historyOn(true)
        mic.done(CapturedAudio(TestPcm.speech1s(),temporary=true));settle(controller)
        assertEquals("off words",controller.state.value.text?.text)
        assertEquals(c.getString(R.string.l10n_fin_a_not_saved),controller.state.value.message)
        assertTrue(history.entries().isEmpty())
    }

    // Item 3: what Stop transcription would lose

    @Test fun `Stop asks for a temporary take that is not transcribed yet, also while its audio is still being saved`()=runTest(dispatcher) {
        val mic=Mic();val pending=CompletableDeferred<StudioText>()
        val controller=controller(mic,StudioSpeechProcessor {_,_->pending.await()})
        historyOn(false)
        controller.start();controller.stop()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase);assertTrue("no audio yet",controller.stopLosesAudio())
        mic.done(CapturedAudio(TestPcm.speech1s(),temporary=true));runCurrent()
        assertTrue(controller.stopLosesAudio())
    }
    @Test fun `Stop does not ask for a take that is kept, and does once history is switched off during it`()=runTest(dispatcher) {
        val mic=Mic();val pending=CompletableDeferred<StudioText>()
        val controller=controller(mic,StudioSpeechProcessor {_,_->pending.await()})
        controller.start();controller.stop();assertFalse(controller.stopLosesAudio())
        mic.done(take());runCurrent();assertFalse(controller.stopLosesAudio())
        historyOn(false);assertTrue(controller.stopLosesAudio())
    }

    // Found on the phone: a failed take is in Notes at once

    @Test fun `a failed take whose audio is saved is listed while it is held, and Try again from there works`()=runTest(dispatcher) {
        val mic=Mic();val audio=take();val id=audio.recording!!.id;var calls=0;val pending=CompletableDeferred<Unit>()
        val controller=controller(mic,StudioSpeechProcessor {_,_->if(calls++==0) {pending.await();error("GPU busy")};StudioText("second time")})
        controller.start()
        // The fake microphone does not use the take's id, so the recording is made under it here.
        val own=controller.state.value.sessionId
        store.create(own,16000);store.append(own,TestPcm.speech1s())
        mic.done(CapturedAudio(recording=store.modify(own) {it.copy(status="saved")},store=store));runCurrent()
        val source=NotesIndexSources.of(history,store,MeetingRuntime.get(c),LiveWork::isBusy,MutableStateFlow(false))
        val holder=NotesIndexHolder(backgroundScope,source,debounceMs=10,io=dispatcher)
        fun listed()=holder.rows.value.orEmpty().any {it.recordingId==own}
        holder.start();until("first list") {holder.builds>0}
        assertFalse("a running take is not listed",listed())
        pending.complete(Unit);settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        until("listed while the Recorder still holds it") {advanceTimeBy(20);listed()}
        controller.recover(store.get(own));settle(controller)
        assertEquals("second time",controller.state.value.text?.text);assertEquals(own,controller.state.value.entryId)
        assertEquals(1,history.entries().size)
        holder.release()
    }

    @Test fun `the list is rebuilt when a job lets go of a recording although no store changed`()=runTest(dispatcher) {
        val id=take().recording!!.id
        LiveWork.register(id,LiveKind.TAKE_RUNNING)
        val holder=NotesIndexHolder(backgroundScope,NotesIndexSources.of(history,store,MeetingRuntime.get(c),LiveWork::isBusy,MutableStateFlow(false)),debounceMs=10,io=dispatcher)
        holder.start();until("first list") {holder.builds>0}
        assertTrue(holder.rows.value!!.isEmpty())
        LiveWork.register(id,LiveKind.TAKE);LiveWork.unregister(id,LiveKind.TAKE_RUNNING)
        until("not rebuilt") {advanceTimeBy(20);holder.rows.value!!.singleOrNull()?.recordingId==id}
        holder.release()
    }

    @Test fun `Retry after the held take was deleted from Notes sends nothing`()=runTest(dispatcher) {
        val mic=Mic();val audio=take();var calls=0
        val controller=controller(mic,StudioSpeechProcessor {_,_->calls++;error("GPU busy")})
        controller.start();mic.done(audio);settle(controller)
        store.delete(audio.recording!!.id)
        controller.retry();settle(controller)
        assertEquals(1,calls);assertFalse(controller.state.value.retry)
        assertEquals(c.getString(R.string.studio_retry_audio_deleted),controller.state.value.message)
    }

    // History switched off during a take: the Recorder holds the only copy Notes does not hide

    @Test fun `a failed take marked for history is held, and keeps Retry when the settings changed`()=runTest(dispatcher) {
        val mic=Mic();var current=route
        val controller=controller(mic,StudioSpeechProcessor {_,_->historyOn(false);throw SpeechFailed(FailureKind.OFFLINE,Delivery.NOT_SENT,"No connection")},{current})
        controller.start();mic.done(take());settle(controller);afterwards(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        assertEquals(TakeHold.TEMPORARY_AUDIO,controller.takeHeldFor(SURFACE_OVERLAY))
        current=route.copy(model="another-model");controller.retry();runCurrent()
        assertTrue(controller.state.value.retry)
        assertEquals(c.getString(R.string.studio_settings_changed_retry),controller.state.value.message)
    }

    @Test fun `closing a take lets go of the words kept for Stop`()=runTest(dispatcher) {
        val mic=Mic();val controller=polishing(mic,DictationCleaner {doc,_,_,_,_->DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable")})
        controller.privateSession(true);controller.start();mic.done(CapturedAudio(TestPcm.speech1s(),temporary=true));settle(controller)
        controller.retryCleanup();settle(controller)
        fun kept()=StudioController::class.java.getDeclaredField("beforeCleanupRetry").apply {isAccessible=true}.get(controller)
        assertNotNull(kept())
        controller.cancel()
        assertNull(kept())
    }

    @Test fun `a stopped polishing run reports no progress into a newer one`()=runTest(dispatcher) {
        val mic=Mic();val reports=java.util.concurrent.CopyOnWriteArrayList<(Int)->Unit>()
        val controller=polishing(mic,DictationCleaner {doc,_,_,_,progress->
            reports+=progress
            if(reports.size==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else awaitCancellation()
        })
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));settle(controller)
        controller.retryCleanup();until("first retry") {reports.size==2}
        controller.stopTranscription()
        controller.retryCleanup();until("second retry") {reports.size==3}
        reports[1](7)
        assertEquals(0,controller.state.value.section)
        reports[2](3)
        assertEquals(3,controller.state.value.section)
    }

    @Test fun `a take that finishes while the list is being read is not shown as not transcribed`()=runTest(dispatcher) {
        val record=take().recording!!
        var live=setOf(record.id)
        val source=object:NotesIndexSource {
            override suspend fun notes():List<TranscriptEntry> {live=emptySet();return emptyList()}
            override fun recordingIds()=listOf(record.id)
            override fun stamp(id:String)=1L
            override fun read(id:String)=record
            override fun repair(id:String):VoiceRecording? =null
            override fun meetings():Map<String,MeetingRecord> =emptyMap()
            override fun liveIds()=live
            override val changes=kotlinx.coroutines.flow.emptyFlow<Long>()
            override val recording=MutableStateFlow(false)
        }
        val holder=NotesIndexHolder(backgroundScope,source,io=dispatcher)
        holder.refresh()
        assertTrue(holder.rows.value!!.isEmpty())
    }

    @Test fun `Save as note works after the audio was deleted from Notes, and claims none`()=runTest(dispatcher) {
        val mic=Mic();val audio=take()
        val controller=controller(mic,StudioSpeechProcessor {_,_->StudioText("kept words")})
        gate.writeFails=true
        controller.start();mic.done(audio);settle(controller);afterwards(controller)
        assertNull(controller.state.value.entryId)
        gate.writeFails=false;store.delete(audio.recording!!.id)
        controller.saveResult();until("not saved") {!controller.state.value.saving}
        assertNotNull(controller.state.value.entryId)
        assertNull(history.entries().single().recordingId)
    }

    private fun failedLookup(breakIt:()->Unit)=runTest(dispatcher) {
        val mic=Mic()
        val controller=controller(mic,StudioSpeechProcessor {_,_->historyOn(false);StudioText("kept words")})
        controller.start()
        // Audio named like its note, as a meeting's is: the one case where a note that will not open may be its user.
        val id=controller.state.value.sessionId
        mic.done(take(id));settle(controller);afterwards(controller)
        historyOn(true)
        val before=history.changes.value
        // The note must be written while keepSaved has not run. The gate holds the write until the save has suspended, so its continuation is queued on
        // this test's scheduler, which nothing below advances. A write that finishes first runs it inside runCurrent, and the audio is then rightly kept.
        gate.armed=true;controller.saveResult();runCurrent();gate.release.countDown()
        runBlocking {withTimeout(20_000) {history.changes.first {it>before}}}
        breakIt()
        controller.cancel();afterwards(controller)
        assertTrue("its audio is still there",store.exists(id))
        assertEquals("left for the start sweep",VoiceRecording.DISCARDED,store.get(id).status)
    }
    @Test fun `a lookup of the notes that throws deletes no audio`()=failedLookup {notesWillNotOpen=true;notes.close()}
    @Test fun `a note that cannot be opened deletes no audio`()=failedLookup {gate.readFails=true}

    private fun notesDatabase():TranscriptDatabase {
        val broken=object:android.content.ContextWrapper(c) {
            override fun getDatabasePath(name:String):File {if(notesWillNotOpen)throw java.io.IOException("will not open");return super.getDatabasePath(name)}
        }
        return TranscriptDatabase(broken,"nlt-${UUID.randomUUID()}.db").also {notes=it}
    }

    private fun polishing(mic:Mic,cleaner:DictationCleaner):StudioController {
        val profile=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        c.saveConnection(profile,"");PolishFlows.choose(c,true,profile.id,profile.model)
        val polished=route.copy(automaticCleanup=CleanupRouting.capture(c))
        return controller(mic,StudioSpeechProcessor {_,_->StudioText("um hello world")},{polished},cleaner)
    }
}
