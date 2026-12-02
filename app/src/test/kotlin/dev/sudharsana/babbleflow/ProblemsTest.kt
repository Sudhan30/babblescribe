package dev.sudharsana.babbleflow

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
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator

/** BW-005: the six fixable problems each say what happened and what to do, in plain words. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ProblemsTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var repo:TranscriptRepository
    private val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
    private val audio get()=CapturedAudio(TestPcm.speech1s())
    private val controllers=mutableListOf<StudioController>()
    @Before fun setup() {
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"problems-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @After fun cleanup() {controllers.forEach {it.close()}}
    private class Mic(val onStart:(((String)->Unit)->Unit)?=null):StudioAudioSource {
        var done:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete;onStart?.invoke(onError)}
        override fun stop() {}
        override fun cancel() {}
    }
    private fun controller(mic:StudioAudioSource,speech:StudioSpeechProcessor=StudioSpeechProcessor {_,_->StudioText("x")},routeProvider:()->StudioRoute={route}) =
        main.own(StudioController(app,repo,{mic},speech,routeProvider,{true})).also {controllers+=it}
    private fun noDashes(vararg texts:String) {for(t in texts)assertFalse(t,t.contains('-') || t.contains('–') || t.contains('—'))}

    @Test fun `every message says what happened and what to do without dashes or addresses`() {
        val all=listOf(Problems.MODEL_MISSING,Problems.MODEL_NOT_CHOSEN,Problems.LOW_STORAGE_START,Problems.LOW_STORAGE_DURING,Problems.LOW_STORAGE_SAVE,
            Problems.speech(FailureKind.OFFLINE,"Unable to resolve host speech.example"),Problems.speech(FailureKind.KEY_REJECTED,"Server rejected the pairing token"),
            Problems.speech(FailureKind.QUOTA_EXHAUSTED,"Transcription server returned HTTP 402"))
        for(t in all) assertTrue(t,t.length<=90)
        for(t in all) {assertFalse(t,t.contains('-') || t.contains('\u2013') || t.contains('\u2014'));assertFalse(t,t.contains("speech.example") || t.contains("http",true))}
    }

    @Test fun `offline, rejected key and used up allowance get their own words and never echo the raw error`() {
        val offline=Problems.speech(FailureKind.OFFLINE,"Unable to resolve host \"speech.example\": No address associated with hostname")
        assertTrue(offline.contains("Check your connection"));assertFalse(offline.contains("speech.example"))
        val key=Problems.speech(FailureKind.KEY_REJECTED,"Server rejected the pairing token")
        assertTrue(key.contains("key") && key.contains("Connections") && key.length<=90)
        val quota=Problems.speech(FailureKind.QUOTA_EXHAUSTED,"Transcription server returned HTTP 402")
        assertTrue(quota.contains("allowance") && quota.contains("switch connection"));assertFalse(quota.contains("402"))
        assertTrue(Problems.speech(FailureKind.RATE_LIMITED,"GPU busy").contains("busy"))
        assertEquals("Transcription failed. Retry or record again.",Problems.speech(null,null))
    }

    @Test fun `no provider text reaches the screen for any failure kind`() {
        val hostile="unexpected end of stream on https://gpu-box.tail1234.ts.net/v1/audio host=speech.internal.example key=sk-live-AbC123xyz Bearer abc.def"
        val forbidden=listOf("http","ts.net","gpu-box","internal","example","sk-","Bearer","key=","abc.def","unexpected end")
        for(kind in FailureKind.values().toList()+listOf(null)) {
            val shown=Problems.speech(kind,null)
            assertTrue("$kind",shown.length<=90);for(f in forbidden)assertFalse("$kind leaked $f",shown.contains(f,ignoreCase=true))
        }
        // The note is not even a parameter any more; only the app's own sentence can replace the generic text for an unknown failure.
        assertEquals("Saved audio is in Recordings.",Problems.speech(null,"Saved audio is in Recordings."))
        assertEquals(Problems.speech(FailureKind.OFFLINE,null),Problems.speech(FailureKind.OFFLINE,"anything"))
        assertTrue(UserFacing("x") is IllegalStateException)
    }

    @Test fun `any exception shown in the Recorder is fixed text, never its own message`()=runTest(dispatcher) {
        val hostile="failed to connect to https://gpu-box.tail1234.ts.net:8443/x with sk-live-AbC123xyz"
        val throwables=listOf(java.io.IOException(hostile),IllegalStateException(hostile),SpeechFailed(FailureKind.DEADLINE_OR_BAD_RESPONSE,Delivery.MAYBE_PROCESSED,hostile),SpeechFailed(FailureKind.SERVER_ERROR,Delivery.MAYBE_PROCESSED,hostile),SpeechFailed(FailureKind.BAD_REQUEST,Delivery.NOT_SENT,hostile))
        for(t in throwables) {
            val mic=Mic();val c=controller(mic,StudioSpeechProcessor {_,_->throw t});c.start();mic.done!!(audio);runCurrent()
            while(c.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
            val m=c.state.value.message;assertEquals(StudioPhase.ERROR,c.state.value.phase)
            for(f in listOf("http","ts.net","gpu-box","sk-live","8443"))assertFalse("$t leaked $f in $m",m.contains(f,ignoreCase=true))
        }
    }

    @Test fun `low storage wording is honest about what was kept`() {
        assertEquals(Problems.LOW_STORAGE_EMPTY,Problems.lowStorageDuring(0,true));assertFalse(Problems.LOW_STORAGE_EMPTY.contains("kept"))
        assertEquals(Problems.LOW_STORAGE_DURING,Problems.lowStorageDuring(48_000,true));assertTrue(Problems.LOW_STORAGE_DURING.contains("kept"))
        val privateText=Problems.lowStorageDuring(48_000,false);assertEquals(Problems.LOW_STORAGE_DURING_PRIVATE,privateText)
        assertFalse(privateText.contains("Library"));assertTrue(privateText.contains("not kept"))
        assertEquals(Problems.LOW_STORAGE_SAVE,Problems.lowStorageSave(true));assertEquals(Problems.LOW_STORAGE_SAVE_PRIVATE,Problems.lowStorageSave(false))
        assertFalse(Problems.LOW_STORAGE_SAVE_PRIVATE.contains("Library"))
        for(m in listOf(Problems.LOW_STORAGE_EMPTY,Problems.LOW_STORAGE_DURING_PRIVATE,Problems.LOW_STORAGE_SAVE_PRIVATE)) {assertTrue(m.length<=90);assertTrue(Problems.isLowStorageMessage(m));assertFalse(m.contains('-'))}
    }

    @Test fun `a failed private take deletes its cache folder and a saved library is never touched`() {
        val priv=File(app.cacheDir,"private-voice-${UUID.randomUUID()}").apply {mkdirs();File(this,"x").writeText("audio")}
        Problems.discardPrivateCache(priv,saved=false);assertFalse(priv.exists())
        val library=File(app.cacheDir,"voice-library-${UUID.randomUUID()}").apply {mkdirs();File(this,"x").writeText("audio")}
        Problems.discardPrivateCache(library,saved=false);assertTrue("wrong folder name is left alone",library.exists())
        val keepSaved=File(app.cacheDir,"private-voice-${UUID.randomUUID()}").apply {mkdirs()}
        Problems.discardPrivateCache(keepSaved,saved=true);assertTrue(keepSaved.exists())
        library.deleteRecursively();keepSaved.deleteRecursively()
    }

    @Test fun `a failed take shows the plain message in the Recorder`()=runTest(dispatcher) {
        for((kind,expected) in listOf(FailureKind.OFFLINE to "Check your connection",FailureKind.KEY_REJECTED to "not accepted",FailureKind.QUOTA_EXHAUSTED to "allowance")) {
            val mic=Mic();val c=controller(mic,StudioSpeechProcessor {_,_->throw SpeechFailed(kind,Delivery.NOT_SENT,"raw https://secret.example/v1 detail")})
            c.start();mic.done!!(audio);runCurrent()
            while(c.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
            val s=c.state.value
            assertEquals(StudioPhase.ERROR,s.phase);assertTrue(s.message,s.message.contains(expected));assertFalse(s.message.contains("secret.example"))
            assertEquals(kind,s.failure?.kind)
        }
    }

    @Test fun `a missing or deleted on phone model is its own fault with a way forward`() {
        app.appPrefs().edit().putString("model_name","").commit()
        val none=runCatching {SpeechFlows.routeStep(app,FlowStep(PHONE_TARGET,addedAt=0),emptyList())}.exceptionOrNull()
        assertTrue(none is ModelUnavailable);assertEquals(Problems.MODEL_NOT_CHOSEN,none!!.message)
        val model=MODEL_CATALOG.first()
        app.appPrefs().edit().putString("model_name",model.archive).commit()
        ModelDownloader.delete(app,model)
        val gone=runCatching {SpeechFlows.routeStep(app,FlowStep(PHONE_TARGET,addedAt=0),emptyList())}.exceptionOrNull()
        assertTrue(gone is ModelUnavailable);assertEquals(Problems.MODEL_MISSING,gone!!.message)
        // The take stops before any microphone or network work and the surface can route to Models.
        val mic=Mic();val c=controller(mic,routeProvider={throw ModelUnavailable(Problems.MODEL_MISSING)})
        c.start()
        assertEquals(StudioFault.MODEL_MISSING,c.state.value.failure?.fault);assertEquals(Problems.MODEL_MISSING,c.state.value.message);assertNull(mic.done)
        val e=OverlayErrors.classify(c.state.value,ErrorFacts(), overlayTestText)
        assertEquals(ErrorClass.CONFIGURATION,e.kind);assertEquals(Routes.MODELS,e.settingsScreen);assertTrue(e.actions.contains(ErrorAction.SETTINGS));assertFalse(e.actions.contains(ErrorAction.RETRY))
        assertTrue(e.detail.contains("Download"))
    }

    @Test fun `setup errors for a missing model or low storage start a fresh state with nothing from the last take`()=runTest(dispatcher) {
        val mic=Mic();var broken=false;var low=false
        val lowMic=object:StudioAudioSource {
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {if(low)throw LowStorage(Problems.LOW_STORAGE_START) else mic.start(onLevel,onComplete,onError)}
            override fun stop() {}
            override fun cancel() {}
        }
        val c=controller(lowMic,routeProvider={if(broken)throw ModelUnavailable(Problems.MODEL_MISSING) else route})
        c.start();mic.done!!(audio);runCurrent()
        while(c.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertNotNull(c.state.value.text);assertNotNull(c.state.value.entryId)
        broken=true;c.start()
        for(label in listOf("model","storage")) {
            val s=c.state.value
            assertEquals(label,StudioPhase.ERROR,s.phase);assertNull(label,s.text);assertNull(label,s.entryId);assertEquals(label,"",s.sessionId)
            if(label=="model") {assertEquals(StudioFault.MODEL_MISSING,s.failure?.fault);broken=false;low=true;c.cancel();c.start()}
        }
        assertEquals(StudioFault.LOW_STORAGE,c.state.value.failure?.fault)
    }

    @Test fun `low storage before a saved recording stops the start and keeps everything`()=runTest(dispatcher) {
        val failing=object:StudioAudioSource {
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {throw LowStorage(Problems.LOW_STORAGE_START)}
            override fun stop() {}
            override fun cancel() {}
        }
        val c=controller(failing);c.start()
        val s=c.state.value
        assertEquals(StudioPhase.ERROR,s.phase);assertEquals(StudioFault.LOW_STORAGE,s.failure?.fault);assertEquals(Problems.LOW_STORAGE_START,s.message)
        assertTrue(s.message.contains("Nothing was deleted"))
        val e=OverlayErrors.classify(s,ErrorFacts(), overlayTestText)
        assertTrue(e.detail.contains("storage"));assertFalse(e.detail.contains("microphone is busy"));assertFalse(e.actions.contains(ErrorAction.RETRY))
    }

    @Test fun `low storage reported by the capture thread is told apart from a busy microphone`()=runTest(dispatcher) {
        for((message,fault) in listOf(Problems.LOW_STORAGE_DURING to StudioFault.LOW_STORAGE,Problems.LOW_STORAGE_SAVE to StudioFault.LOW_STORAGE,"Microphone is unavailable" to StudioFault.MIC_UNAVAILABLE)) {
            val mic=Mic {onError->onError(message)};val c=controller(mic);c.start();runCurrent()
            assertEquals(message,fault,c.state.value.failure?.fault);assertEquals(message,c.state.value.message)
        }
    }

    @Test fun `free space rules and out of space detection`() {
        assertFalse(Problems.hasRoom(Problems.MIN_FREE_BYTES-1));assertTrue(Problems.hasRoom(Problems.MIN_FREE_BYTES))
        assertTrue(Problems.isOutOfSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(Problems.isOutOfSpace(IllegalStateException("wrapped",IOException("No space left on device"))))
        assertFalse(Problems.isOutOfSpace(IOException("Connection reset")))
        assertTrue(Problems.isLowStorageMessage(Problems.LOW_STORAGE_DURING));assertFalse(Problems.isLowStorageMessage("Microphone interrupted"))
        // A folder that does not exist yet is measured through its nearest parent, so the check never reads zero for a new library folder.
        val missing=File(app.cacheDir,"not-yet/library/${UUID.randomUUID()}")
        assertEquals(Problems.freeBytes(app.cacheDir),Problems.freeBytes(missing))
    }
}
