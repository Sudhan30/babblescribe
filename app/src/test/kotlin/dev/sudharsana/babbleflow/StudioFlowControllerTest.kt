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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StudioFlowControllerTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())}
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"flow-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        store=VoiceRecordingStore(File(c.cacheDir,"flow-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun take(parts:Int,into:VoiceRecordingStore=store):CapturedAudio {
        val id=UUID.randomUUID().toString();into.create(id,16000)
        repeat(parts) {into.append(id,TestPcm.speechMs(30_000))}
        return CapturedAudio(recording=into.get(id).copy(status="saved"),store=into)
    }
    /**
     * Notes every manifest write that marks a recording complete (the bookkeeping after READY) and whether it ran on the main thread; fails it when asked.
     * Failing on the plaintext keeps the text parts and every earlier manifest write working, so only the write after the last part breaks.
     */
    private class ProbeCipher(private val inner:HistoryCipher,private val failComplete:Boolean):HistoryCipher {
        val completeAttempts=java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        /** The name of the thread of each such write. */
        val completeThreads=java.util.concurrent.CopyOnWriteArrayList<String>()
        /** While set, every manifest write that sets "transcribing" or "saved" fails (a disk that fills up under a newer pass). */
        @Volatile var failStatusWrites=false
        override fun encrypt(bytes:ByteArray,aad:ByteArray):ByteArray {
            if(String(aad).endsWith(":manifest") && String(bytes).contains("\"status\":\"complete\"")) {
                completeAttempts+=(android.os.Looper.getMainLooper().thread===Thread.currentThread())
                completeThreads+=Thread.currentThread().name
                if(failComplete)throw java.io.IOException("disk full")
            }
            if(failStatusWrites && String(aad).endsWith(":manifest") && (String(bytes).contains("\"status\":\"transcribing\"") || String(bytes).contains("\"status\":\"saved\"")))
                throw java.io.IOException("disk full")
            return inner.encrypt(bytes,aad)
        }
        override fun decrypt(bytes:ByteArray,aad:ByteArray)=inner.decrypt(bytes,aad)
    }
    private fun probeStore(failComplete:Boolean):Pair<VoiceRecordingStore,ProbeCipher> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val cipher=ProbeCipher(AesHistoryCipher {key},failComplete)
        return VoiceRecordingStore(File(c.cacheDir,"flow-${UUID.randomUUID()}"),cipher) to cipher
    }
    /** Waits for the controller's own pass (the speech engine runs on another thread, like in [untilReady]) to reach [done]. Not used for the bookkeeping. */
    private fun TestScope.until(what:String,done:()->Boolean) {
        repeat(500) {runCurrent();if(done())return;Thread.sleep(10)}
        fail("did not happen: $what")
    }
    private fun nonZeroPcm()=ByteArray(32_000) {1}
    /** A dispatcher that keeps the bookkeeping job until the test runs it, so the test can act between READY and that work. */
    private class Held:CoroutineDispatcher() {
        private val queue=java.util.ArrayDeque<Runnable>()
        val size get()=synchronized(queue) {queue.size}
        override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable) {synchronized(queue) {queue.add(block)}}
        fun runNext() {synchronized(queue) {queue.poll()}?.run()}
        fun runAll() {while(size>0)runNext()}
    }

    private suspend fun settle(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
    }
    private fun route(vararg engines:SpeechEngine)=StudioRoute(false,"m","First",steps=engines.mapIndexed {i,e->
        RouteStep(FlowStep("s$i",addedAt=1),"Step $i","model-$i",e)},run=FlowRun())

    private class UsageProbe:UsageSink {
        val rows=mutableListOf<UsageCall>();val privates=mutableListOf<PrivateUsage>()
        @Synchronized override fun record(call:UsageCall) {rows+=call}
        @Synchronized override fun recordPrivate(usage:PrivateUsage) {privates+=usage}
    }
    /** The engine runs off the test dispatcher, so wait on the real clock until the take is done. */
    private fun TestScope.untilReady(controller:StudioController) {
        repeat(500) {runCurrent();if(controller.state.value.phase==StudioPhase.READY)return;Thread.sleep(10)}
        fail("take did not finish: ${controller.state.value.phase} ${controller.state.value.message}")
    }
    @Test fun recoverRefusesUnderPrivateSessionAndTouchesNothing()=runTest(dispatcher) {
        val probe=UsageProbe();val engine=FakeEngine {SpeechOutcome.Text("part",null)};val r=route(engine)
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c,FlowExecutor(sink=probe)),{r},{true}))
        controller.privateSession(true)
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,store)
        val record=take(1).recording!!;val before=store.get(record.id)
        controller.recover(record);runCurrent();Thread.sleep(100);runCurrent()
        assertEquals(StudioController.PRIVATE_RECOVER_MESSAGE,controller.state.value.message);assertTrue(controller.state.value.message.length<90)
        assertEquals(StudioPhase.IDLE,controller.state.value.phase);assertTrue("Private session stays on",controller.state.value.privateSession)
        assertEquals(0,engine.calls);assertTrue(probe.rows.isEmpty()&&probe.privates.isEmpty());assertEquals(0,history.entries().size)
        assertEquals("the recording is untouched",before,store.get(record.id))
        controller.close()
    }
    @Test fun recoverWithPrivateSessionOffSavesTheNoteAndWritesANormalUsageRow()=runTest(dispatcher) {
        val probe=UsageProbe();val engine=FakeEngine {SpeechOutcome.Text("part",null)};val r=route(engine)
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c,FlowExecutor(sink=probe)),{r},{true}))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,store)
        controller.recover(take(1).recording!!);untilReady(controller)
        assertNotNull(controller.state.value.entryId);assertEquals(1,history.entries().size)
        assertEquals(1,probe.rows.size);assertTrue(probe.privates.isEmpty());assertFalse(controller.state.value.privateSession)
        controller.close()
    }
    @Test fun privateSessionStaysOnAfterRecover()=runTest(dispatcher) {
        val r=route(FakeEngine {SpeechOutcome.Text("part",null)})
        val controller=main.own(StudioController(c,history,{Mic()},RoutedSpeech(c),{r},{true}))
        controller.privateSession(true)
        controller.recover(take(1).recording!!);runCurrent()
        assertTrue(controller.state.value.privateSession)
        controller.close()
    }
    @Test fun retryNeverCallsAnEngineForACachedChunk()=runTest(dispatcher) {
        val mic=Mic();var failChunkThree=true
        val engine=FakeEngine { if(it==2 && failChunkThree)failed(FailureKind.SERVER_ERROR,note="Transcription server returned HTTP 503") else SpeechOutcome.Text("part $it",null) }
        val r=route(engine)
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true}))
        controller.start();mic.done(take(3));runCurrent();settle(controller)
        assertEquals(StudioPhase.ERROR,controller.state.value.phase);assertTrue(controller.state.value.retry)
        assertEquals(Problems.speech(FailureKind.SERVER_ERROR),controller.state.value.message);assertEquals(3,engine.calls)
        failChunkThree=false;controller.retry();runCurrent();settle(controller)
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertEquals(4,engine.calls)
        controller.close()
    }
    @Test fun changedFlowFingerprintBlocksRetry()=runTest(dispatcher) {
        val mic=Mic();var current=route(FakeEngine {failed(FailureKind.SERVER_ERROR)}).copy(fingerprint="one")
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{current},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertTrue(controller.state.value.retry)
        current=current.copy(fingerprint="two");controller.retry();runCurrent()
        assertFalse(controller.state.value.retry);assertTrue(controller.state.value.message.contains("changed"));controller.close()
    }
    @Test fun historyEntryCarriesTheTraceAndTheProducingStep()=runTest(dispatcher) {
        val mic=Mic();val down=FakeEngine {failed(FailureKind.OFFLINE,note="down")};val up=FakeEngine()
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{route(down,up)},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        val entry=history.entries().single()
        assertEquals("Step 1",entry.provider);assertEquals("model-1",entry.model)
        assertEquals(listOf("failed","ok"),entry.speechSteps.map {it.outcome});assertEquals("OFFLINE",entry.speechSteps[0].failure)
        controller.close()
    }
    @Test fun privateTakeKeepsNoTraceAndNoHistory()=runTest(dispatcher) {
        val mic=Mic();val r=route(FakeEngine())
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true}))
        controller.privateSession(true);controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertTrue(history.entries().isEmpty());assertTrue(r.run!!.trace().isEmpty());controller.close()
    }
    @Test fun allFailedSurfacesTheNoteAndKeepsRetry()=runTest(dispatcher) {
        val mic=Mic()
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{route(FakeEngine {failed(FailureKind.OFFLINE,note="Unable to resolve host")},FakeEngine {failed(FailureKind.KEY_REJECTED,note="Server rejected the pairing token")})},{true}))
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();settle(controller)
        assertEquals(Problems.speech(FailureKind.KEY_REJECTED,"Step 1: Server rejected the pairing token"),controller.state.value.message);assertEquals(FailureKind.KEY_REJECTED,controller.state.value.failure?.kind);assertTrue(controller.state.value.retry);controller.close()
    }

    @Test fun aFailedWriteAfterReadyLeavesTheFinishedTakeFinished()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=true);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer)}
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        held.runAll();runCurrent()
        assertEquals("the manifest write was tried and failed",1,cipher.completeAttempts.size)
        val state=controller.state.value
        assertEquals(StudioPhase.READY,state.phase);assertNotNull(state.entryId);assertTrue(state.text!!.text.contains("hello there"))
        assertEquals("the saved note keeps the text",state.text!!.text,history.entries().single().text)
        assertNotEquals(RecordingMessages.TRANSCRIPTION_FAILED_KEPT,local.get(captured.recording!!.id).message)
        assertTrue("the audio in memory is wiped although the write failed",buffer.all {it==0.toByte()})
        controller.close()
    }
    @Test fun noStoreWriteAfterReadyRunsOnTheMainThread()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=false);val mic=Mic()
        // The bookkeeping gets a thread of the test's own. It runs jobs in order, so a task queued behind the job returns only once the job has ended: no polling.
        val worker=java.util.concurrent.Executors.newSingleThreadExecutor {task->Thread(task,"bookkeeping-test")}
        try {
            val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
            val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=worker.asCoroutineDispatcher()))
            val captured=take(1,local)
            controller.start();mic.done(captured);untilReady(controller)
            worker.submit {}.get()
            assertEquals("complete write ran once, off the main thread",listOf(false),cipher.completeAttempts.toList())
            // The coroutine debug agent appends " @coroutine#n" to the thread name while a coroutine runs.
            assertEquals("on the thread the test gave the bookkeeping",listOf("bookkeeping-test"),cipher.completeThreads.map {it.substringBefore(" @coroutine")})
            assertEquals("complete",local.get(captured.recording!!.id).status)
            controller.close()
        } finally {worker.shutdownNow()}
    }
    @Test fun aPrivateTakesAudioIsDeletedOffMainAfterReady()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer,temporary=true)}
        val folder=File(local.root,captured.recording!!.id)
        fun audioParts()=folder.listFiles().orEmpty().filter {it.name.startsWith("audio-")}
        controller.privateSession(true);controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        // READY is shown and the delete has not run: it did not happen inline on the main thread.
        assertEquals(StudioPhase.READY,controller.state.value.phase)
        assertTrue("the audio is still there before the held job runs",audioParts().isNotEmpty())
        held.runAll()
        assertTrue("the audio is gone after the job ran",audioParts().isEmpty())
        assertTrue(buffer.all {it==0.toByte()});assertEquals(StudioPhase.READY,controller.state.value.phase)
        controller.close()
    }
    @Test fun aFailedDiscardOfPrivateAudioStillEndsReadyAndIsCleanedUpLater()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        val buffer=nonZeroPcm();val captured=take(1,local).let {it.copy(pcm=buffer,temporary=true)}
        val folder=File(local.root,captured.recording!!.id)
        // A non empty folder named like an audio part cannot be deleted with File.delete, so discardAudio throws.
        val stuck=File(folder,"audio-99").apply {mkdirs();File(this,"x").writeText("x")}
        controller.privateSession(true);controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        held.runAll();runCurrent()
        assertTrue("the audio in memory is wiped",buffer.all {it==0.toByte()})
        assertEquals(StudioPhase.READY,controller.state.value.phase);assertTrue(controller.state.value.text!!.text.contains("hello there"))
        assertTrue("the failed discard left the folder behind for now",stuck.exists())
        // The cleanup path: closing the take disposes it, which deletes the whole throwaway recording.
        controller.cancel()
        assertFalse("cancel deletes the whole private recording",folder.exists());assertFalse(local.exists(captured.recording!!.id))
        controller.close()
    }
    @Test fun aCancelBetweenReadyAndTheBookkeepingStillMarksTheTakeComplete()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        val captured=take(1,local)
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        assertEquals("transcribing",local.get(captured.recording!!.id).status)
        controller.cancel();held.runAll()
        assertEquals("a finished take is not left transcribing (Notes would show it stopped)","complete",local.get(captured.recording!!.id).status)
        controller.close()
    }
    @Test fun aNotesRefreshThatCalledTheFinishedTakeStoppedIsHealedByTheBookkeeping()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        val captured=take(1,local);val id=captured.recording!!.id
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        // The Notes list reconciles the take before the job runs: it was still "transcribing" and no live session held it, so it is shown as stopped.
        local.modify(id) {it.copy(status="interrupted",message=RecordingMessages.TRANSCRIPTION_STOPPED)}
        held.runAll()
        val healed=local.get(id)
        assertEquals("complete",healed.status);assertEquals("the stale 'stopped' sentence is gone",NO_MESSAGE,healed.message)
        controller.close()
    }
    @Test fun anOlderPassCannotMarkCompleteOverANewerPass()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,local)
        val captured=take(1,local);val record=captured.recording!!
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        // A second pass over the same recording (a recover) ends before the first pass's bookkeeping runs.
        controller.recover(local.get(record.id));until("the second bookkeeping is queued") {held.size==2}
        held.runNext()
        assertEquals("the older pass leaves the newer pass's status alone","transcribing",local.get(record.id).status)
        held.runNext()
        assertEquals("complete",local.get(record.id).status)
        controller.close()
    }
    @Test fun aRerunThatCouldNotKeepTheEarlierVersionGivesTheRecordingBackToTheOlderPass()=runTest(dispatcher) {
        val (local,_)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},overrideRoute={r},bookkeeping=held))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,local)
        val captured=take(1,local);val record=captured.recording!!
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        val noteId=history.entries().single().id
        assertEquals("transcribing",local.get(record.id).status)
        // Transcribe again, while the first pass's bookkeeping is still queued. History is off now, so keeping the earlier version fails and nothing is touched.
        c.appPrefs().edit().putBoolean("save_history",false).commit()
        controller.recover(local.get(record.id),RouteOverride(null),noteId)
        until("the rerun was refused") {controller.state.value.message==StudioController.RERUN_KEEP_MESSAGE}
        assertEquals("the refused pass wrote nothing",1,held.size)
        assertEquals("transcribing",local.get(record.id).status)
        held.runAll()
        assertEquals("the older pass still owns the recording, so the saved note is not shown as interrupted","complete",local.get(record.id).status)
        controller.close()
    }
    @Test fun aNewerPassWhoseStatusWritesFailDoesNotTakeTheRecordingFromTheOlderPass()=runTest(dispatcher) {
        val (local,cipher)=probeStore(failComplete=false);val mic=Mic();val held=Held()
        val r=route(FakeEngine {SpeechOutcome.Text("hello there",null)})
        val controller=main.own(StudioController(c,history,{mic},RoutedSpeech(c),{r},{true},bookkeeping=held))
        VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}.set(null,local)
        val captured=take(1,local);val record=captured.recording!!
        controller.start();mic.done(captured);untilReady(controller)
        assertEquals("the bookkeeping job is queued and has not run",1,held.size)
        // A recover starts while that job is queued, and neither of its status writes ("transcribing", then "saved") reaches the disk.
        cipher.failStatusWrites=true
        controller.recover(local.get(record.id));until("the recover failed") {controller.state.value.phase==StudioPhase.ERROR}
        cipher.failStatusWrites=false
        assertEquals("the recover wrote nothing",1,held.size)
        held.runAll()
        assertEquals("a pass that wrote no status leaves the recording to the older pass","complete",local.get(record.id).status)
        controller.close()
    }
}
