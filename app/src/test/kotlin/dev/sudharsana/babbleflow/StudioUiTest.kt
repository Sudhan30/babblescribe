package dev.sudharsana.babbleflow

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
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
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioUiTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead=FreshNotePageReadMemory()
    private lateinit var history:TranscriptRepository
    private lateinit var studio:StudioViewModel
    private val words="Hello world. வணக்கம் உலகம்."
    class Mic:StudioAudioSource {
        var complete:((CapturedAudio)->Unit)?=null
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {complete=onComplete;onLevel(.65f,1000)}
        override fun stop() {complete!!(CapturedAudio(TestPcm.speech1s()))}
        override fun cancel() {}
    }
    @Before fun setup() {
        val c=compose.activity;c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        history=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"ui-history-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        val profile=ProviderProfile("fixture","My GPU","speech","transcription","https://speech.example/v1","whisper-large-v3",allowNoKey=true)
        c.saveConnection(profile,"");c.activateSpeech(profile)
        val route=StudioRoute(false,profile.model,profile.name,profile.speechConfig())
        studio=StudioViewModel(c,history,{Mic()},StudioSpeechProcessor {_,_->StudioText(words,language="en")},{route},{true})
    }
    private fun capture(name:String) {compose.runOnIdle {
        val view=WindowInspector.getGlobalWindowViews().lastOrNull {it.isShown&&it.width>0} ?: compose.activity.window.decorView
        val bmp=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888);view.draw(Canvas(bmp))
        val dir=File("../artifacts/screenshots").apply {mkdirs()};File(dir,"$name.png").outputStream().use {bmp.compress(Bitmap.CompressFormat.PNG,100,it)};bmp.recycle()
    }}
    private fun record() {
        compose.startRecordingOnScreen(compose.activity,studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        try {
            compose.waitUntilIdling {shadowOf(android.os.Looper.getMainLooper()).idle();studio.state.value.phase==StudioPhase.READY}
        } catch(failure:Throwable) {error("Recording ended in ${studio.state.value.phase}: ${studio.state.value.message}") }
        compose.waitForIdle()
    }
    @Test fun recordSaveCopyShareAndEditWithoutAccessibility() {
        assertNull(DictationOverlayService.instance)
        compose.setContent {BabbleFlowApp(compose.activity,startScreen="studio",repository=history,studioController=studio)}
        compose.onNodeWithText("Ready to record.").assertIsDisplayed()
        capture("08-studio-idle")
        record()
        compose.onNodeWithText("Copy text").performScrollTo().performClick()
        val clipboard=compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        compose.runOnIdle {
            assertEquals(words,clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        }
        capture("09-transcript")
        compose.onNodeWithText("Share").performScrollTo().performClick()
        val chooser=shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER,chooser.action)
        val send=chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND,send.action);assertEquals(words,send.getStringExtra(Intent.EXTRA_TEXT))
        // The "Copied to clipboard" snackbar can sit over the last rows; wait for it to go.
        compose.waitUntilIdling {compose.onAllNodesWithText("Copied to clipboard").fetchSemanticsNodes().isEmpty()}
        compose.onNodeWithText("Open saved notes").performScrollTo().performClick()
        compose.waitUntilIdling {compose.onAllNodesWithText("Today").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithText("Today").assertIsDisplayed()
        capture("10-history")
        val note=runBlocking {history.entries().single()}
        assertEquals(4,note.words);assertEquals(setOf("en","ta"),note.languages)
        compose.onNodeWithTag("transcript-${note.id}").performScrollTo().performClick()
        compose.onNodeWithTag("transcript-text").performTextReplacement("A corrected and longer note with more words")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling {runBlocking {history.entries().single().text}.startsWith("A corrected")}
        compose.runOnIdle {assertEquals(4,runBlocking {history.entries().single().words})}
        deleteOpenNote()
        compose.waitUntilIdling {runBlocking {history.entries().isEmpty()}}
        compose.runOnIdle {studio.cancel()}
    }
    /**
     * Deletes the open note. The note opens and its recording facts load off the main thread: the Delete note button appears after the open, and the
     * dialog's Delete stays disabled until the facts are in. A tap before either is lost, so each is waited for (seen on a loaded machine).
     */
    private fun deleteOpenNote() {
        // Delete is in the More options menu, and the dialog's Delete is also held off for the double tap timeout.
        compose.waitUntilIdling {compose.onAllNodesWithTag("note-more").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithTag("menu-delete").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("menu-delete").performClick()
        val confirm=hasText("Delete") and hasClickAction() and !hasTestTag("menu-delete")
        compose.waitUntilIdling {compose.onAllNodes(confirm and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
        compose.onNode(confirm).performClick()
    }
    @Test fun deletingANoteFromHistoryAlsoDeletesItsAudio() {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val audio=VoiceRecordingStore.createForTest(File(compose.activity.cacheDir,"ui-audio-${UUID.randomUUID()}"),AesHistoryCipher {key})
        try {
            audio.create("ui-audio",48000);audio.append("ui-audio",ByteArray(9600))
            runBlocking {history.save(TranscriptEntry(id="ui-note",text="words with audio",recordingId="ui-audio"),history.policy())}
            assertTrue(VoiceRecordingStore.get(compose.activity).exists("ui-audio"))
            compose.setContent {BabbleFlowApp(compose.activity,Routes.HISTORY,history,studio)}
            // The note names audio on disk, so the list first draws it as "note:ui-note" and the join then re-keys the row to "take:ui-audio". A tap that
            // lands in between is lost (the row it started on is gone), so tap only once the row stands under its final key.
            compose.awaitTag("swipe-take:ui-audio")
            compose.onNodeWithTag("transcript-ui-note").performScrollTo().performClick()
            deleteOpenNote()
            compose.waitUntilIdling {runBlocking {history.entries().isEmpty()}}
            compose.waitUntilIdling {!VoiceRecordingStore.get(compose.activity).exists("ui-audio")}
            compose.runOnIdle {assertFalse(VoiceRecordingStore.get(compose.activity).exists("ui-audio"));studio.cancel()}
        } finally {VoiceRecordingStore.resetForTest();audio.root.deleteRecursively()}
    }
    @Test fun privateSessionAndMicrophoneOnlyGuidanceStayUsableWithBlockedAccessibility() {
        compose.setContent {BabbleFlowApp(compose.activity,"studio",history,studio)}
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        record()
        compose.onNodeWithText("Private session · this transcript is not saved").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {assertTrue(runBlocking {history.entries().isEmpty()});assertNull(studio.state.value.entryId);studio.cancel()}
    }
    @Test fun closeResultIsHiddenWhileASaveRuns() {
        val unsaved=StudioState(phase=StudioPhase.READY,text=StudioText("Hi"),entryId=null)
        assertTrue(showsCloseResult(unsaved))
        assertFalse(showsCloseResult(unsaved.copy(saving=true)))
        assertFalse(showsCloseResult(unsaved.copy(entryId="n")))
    }
    @Test fun closeResultAsksEvenForAQuickCaptureWhoseCopyFailed() {
        // clipboardFinished(false) and a field that took nothing clear copyPending, so the words may be on screen only.
        val quick=StudioState(phase=StudioPhase.READY,text=StudioText("Hi"),entryId=null,quickCapture=true,copyPending=false)
        assertTrue(closeResultAsks(quick,"Hi"))
        assertFalse(closeResultAsks(quick.copy(entryId="n"),"Hi"))
        assertTrue(closeResultAsks(quick.copy(entryId="n"),"Hi edited"))
    }
    @Test fun closeResultAsksBeforeDroppingUnsavedWordsAndThenFreesTheMicAndKeyboard() {
        compose.setContent {BabbleFlowApp(compose.activity,"studio",history,studio)}
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        record()
        compose.runOnIdle {assertEquals(TakeHold.UNSAVED_TEXT,studio.state.value.heldFor(SURFACE_OVERLAY,true))}
        compose.onNodeWithTag("close-result").performScrollTo().performClick()
        compose.onNodeWithTag("close-result-keep").assertIsDisplayed()
        compose.onNodeWithTag("close-result-keep").performClick()
        compose.runOnIdle {assertEquals(StudioPhase.READY,studio.state.value.phase);assertEquals(words,studio.state.value.text?.text)}
        compose.onNodeWithTag("close-result").performScrollTo().performClick()
        compose.onNodeWithTag("close-result-confirm").performClick()
        compose.waitUntilIdling {studio.state.value.text==null}
        compose.runOnIdle {
            assertNull(studio.state.value.text);assertFalse(studio.state.value.draftDirty)
            for(asker in listOf(SURFACE_OVERLAY,SURFACE_KEYBOARD))assertEquals(TakeHold.NONE,studio.state.value.heldFor(asker,false))
        }
        compose.onAllNodesWithTag("close-result").assertCountEquals(0)
    }
    @Test fun aCloseQuestionAskedForOneTakeNeverActsOnTheNextTake() {
        compose.setContent {BabbleFlowApp(compose.activity,"studio",history,studio)}
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        record()
        val takeA=studio.state.value.sessionId
        compose.onNodeWithTag("close-result").performScrollTo().performClick()
        compose.onNodeWithTag("close-result-confirm").assertIsDisplayed()
        // Another surface (the keyboard or the floating mic) starts a new take while the question is open.
        compose.runOnIdle {studio.cancel();studio.start(copyOnReady=true)}
        compose.waitUntilIdling {studio.state.value.phase==StudioPhase.RECORDING}
        compose.runOnIdle {assertNotEquals(takeA,studio.state.value.sessionId)}
        compose.onAllNodesWithTag("close-result-confirm").assertCountEquals(0)
        compose.runOnIdle {assertEquals("the new take was not cancelled",StudioPhase.RECORDING,studio.state.value.phase)}
        compose.runOnIdle {studio.cancel()}
    }
    @Test fun closingAFailedTakeAsksBeforeDroppingAudioThatStillOffersRetry() {
        val c=compose.activity
        val profile=ProviderProfile("fixture","My GPU","speech","transcription","https://speech.example/v1","whisper-large-v3",allowNoKey=true)
        val failing=StudioViewModel(c,history,{object:StudioAudioSource {
            var complete:((CapturedAudio)->Unit)?=null
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {complete=onComplete;onLevel(.65f,1000)}
            // A private take's recording is temporary: deleted when the take ends.
            override fun stop() {complete!!(CapturedAudio(TestPcm.speech1s(),temporary=true))}
            override fun cancel() {}
        }},StudioSpeechProcessor {_,_->error("GPU busy")},{StudioRoute(false,profile.model,profile.name,profile.speechConfig())},{true})
        compose.setContent {BabbleFlowApp(c,"studio",history,failing)}
        compose.onNodeWithText("Private session").performScrollTo().performClick()
        compose.startRecordingOnScreen(c,failing)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling {shadowOf(android.os.Looper.getMainLooper()).idle();failing.state.value.phase==StudioPhase.ERROR}
        compose.runOnIdle {assertTrue(failing.state.value.retry);assertEquals(TakeHold.TEMPORARY_AUDIO,failing.takeHeldFor(SURFACE_OVERLAY))}
        compose.onNodeWithTag("close-failed").performScrollTo().performClick()
        compose.onNodeWithTag("close-failed-confirm").assertIsDisplayed()
        compose.onNodeWithTag("close-failed-keep").performClick()
        compose.runOnIdle {assertEquals(StudioPhase.ERROR,failing.state.value.phase);assertTrue("Retry survives Keep",failing.state.value.retry)}
        compose.onNodeWithTag("close-failed").performScrollTo().performClick()
        compose.onNodeWithTag("close-failed-confirm").performClick()
        compose.waitUntilIdling {failing.state.value.phase==StudioPhase.IDLE}
    }
    @Test fun closingAFailedTakeWhoseAudioIsKeptNeedsNoQuestion() {
        val c=compose.activity
        val profile=ProviderProfile("fixture","My GPU","speech","transcription","https://speech.example/v1","whisper-large-v3",allowNoKey=true)
        // The recording is not temporary (kept in Notes), so closing loses nothing.
        val failing=StudioViewModel(c,history,{Mic()},StudioSpeechProcessor {_,_->error("GPU busy")},{StudioRoute(false,profile.model,profile.name,profile.speechConfig())},{true})
        compose.setContent {BabbleFlowApp(c,"studio",history,failing)}
        compose.startRecordingOnScreen(c,failing)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling {shadowOf(android.os.Looper.getMainLooper()).idle();failing.state.value.phase==StudioPhase.ERROR}
        compose.runOnIdle {assertEquals(TakeHold.NONE,failing.takeHeldFor(SURFACE_OVERLAY))}
        compose.onNodeWithTag("close-failed").performScrollTo().performClick()
        compose.waitUntilIdling {failing.state.value.phase==StudioPhase.IDLE}
        compose.onAllNodesWithTag("close-failed-confirm").assertCountEquals(0)
    }
    @Test fun centerButtonRecordsWhileHeldAndCopiesOnceOnRelease() {
        compose.setContent {BabbleFlowApp(compose.activity,repository=history,studioController=studio)}
        val clipboard=compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        compose.runOnIdle {clipboard.setPrimaryClip(android.content.ClipData.newPlainText("existing","Keep until success"))}
        compose.onNodeWithTag("quick-record-button").performTouchInput {down(center)}
        compose.runOnIdle {
            assertEquals(StudioPhase.RECORDING,studio.state.value.phase)
            assertEquals("Keep until success",clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        compose.onNodeWithText("Slide up to lock · slide left to cancel · release to transcribe").assertIsDisplayed()
        capture("11-hold-to-record")
        compose.onNodeWithTag("quick-record-button").performTouchInput {advanceEventTime(1000);up()}
        compose.waitUntilIdling {shadowOf(android.os.Looper.getMainLooper()).idle();studio.state.value.message.startsWith("Copied to clipboard")}
        compose.runOnIdle {
            assertEquals(words,clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertEquals(1,runBlocking {history.entries().size})
            assertNull(studio.consumeClipboardText())
        }
        capture("12-release-copied")
        compose.onNodeWithText("Notes",useUnmergedTree=true).performClick()
        compose.onNodeWithTag("quick-record-button").assertIsDisplayed()
        compose.runOnIdle {studio.cancel()}
    }
    @Test fun slideUpLocksAndReleaseKeepsRecordingUntilExplicitStop() {
        compose.setContent {BabbleFlowApp(compose.activity,repository=history,studioController=studio)}
        compose.onNodeWithTag("quick-record-button").performTouchInput {
            down(center);moveTo(center.copy(y=center.y-200));up()
        }
        compose.runOnIdle {assertEquals(StudioPhase.RECORDING,studio.state.value.phase);assertTrue(studio.state.value.locked)}
        compose.onNodeWithText("Recording locked · tap Stop to finish").assertIsDisplayed()
        capture("13-recording-locked")
        compose.onNodeWithTag("quick-record-button").performTouchInput {click()}
        compose.waitUntilIdling {shadowOf(android.os.Looper.getMainLooper()).idle();studio.state.value.phase==StudioPhase.READY}
        compose.runOnIdle {assertEquals(1,runBlocking {history.entries().size});studio.cancel()}
    }
    @Test fun aHoldTheSystemTakesAwayKeepsTheTakeAndNeverDiscardsIt() {
        compose.setContent {BabbleFlowApp(compose.activity,repository=history,studioController=studio)}
        val clipboard=compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        compose.runOnIdle {clipboard.setPrimaryClip(android.content.ClipData.newPlainText("existing","Keep me"))}
        compose.onNodeWithTag("quick-record-button").performTouchInput {down(center)}
        compose.runOnIdle {assertEquals(StudioPhase.RECORDING,studio.state.value.phase)}
        compose.onNodeWithTag("quick-record-button").performTouchInput {cancel()}
        compose.runOnIdle {
            // The audio is stopped and kept, not discarded: the take goes on to transcribe like any other.
            assertNotEquals(StudioPhase.IDLE,studio.state.value.phase)
            assertNotEquals(StudioPhase.ERROR,studio.state.value.phase)
        }
    }

    // ---- language toggle (design language-toggle, P2) ----------------------------------------------------------------------------
    /** Runs [block] with the feature flag and the native seam on, and puts them back. The pair itself is set inside the block. */
    private fun withPair(block:()->Unit) {
        val c=compose.activity;val oldFlag=BilingualFlags.feature;val oldNative=SpeechFlows.nativeAvailable
        BilingualFlags.feature=true;SpeechFlows.nativeAvailable={true};LanguagePair.install(c)
        try {block()} finally {BilingualFlags.feature=oldFlag;SpeechFlows.nativeAvailable=oldNative;PhoneOnly.set(c,false);LanguagePair.refresh()}
    }
    private fun toggleShown()=compose.onAllNodesWithTag("language-toggle").fetchSemanticsNodes().isNotEmpty()
    private fun showStudio() {val c=compose.activity;compose.setContent {StudioScreen(c,c.appPrefs(),history,studio,true,{},{})}}
    @Test fun theLanguageToggleShowsWhileIdleOnlyWhenThePairIsOn()=withPair {
        val c=compose.activity
        showStudio();compose.waitForIdle()
        assertFalse("no toggle without a pair",toggleShown())
        compose.runOnIdle {assertTrue(LanguagePair.setPair(c,"en","ta"))}
        compose.waitUntilIdling {toggleShown()}
        compose.onNodeWithTag("lang-toggle-en").assertExists();compose.onNodeWithTag("lang-toggle-ta").assertExists()
        compose.runOnIdle {LanguagePair.setOn(c,false)}
        compose.waitUntilIdling {!toggleShown()}
    }
    @Test fun theFirstFlipNoticeAppearsOncePerRecordingAndTheResultNamesTheLanguage()=withPair {
        val c=compose.activity
        showStudio();compose.runOnIdle {LanguagePair.setPair(c,"en","ta")}
        compose.waitUntilIdling {toggleShown()}
        compose.startRecordingOnScreen(compose.activity,studio)
        compose.waitUntilIdling {studio.state.value.phase==StudioPhase.RECORDING}
        assertEquals(0,compose.onAllNodesWithTag("lang-flip-notice").fetchSemanticsNodes().size)
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithTag("lang-flip-notice").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("lang-flip-notice").assertTextEquals("The whole recording will be read as ${TranscriptionLanguages.displayName("ta")}, including what you already said.")
        compose.onNodeWithTag("lang-toggle-en").performClick();compose.onNodeWithTag("lang-toggle-ta").performClick();compose.waitForIdle()
        assertEquals("still one line, not one per flip",1,compose.onAllNodesWithTag("lang-flip-notice").fetchSemanticsNodes().size)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        try {compose.waitUntilIdling {studio.state.value.phase==StudioPhase.READY}} catch(failure:Throwable) {error("Recording ended in ${studio.state.value.phase}: ${studio.state.value.message}")}
        compose.waitForIdle()
        compose.onNodeWithTag("lang-result").assertTextEquals("Recording language: ${TranscriptionLanguages.displayName("ta")}")
        assertEquals("no notice on the finished recording",0,compose.onAllNodesWithTag("lang-flip-notice").fetchSemanticsNodes().size)
        compose.runOnIdle {studio.cancel()}
    }
    @Test fun theBadgeFollowsTheShownLanguage()=withPair {
        val c=compose.activity
        ModelFixtures.install(c,ModelFixtures.PARAKEET_110M);c.appPrefs().edit().putString("model_name",ModelFixtures.PARAKEET_110M).commit()
        val connection=c.saveConnection(ProviderProfile("cloud-badge","Cloud","speech","transcription","https://api.example-badge.com/v1","whisper-1",allowNoKey=true))
        SpeechFlows.save(c,SpeechFlow(2,listOf(FlowStep(connection.id,languages=setOf("ta"),addedAt=5,id="c",model="whisper-1"),FlowStep(PHONE_TARGET,addedAt=0,id="p"))))
        showStudio();compose.runOnIdle {LanguagePair.setPair(c,"en","ta")}
        compose.waitUntilIdling {toggleShown()}
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: On phone").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: Cloud").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("lang-toggle-en").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: On phone").fetchSemanticsNodes().isNotEmpty()}
        ModelFixtures.clear(c)
    }
    /** The reviewer's steps: a phone step limited to one language, a cloud step behind it, the toggle flipped. The line names the step the badge describes. */
    @Test fun theStatusLineFollowsTheShownLanguageAsTheBadgeDoes()=withPair {
        val c=compose.activity
        ModelFixtures.install(c,ModelFixtures.INDIC_TA);c.appPrefs().edit().putString("model_name",ModelFixtures.INDIC_TA).commit()
        val connection=c.saveConnection(ProviderProfile("cloud-line","Fixture cloud","speech","transcription","https://api.example-line.com/v1","whisper-1",allowNoKey=true))
        SpeechFlows.save(c,SpeechFlow(2,listOf(FlowStep(PHONE_TARGET,languages=setOf("ta"),addedAt=0,id="p"),FlowStep(connection.id,addedAt=5,id="c",model="whisper-1"))))
        fun lineName(language:String)=SpeechFlows.choice(c,language).runsName.substringBefore(" (")
        fun lineShows(name:String)=compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
        val phoneName=lineName("ta");val cloudName=lineName("en")
        assertTrue("a name for the phone step",phoneName.isNotBlank());assertTrue("a name for the cloud step",cloudName.isNotBlank());assertNotEquals(phoneName,cloudName)
        // The language used last is Tamil, so the toggle opens on it and the line and the badge start on the phone step.
        c.appPrefs().edit().putString(LanguagePair.LAST_KEY,"ta").commit()
        showStudio();compose.runOnIdle {LanguagePair.setPair(c,"en","ta")}
        compose.waitUntilIdling {toggleShown()}
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: On phone").fetchSemanticsNodes().isNotEmpty()}
        assertTrue("before the flip the line names the phone step the badge describes",lineShows(phoneName));assertFalse(lineShows(cloudName))
        compose.onNodeWithTag("lang-toggle-en").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: Cloud").fetchSemanticsNodes().isNotEmpty()}
        compose.waitUntilIdling {lineShows(cloudName)}
        assertFalse("after the flip the line no longer names the phone",lineShows(phoneName))
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        compose.waitUntilIdling {compose.onAllNodesWithContentDescription("This recording goes to: On phone").fetchSemanticsNodes().isNotEmpty()}
        compose.waitUntilIdling {lineShows(phoneName)}
        assertFalse(lineShows(cloudName))
        ModelFixtures.clear(c)
    }
}
