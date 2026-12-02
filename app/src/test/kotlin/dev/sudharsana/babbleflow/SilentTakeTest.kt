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

/** A take with no speech never reaches a speech engine, and tag only engine output counts as empty. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SilentTakeTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    private val storeField get()=VoiceRecordingStore::class.java.getDeclaredField("instance").apply {isAccessible=true}
    private val controllers=mutableListOf<StudioController>()
    /** Loud enough to pass the absolute silence check (peak 64), quiet enough to be room noise. */
    private fun roomNoise()=TestPcm.noise(2000,-50.0)
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"silent-${UUID.randomUUID()}.db"),cipher))
        store=VoiceRecordingStore(File(app.cacheDir,"silent-${UUID.randomUUID()}"),cipher);storeField.set(null,store)
    }
    @After fun cleanup() {controllers.forEach {it.close()};storeField.set(null,null);store.root.deleteRecursively()}
    private fun waitUntil(what:String,test:()->Boolean) {
        val deadline=System.nanoTime()+WAIT_MILLIS*1_000_000L
        while(System.nanoTime()<deadline) {if(test())return;Thread.sleep(5)}
        fail(what)
    }
    private fun saved(pcm:ByteArray):VoiceRecording {
        val id=UUID.randomUUID().toString();store.create(id,16000);store.append(id,pcm)
        store.update(store.get(id).copy(status="complete"));return store.get(id)
    }
    private fun controller(speech:StudioSpeechProcessor)=main.own(StudioController(app,repo,{error("no mic")},speech,{route},{true},overrideRoute={route})).also {controllers+=it}
    private fun TestScope.finish(c:StudioController) {
        waitUntil("take finished") {runCurrent();c.state.value.phase!=StudioPhase.PROCESSING}
    }

    @Test fun `a saved take of room noise makes no engine call and says nothing was sent`()=runTest(dispatcher) {
        var calls=0
        val c=controller(StudioSpeechProcessor {_,_->calls++;StudioText("x")})
        c.recover(saved(roomNoise()));runCurrent();finish(c)
        assertEquals(0,calls);assertEquals(StudioPhase.ERROR,c.state.value.phase)
        assertTrue(c.state.value.message,c.state.value.message.startsWith("Nothing to transcribe: no speech was heard, so nothing was sent."))
        assertTrue(c.state.value.message.contains("Transcribe again"))
    }
    @Test fun `Transcribe again on the same take does call the engine`()=runTest(dispatcher) {
        var calls=0
        val c=controller(StudioSpeechProcessor {_,_->calls++;StudioText("Heard it")})
        val record=saved(roomNoise())
        c.recover(record,RouteOverride(null,PolishChoice.Off));runCurrent();finish(c)
        assertTrue(calls>=1);assertEquals(StudioPhase.READY,c.state.value.phase)
    }
    @Test fun `a live take that is not kept says nothing was sent without mentioning Library`()=runTest(dispatcher) {
        class Mic:StudioAudioSource {
            lateinit var done:(CapturedAudio)->Unit
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {};override fun cancel() {}
        }
        val mic=Mic();var calls=0
        val c=main.own(StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->calls++;StudioText("x")},{route},{true})).also {controllers+=it}
        c.start();mic.done(CapturedAudio(roomNoise()));runCurrent();finish(c)
        assertEquals(0,calls)
        assertEquals("Nothing to transcribe: no speech was heard, so nothing was sent.",c.state.value.message)
    }
    @Test fun `an engine that returns only a music tag ends as no speech recognized`()=runTest(dispatcher) {
        var calls=0
        val c=controller(StudioSpeechProcessor {_,_->calls++;StudioText("[Music]")})
        c.recover(saved(TestPcm.speech30s()));runCurrent();finish(c)
        assertTrue(calls>=1);assertEquals(StudioPhase.ERROR,c.state.value.phase)
        assertTrue(c.state.value.message,c.state.value.message.startsWith("No speech was recognized."))
        assertFalse(c.state.value.message.startsWith("Nothing to transcribe"))
    }
}
