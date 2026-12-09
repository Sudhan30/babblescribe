@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-006 V4: where "Transcribe again" appears in note detail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscribeAgainNoteUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val app get()=compose.activity
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val cipher=AesHistoryCipher {key}
    private lateinit var repo:TranscriptRepository
    private lateinit var store:VoiceRecordingStore
    private lateinit var controller:StudioController

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"tan-h-${UUID.randomUUID()}.db"),cipher),null,
            NoteVersions(NoteVersionDatabase(app,"tan-v-${UUID.randomUUID()}.db"),cipher))
        store=VoiceRecordingStore.createForTest(File(app.cacheDir,"tan-${UUID.randomUUID()}"),cipher)
        controller=StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->StudioText("x")},{error("unused")},{true})
    }
    @After fun cleanup() {controller.close();VoiceRecordingStore.resetForTest();store.root.deleteRecursively()}

    private fun recording():String {
        val id=UUID.randomUUID().toString();store.create(id,16000);store.append(id,TestPcm.speech1s())
        store.update(store.get(id).copy(status="complete"));return id
    }
    private fun show(note:TranscriptEntry) {
        runBlocking {repo.save(note,repo.policy())}
        compose.setContent {
            dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {
            // The page lives under the app shell, which applies the system bar and keyboard insets once; the test applies the same two.
            androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.fillMaxSize()
                    .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.Companion.systemBars)
                    .imePadding(),
            ) {
                NotePage(app, repo, listOf(note), note.id, {}, {}, controller = StudioViewModel(controller,false))
            }
            }
        }
        // The note opens from a load on another thread; wait for its editor so an absence assertion is made on the real screen.
        compose.awaitTag("transcript-text")
    }

    @Test fun `the open Transcribe again sheet comes back after Android closes the app`() {
        val id=recording()
        val note=TranscriptEntry(id=id,text="Recorded thought stays in this note.",recordingId=id)
        runBlocking {repo.save(note,repo.policy())}
        val restoration=androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restoration.setContent {
            dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {
                NotePage(app,repo,listOf(note),note.id,{},{},controller=StudioViewModel(controller,false))
            }
        }
        compose.awaitTag("transcribe-again")
        compose.onNodeWithTag("transcribe-again").performTouchInput {click()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntilIdling {compose.onAllNodesWithTag("transcribe-again-sheet").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
    }

    private fun longNoteAction(large:Boolean) {
        val id=recording()
        val text=(1..60).joinToString("\n") { "Recorded thought $it stays in this note." }
        show(TranscriptEntry(id=id,text=text,recordingId=id))
        compose.awaitTag("transcribe-again")
        val page=compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("transcript-title")))
        page.performTouchInput {swipeUp()}
        compose.waitForIdle()
        assertTrue("the note body must still scroll with a touch gesture",page.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()>0f)
        capture(if(large) "large-text" else "small-screen")
        compose.onNodeWithTag("transcribe-again").assertIsDisplayed().assertIsEnabled()
            .performTouchInput { click() }
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
        assertEquals("opening the choices must not replace the saved note",text,runBlocking {repo.entry(id)}!!.text)
    }

    @Config(qualifiers="w360dp-h640dp-xhdpi")
    @Test fun `a long note keeps Transcribe again visible and touchable on a small screen`() = longNoteAction(false)

    // A real font scale: a faked LocalDensity does not reach dialog or sheet content.
    @Config(qualifiers="w360dp-h640dp-xhdpi", fontScale = 1.5f)
    @Test fun `a long note keeps Transcribe again visible with large text`() = longNoteAction(true)

    private fun scrollToNoteEnd(inMargin:Boolean, keyboard:Boolean) {
        val id=recording()
        val text=(1..80).joinToString("\n") {"Recorded thought $it stays in the note."}
        show(TranscriptEntry(id=id,text=text,original=text,provider="END OF NOTE",recordingId=id))
        compose.awaitTag("transcribe-again")
        if(keyboard) {
            compose.onNodeWithTag("transcript-text").performClick()
            val root=compose.onAllNodes(isRoot())[0].fetchSemanticsNode().root as android.view.View
            compose.runOnIdle {
                androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root,androidx.core.view.WindowInsetsCompat.Builder()
                    .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(),androidx.core.graphics.Insets.of(0,0,0,(240*app.resources.displayMetrics.density).toInt()))
                    .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(),true).build())
            }
            compose.waitForIdle()
        }
        val page=compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("transcript-title")))
        fun range()=page.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
        fun swipeToTheEnd() {
            var swipes=0
            while(range().value()<range().maxValue()-1f && swipes<40) {
                page.performTouchInput {
                    val x=if(inMargin) 4f else centerX
                    swipe(androidx.compose.ui.geometry.Offset(x,height*.8f),androidx.compose.ui.geometry.Offset(x,height*.2f),300)
                }
                compose.waitForIdle()
                swipes++
            }
            assertTrue("must reach the actual end after $swipes swipes: ${range().value()} / ${range().maxValue()}",range().value()>=range().maxValue()-1f)
        }
        // The page ends with the closed Details row; the facts behind it are not on the page until it is opened.
        swipeToTheEnd()
        compose.onNodeWithText("Details").assertIsDisplayed()
        compose.onAllNodesWithText("END OF NOTE").assertCountEquals(0)
        compose.onNodeWithText("Details").performClick()
        compose.waitForIdle()
        swipeToTheEnd()
        compose.onNodeWithText("END OF NOTE").assertIsDisplayed()
        compose.onNodeWithText("Show original").assertIsDisplayed()
        compose.onNodeWithTag("transcribe-again").assertIsDisplayed().performTouchInput {click()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
        assertEquals(text,runBlocking {repo.entry(id)}!!.text)
    }

    @Config(qualifiers="w360dp-h640dp-xhdpi", fontScale = 1.5f)
    @Test fun `margin swipes reach the last recognition control`() = scrollToNoteEnd(true,false)

    @Config(qualifiers="w360dp-h640dp-xhdpi", fontScale = 1.5f)
    @Test fun `text swipes reach the end with the editor focused and keyboard visible`() = scrollToNoteEnd(false,true)

    @Config(qualifiers="w360dp-h640dp-xhdpi")
    @Test fun `the action stays above the keyboard and can open the choices`() {
        val id=recording()
        show(TranscriptEntry(id=id,text=(1..60).joinToString("\n") {"Recorded thought $it"},recordingId=id))
        compose.awaitTag("transcribe-again")
        val root=compose.onAllNodes(isRoot())[0].fetchSemanticsNode().root as android.view.View
        val keyboard=(280*app.resources.displayMetrics.density).toInt()
        val navigation=(24*app.resources.displayMetrics.density).toInt()
        compose.runOnIdle {
            val insets=androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(),androidx.core.graphics.Insets.of(0,0,0,navigation))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(),true)
                .build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root,insets)
        }
        compose.waitForIdle()
        val topBar=compose.onNodeWithContentDescription("Back to notes").fetchSemanticsNode().boundsInRoot
        assertTrue("the navigation bar must not cover the action",compose.onNodeWithTag("transcribe-again").fetchSemanticsNode().boundsInRoot.bottom<=root.height-navigation)
        compose.runOnIdle {
            val insets=androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(),androidx.core.graphics.Insets.of(0,0,0,keyboard))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(),true)
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars(),androidx.core.graphics.Insets.of(0,0,0,navigation))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars(),true)
                .build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root,insets)
        }
        compose.waitForIdle()
        val action=compose.onNodeWithTag("transcribe-again").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Back to notes").assertIsDisplayed()
        assertEquals("the top bar must not move when the keyboard opens",topBar,compose.onNodeWithContentDescription("Back to notes").fetchSemanticsNode().boundsInRoot)
        assertTrue("the keyboard must not cover the action",action.fetchSemanticsNode().boundsInRoot.bottom<=root.height-keyboard)
        capture("keyboard")
        action.performTouchInput {click()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
    }

    private fun capture(name:String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view=android.view.inspector.WindowInspector.getGlobalWindowViews().last {it.isShown&&it.width>0}
            val bitmap=android.graphics.Bitmap.createBitmap(view.width,view.height,android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val file=File("../artifacts/screenshots/transcribe-again/$name.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use {bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
            bitmap.recycle()
        }
    }

    @Test fun `a note with its recording offers Transcribe again and opens the sheet`() {
        val id=recording();show(TranscriptEntry(id=id,text="words here",recordingId=id))
        compose.awaitTag("transcribe-again");compose.onNodeWithTag("transcribe-again").assertIsEnabled().performClick()
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
    }
    @Test fun `a note without a recording id shows no action`() {
        show(TranscriptEntry(text="words here"))
        compose.onNodeWithTag("transcribe-again").assertDoesNotExist();compose.onNodeWithTag("rerun-history-off").assertDoesNotExist()
    }
    @Test fun `a missing recording shows no action`() {
        show(TranscriptEntry(text="words here",recordingId="gone"))
        compose.onNodeWithTag("transcribe-again").assertDoesNotExist();compose.onNodeWithTag("rerun-history-off").assertDoesNotExist()
    }
    @Test fun `with history off the note says why it cannot keep versions`() {
        val id=recording();app.appPrefs().edit().putBoolean("save_history",false).commit()
        runBlocking {repo.save(TranscriptEntry(id=id,text="words here",recordingId=id),HistoryPolicy(true,0))}
        compose.setContent {
            NotePage(app, repo, listOf(TranscriptEntry(id=id,text="words here",recordingId=id)), id, {}, {}, controller = StudioViewModel(controller,false))
        }
        compose.awaitTag("rerun-history-off");compose.onNodeWithTag("rerun-history-off").assertTextEquals("Turn on Save notes in history to keep versions")
        compose.onNodeWithTag("transcribe-again").assertDoesNotExist()
    }
    @Test fun `after a failed re-run the action is still offered`() {
        val id=recording();store.update(store.get(id).copy(status="saved",message="Transcription failed; original audio is kept"))
        show(TranscriptEntry(id=id,text="words here",recordingId=id))
        compose.awaitTag("transcribe-again");compose.onNodeWithTag("transcribe-again").assertIsEnabled()
        compose.onNodeWithTag("rerun-reason").assertDoesNotExist()
    }
    @Test fun `a disabled action always says why`() {
        val id=recording();controller.privateSession(true)
        show(TranscriptEntry(id=id,text="words here",recordingId=id))
        compose.awaitTag("transcribe-again");compose.onNodeWithTag("transcribe-again").assertIsNotEnabled()
        compose.onNodeWithTag("rerun-reason").assertTextEquals(StudioController.PRIVATE_RECOVER_MESSAGE)
    }
    @Test fun `a take without words gates Try again on Save history and says why`() {
        val id=recording();app.appPrefs().edit().putBoolean("save_history",false).commit()
        val record=store.get(id)
        compose.setContent {AudioOnlyDetail(app,record,RowState.NOT_TRANSCRIBED,StudioViewModel(controller,false),{},{})}
        compose.awaitTag("rerun-history-off");compose.onNodeWithTag("rerun-history-off").performScrollTo().assertTextEquals("Turn on Save notes in history to keep versions")
        compose.onNodeWithTag("audio-action").assertIsNotEnabled()
    }

    @Test fun `Transcribe again from a note closes the note first, then opens the recorder`() {
        val nas=ProviderProfile("nas","NAS","speech","transcription","https://nas.local/v1","whisper-large-v3",allowNoKey=true);app.saveConnection(nas)
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3"))))
        val id=recording();val note=TranscriptEntry(id=id,text="hello there",recordingId=id)
        runBlocking {repo.save(note,repo.policy())}
        var closed=0;val navigated=mutableListOf<String>()
        compose.setContent {
            dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {
                NotePage(app, repo, listOf(note), note.id, {navigated+=it}, {closed++}, controller = StudioViewModel(controller,false))
            }
        }
        compose.awaitTag("transcribe-again")
        compose.onNodeWithTag("transcribe-again").performTouchInput {click()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
        compose.onNodeWithText("Use current setup").performClick()
        compose.mainClock.advanceTimeBy(400);compose.waitForIdle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).performClick()
        assertEquals("the note closed before the recorder opened",1,closed)
        assertTrue(navigated.toString(),Routes.STUDIO in navigated)
    }

    @Test fun `the open Transcribe again sheet of an audio only take comes back after Android closes the app`() {
        val id=recording()
        val record=store.get(id)
        val restoration=androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restoration.setContent {
            dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {
                AudioOnlyDetail(app,record,RowState.NOT_TRANSCRIBED,StudioViewModel(controller,false),{},{})
            }
        }
        compose.awaitTag("audio-action")
        compose.onNodeWithTag("audio-action").performTouchInput {click()}
        compose.waitUntilIdling {compose.onAllNodesWithTag("transcribe-again-sheet").fetchSemanticsNodes().isNotEmpty()}
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntilIdling {compose.onAllNodesWithTag("transcribe-again-sheet").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("transcribe-again-sheet").assertExists()
    }
}
