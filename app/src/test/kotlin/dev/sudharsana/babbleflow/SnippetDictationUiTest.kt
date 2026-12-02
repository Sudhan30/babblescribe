package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-010 BW-006: Studio says a snippet was used and takes the saved note back to the spoken words, keeping the expansion in Versions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SnippetDictationUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private lateinit var history:TranscriptRepository
    private lateinit var studio:StudioViewModel
    private val link=Snippet("a","my meeting link","https://meet.example/abc",1,1)
    class Mic:StudioAudioSource {
        var complete:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {complete=onComplete;onLevel(.65f,1000)}
        override fun stop() {complete!!(CapturedAudio(TestPcm.speech1s()))}
        override fun cancel() {}
    }
    @Before fun setup() {
        val c=compose.activity;c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"sn-ui-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(c,"sn-ui-v-${UUID.randomUUID()}.db"),cipher))
        val profile=ProviderProfile("fixture","My GPU","speech","transcription","https://speech.example/v1","whisper-large-v3",allowNoKey=true)
        c.saveConnection(profile,"");c.activateSpeech(profile)
        val route=StudioRoute(false,profile.model,profile.name,profile.speechConfig())
        studio=StudioViewModel(c,history,{Mic()},StudioSpeechProcessor {_,_->StudioText("here is snippet my meeting link",language="en")},{route},{true},
            snippets={SnippetIndex.build(listOf(link),"snippet")})
    }
    private fun idleUntil(what:String,test:()->Boolean) {
        try {compose.waitUntil(10_000) {shadowOf(android.os.Looper.getMainLooper()).idle();test()}} catch(t:Throwable) {fail("$what; phase ${studio.state.value.phase}: ${studio.state.value.message}")}
    }

    @Test fun `Studio says a snippet was used and Show as spoken saves the spoken words as an edit`() {
        compose.setContent {BabbleFlowApp(compose.activity,startScreen="studio",repository=history,studioController=studio)}
        compose.onNodeWithContentDescription("Start recording").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        idleUntil("ready") {studio.state.value.phase==StudioPhase.READY}
        compose.waitForIdle()
        compose.onNodeWithTag("snippets-used").performScrollTo().assertTextEquals("1 snippet used")
        compose.onNodeWithTag("result-text").assertTextContains("https://meet.example/abc",substring=true)
        val note=runBlocking {history.entries()}.single()
        assertEquals("here is https://meet.example/abc",note.text)
        compose.onNodeWithTag("show-as-spoken").performScrollTo().performClick()
        idleUntil("saved as spoken") {runBlocking {history.entries()}.single().text=="here is snippet my meeting link"}
        compose.onNodeWithTag("show-as-spoken").assertDoesNotExist()
        compose.onNodeWithTag("result-text").assertTextContains("here is snippet my meeting link",substring=true)
        val versions=runBlocking {history.versionsOf(note.id)}
        assertTrue("the expansion stays in Versions",versions.any {it.text=="here is https://meet.example/abc"})
        assertEquals(VersionKind.EDIT,versions.last().kind)
    }
}
