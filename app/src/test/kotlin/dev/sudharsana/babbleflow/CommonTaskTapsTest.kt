@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/**
 * How many touches each of the common tasks (nine rows: 4b is a variant of task 4) takes, counted from the screen the task starts on (design finished look, G2). A later change to the
 * look must not add a tap to any of them: the count here is a ceiling, and a PR that raises one needs the owner's approval, written next to the number.
 *
 * What counts: every tap on a control, from the starting screen to the tap that does the task, scrolling not counted (a scroll is not a decision) and typing
 * not counted. A confirmation of a destructive action is counted, and for Delete the taps up to the confirmation are checked as well, because that
 * is the number the design talks about. The counts are today's, measured on `main` on 2026-11-25:
 *
 * | Task | Starts on | Taps |
 * |---|---|---|
 * | 1 Change the speech model | Settings | 4 |
 * | 2 Turn polishing on | Settings | 2 |
 * | 3 Change the polishing style | Settings | 3 |
 * | 4 Transcribe a note again | Notes | 3 (the sheet opens on Use current setup; was 6 when it opened on Choose a model and the task picked another model) |
 * | 4b Transcribe a note again with another model | Notes | 7 (one more than the old 6: the Choose a model tab; the rise from 6 to 7 was decided in PR 69) |
 * | 5 Pin a note | the open note | 1 |
 * | 6 Delete a note | the open note | 3 (2 to reach the confirmation; was 2 and 1, approved in the finished look design, PR 8) |
 * | 7 Copy a note | the open note | 1 |
 * | 8 Add a speech step to the flow | Settings | 5 |
 * | 9 Add a cloud key after phone setup | Settings | 5 |
 *
 * Each test also checks that the task really happened, so a path that stops early cannot pass with a low count.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CommonTaskTapsTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: StudioController
    private var taps = 0

    /** Today's ceilings, in taps. Raise one only with the owner's approval, and say which approval beside it. */
    private object Ceiling {
        const val CHANGE_SPEECH_MODEL = 4
        const val POLISHING_ON = 2
        const val POLISHING_STYLE = 2
        const val TRANSCRIBE_AGAIN = 3
        const val TRANSCRIBE_AGAIN_ANOTHER_MODEL = 7
        const val PIN = 1
        // Approved by the owner in docs/designs/finished-look.md (PR 8): Delete moved into the More options menu, so one tap more (More options, Delete, then the confirmation).
        const val DELETE = 3
        const val DELETE_TO_CONFIRMATION = 2
        const val COPY = 1
        const val ADD_SPEECH_STEP = 5
        const val CLOUD_KEY_AFTER_PHONE = 5
    }

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "taps-h-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(c, "taps-v-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(c.cacheDir, "taps-${UUID.randomUUID()}"), cipher)
        controller = StudioController(c, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
    }

    @After fun cleanup() {
        FakeAndroidKeyStore.remove()
        controller.close()
        VoiceRecordingStore.resetForTest()
        store.root.deleteRecursively()
    }

    // ---- counting ------------------------------------------------------------------------------------------------------------------

    /** One tap on a control. Scrolls it into view first when it is in a scroll area, which is not counted. */
    private fun SemanticsNodeInteraction.tap(): SemanticsNodeInteraction {
        runCatching { performScrollTo() }
        performClick()
        taps++
        compose.waitForIdle()
        return this
    }

    private fun assertTaps(task: String, ceiling: Int) {
        assertTrue("$task now takes $taps taps, the recorded ceiling is $ceiling. A change that adds a tap needs the owner's approval before it merges.", taps <= ceiling)
        assertEquals("$task takes $taps taps, fewer than the recorded $ceiling. Lower the ceiling (and the table above) to $taps.", ceiling, taps)
    }

    // ---- fixtures ------------------------------------------------------------------------------------------------------------------

    private fun speech(id: String, name: String) = ProviderProfile(id, name, "speech", "transcription", "https://$id.example.com/v1", "model-$id", allowNoKey = true)

    private fun app(route: String) {
        compose.setContent { BabbleFlowApp(c, route, repo) }
        compose.waitForIdle()
    }

    private fun settingsWithSpeechFlow() {
        listOf(speech("alpha", "Alpha"), speech("beta", "Beta"), speech("gamma", "Gamma")).forEach { c.saveConnection(it, "") }
        SpeechFlows.save(c, SpeechFlow(steps = listOf(FlowStep("alpha", addedAt = 1, model = "model-alpha"), FlowStep("beta", addedAt = 1, model = "model-beta"))))
        app(Routes.SETTINGS)
    }

    private fun recording(): String {
        val id = UUID.randomUUID().toString()
        store.create(id, 16000)
        store.append(id, TestPcm.speech1s())
        store.update(store.get(id).copy(status = "complete"))
        return id
    }

    private fun save(note: TranscriptEntry) = runBlocking { repo.save(note, repo.policy()) }

    /** Notes with one note that has audio, so every note action is offered. */
    private fun notesList(note: TranscriptEntry) {
        save(note)
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(c, c.appPrefs(), repo, listOf(note), WeeklyScorecard(), false, "", { navigated += it }) } }
        compose.awaitTag("transcript-${note.id}")
    }

    private val navigated = mutableListOf<String>()

    /** The note page, already open: the starting screen of the pin, delete and copy tasks. */
    private fun openNote(note: TranscriptEntry) {
        save(note)
        compose.setContent { BabbleFlowTheme(false) { NotePage(c, repo, listOf(note), note.id, { navigated += it }, {}, controller = StudioViewModel(controller, false)) } }
        compose.awaitTag("transcript-text")
    }

    private fun plainNote() = TranscriptEntry(id = UUID.randomUUID().toString(), text = "A note to pin, copy or delete.", title = "Sample")

    // ---- 1 to 3 and 8: Settings ----------------------------------------------------------------------------------------------------

    @Test fun `1 changing the speech model takes the recorded number of taps`() {
        settingsWithSpeechFlow()
        compose.onNodeWithTag("settings-step-advanced").tap()
        compose.onNodeWithText("Speech flow").tap()
        compose.onAllNodesWithSemantics("Change the model of Alpha")[0].tap()
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Model ID").performTextInput("model-changed")
        compose.onNodeWithText("Save").tap()
        assertEquals("the step must now run the new model", "model-changed", SpeechFlows.load(c).steps.first { it.target == "alpha" }.model)
        assertTaps("Changing the speech model", Ceiling.CHANGE_SPEECH_MODEL)
    }

    private fun polishingOffWithAConnection() {
        c.saveConnection(ProviderProfile("or", "or", "text", "chat", "https://or.local/v1", "m", allowNoKey = true), "")
        PolishFlows.save(c, PolishFlow(1, false, listOf(FlowStep("or", addedAt = 5, id = "s-or", model = "m"))))
        app(Routes.SETTINGS)
    }

    @Test fun `2 turning polishing on takes the recorded number of taps`() {
        polishingOffWithAConnection()
        compose.onNodeWithTag("settings-step-polishing").tap()
        compose.onNode(hasText("Polish my dictation") and isToggleable()).tap()
        assertTrue("polishing must now be on", PolishFlows.load(c).enabled)
        assertTaps("Turning polishing on", Ceiling.POLISHING_ON)
    }

    @Test fun `3 changing the polishing style takes the recorded number of taps`() {
        polishingOffWithAConnection()
        compose.onNodeWithTag("settings-step-polishing").tap()
        compose.onNodeWithTag("polish-style-polished").tap()
        assertEquals("polished", PolishStyles.read(c).id)
        assertTaps("Changing the polishing style", Ceiling.POLISHING_STYLE)
    }

    @Test fun `8 adding a speech step to the flow takes the recorded number of taps`() {
        settingsWithSpeechFlow()
        compose.onNodeWithTag("settings-step-advanced").tap()
        compose.onNodeWithText("Speech flow").tap()
        compose.onNodeWithText("Not in your flow · Add").tap()
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Model ID").performTextInput("model-gamma")
        compose.onNodeWithText("Next").tap()
        compose.onNodeWithText("Add to flow").tap()
        assertEquals(listOf("alpha", "beta", "gamma"), SpeechFlows.load(c).steps.map { it.target })
        assertTaps("Adding a speech step", Ceiling.ADD_SPEECH_STEP)
    }

    // ---- 4: Notes ------------------------------------------------------------------------------------------------------------------

    /** The Notes list to the Transcribe again sheet, with a saved speech flow and Groq outside it. Returns once the sheet is open. */
    private fun openTranscribeAgainSheet(): String {
        val nas = ProviderProfile("nas", "NAS", "speech", "transcription", "https://nas.local/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(nas)
        Connections.save(c, Connection("groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", allowNoKey = true, preset = "Groq"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("nas", addedAt = 10, id = "s-nas", model = "whisper-large-v3"))))
        val id = recording()
        val note = TranscriptEntry(id = id, text = "Recorded thought.", recordingId = id)
        save(note)
        val openId = androidx.compose.runtime.mutableStateOf<String?>(null)
        compose.setContent {
            BabbleFlowTheme(false) {
                val open = openId.value
                if (open == null) HistoryScreen(c, c.appPrefs(), repo, listOf(note), WeeklyScorecard(), false, "", { navigated += it; openId.value = id })
                else NotePage(c, repo, listOf(note), open, { navigated += it }, {}, controller = StudioViewModel(controller, false))
            }
        }
        compose.awaitTag("transcript-$id")
        compose.onNodeWithTag("transcript-$id").tap()
        compose.awaitTag("transcribe-again")
        compose.onNodeWithTag("transcribe-again").tap()
        return id
    }

    @Test fun `4 transcribing a note again with the current setup takes the recorded number of taps`() {
        openTranscribeAgainSheet()
        // The sheet opens on Use current setup: the Transcribe again button is the next tap, once its arm delay has passed.
        compose.onNodeWithTag("rerun-line").assertExists()
        assertTrue("nothing is sent before the last tap", Routes.STUDIO !in navigated)
        compose.mainClock.advanceTimeBy(400); compose.waitForIdle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).tap()
        compose.waitUntilIdling { Routes.STUDIO in navigated }
        assertTaps("Transcribing a note again", Ceiling.TRANSCRIBE_AGAIN)
    }

    @Test fun `4b transcribing a note again with another model takes the recorded number of taps`() {
        openTranscribeAgainSheet()
        compose.onNodeWithText("Choose a model").tap()
        compose.onNodeWithTag("rerun-speech").tap()
        compose.onAllNodesWithText("Groq", substring = true)[0].tap()
        compose.onNodeWithText("Use this model").tap()
        assertTrue("nothing is sent before the last tap", Routes.STUDIO !in navigated)
        compose.onNodeWithText("Send to Groq").tap()
        compose.waitUntilIdling { Routes.STUDIO in navigated }
        assertTaps("Transcribing a note again with another model", Ceiling.TRANSCRIBE_AGAIN_ANOTHER_MODEL)
    }

    // ---- 5 to 7: the open note -----------------------------------------------------------------------------------------------------

    @Test fun `5 pinning a note takes the recorded number of taps`() {
        val note = plainNote()
        openNote(note)
        compose.onNodeWithContentDescription("Pin note").tap()
        compose.waitUntilIdling { runBlocking { repo.entry(note.id) }?.pinned == true }
        assertTaps("Pinning a note", Ceiling.PIN)
    }

    @Test fun `6 deleting a note takes the recorded number of taps`() {
        val note = plainNote()
        openNote(note)
        compose.onNodeWithTag("note-more").tap()
        compose.waitUntilIdling { compose.onAllNodesWithTag("menu-delete").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("menu-delete").tap()
        assertEquals("the confirmation is reached", Ceiling.DELETE_TO_CONFIRMATION, taps)
        // Delete stays off until the recording facts have loaded off the main thread.
        // The dialog's button, not the menu item of the same name; it also waits out the double tap timeout.
        val confirm = hasText(c.getString(R.string.delete)) and !hasTestTag("menu-delete") and hasClickAction()
        compose.waitUntilIdling { compose.onAllNodes(confirm and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(confirm).tap()
        compose.waitUntilIdling { runBlocking { repo.entry(note.id) } == null }
        assertNull(runBlocking { repo.entry(note.id) })
        assertTaps("Deleting a note", Ceiling.DELETE)
    }

    @Test fun `7 copying a note takes the recorded number of taps`() {
        val note = plainNote()
        openNote(note)
        compose.onNodeWithTag("dock-copy").tap()
        val clip = (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        assertEquals(note.text, clip?.getItemAt(0)?.text?.toString())
        assertTaps("Copying a note", Ceiling.COPY)
    }

    @Test fun `9 a cloud key after phone setup takes at most 6 taps`() {
        taps = 0
        compose.setContent { BabbleFlowTheme(false) { BabbleFlowApp(c, Routes.SETTINGS, repo) } }
        compose.onNodeWithText("Speech").tap()
        compose.onNodeWithText("My cloud key").tap()
        compose.onNodeWithText("Groq").tap()
        compose.onNodeWithText("API key").performTextInput("gsk_test_12345")
        compose.onNodeWithText("Continue").tap()
        compose.onNodeWithText("Use for dictation").tap()
        val out = SpeechFlows.choice(c)
        assertEquals(SpeechCard.CLOUD, out.card)
        assertEquals("Groq", out.firstName)
        assertTaps("Adding a cloud key after phone setup", Ceiling.CLOUD_KEY_AFTER_PHONE)
    }

    // ---- the counter itself --------------------------------------------------------------------------------------------------------

    @Test fun `the counter counts a tap and ignores typing and scrolling`() {
        val note = plainNote()
        openNote(note)
        compose.onNodeWithTag("transcript-title").performTextClearance()
        compose.onNodeWithTag("transcript-title").performTextInput("New title")
        assertEquals(0, taps)
        compose.onNodeWithTag("dock-copy").tap()
        compose.onNodeWithTag("dock-copy").tap()
        assertEquals(2, taps)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithSemantics(clickLabel: String) =
        onAllNodes(SemanticsMatcher("has click label $clickLabel") { it.config.getOrNull(SemanticsActions.OnClick)?.label == clickLabel })
}
