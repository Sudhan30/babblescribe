package dev.sudharsana.babbleflow

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** A polish result that arrives while the person's own words are unsaved changes the take's text, never theirs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class RecorderDraftLateResultTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val c get()=RuntimeEnvironment.getApplication()
    private lateinit var history:TranscriptRepository
    private lateinit var route:StudioRoute
    private class Mic:StudioAudioSource {
        lateinit var done:(CapturedAudio)->Unit
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
        override fun stop() {}
        override fun cancel() {}
    }
    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"rdl-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        c.saveConnection(p,"");PolishFlows.choose(c,true,p.id,p.model)
        route=StudioRoute(false,"whisper-large-v3","Fixture GPU",automaticCleanup=CleanupRouting.capture(c))
    }
    private suspend fun ready(controller:StudioController) {
        while(controller.state.value.phase==StudioPhase.PROCESSING || controller.state.value.phase==StudioPhase.RECORDING) {delay(10);yield()}
        assertEquals(controller.state.value.message,StudioPhase.READY,controller.state.value.phase)
    }
    private fun controller(mic:Mic,polished:String):StudioController {
        var clean=0
        return main.own(StudioController(c,history,{mic},StudioSpeechProcessor {_,_->StudioText("um hello world")},{route},{true},
            DictationCleaner {doc,_,_,_,_->if(++clean==1)DictationCleanupResult(doc.preview(true),"raw_fallback","Polishing unavailable") else DictationCleanupResult(polished,"cleaned")}))
    }

    @Test fun `a late polish result does not replace typed words`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(mic,"Hello world.")
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();ready(controller)
        controller.setDraft(controller.state.value.sessionId,"words I typed")
        controller.retryCleanup();runCurrent();ready(controller)
        val state=controller.state.value
        assertEquals("Hello world.",state.text?.text);assertEquals("words I typed",state.draft);assertTrue(state.draftDirty)
        assertEquals("the base stays the text the words were typed over",NoteLabels.hash("um hello world"),state.draftBase)
        controller.close()
    }

    @Test fun `a late result that says what was typed leaves no draft`()=runTest(dispatcher) {
        val mic=Mic();val controller=controller(mic,"Hello world.")
        controller.start();mic.done(CapturedAudio(TestPcm.speech1s()));runCurrent();ready(controller)
        controller.setDraft(controller.state.value.sessionId,"Hello world.")
        controller.retryCleanup();runCurrent();ready(controller)
        assertNull(controller.state.value.draft);assertFalse(controller.state.value.draftDirty)
        controller.close()
    }
}
