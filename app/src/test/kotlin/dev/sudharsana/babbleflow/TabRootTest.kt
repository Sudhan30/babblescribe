@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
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

/**
 * A bottom tab always does something. The tab a person is already inside goes to its first page; another tab brings back the page they left there.
 * Popping up to Home and restoring Home in one step used to put back the very page that was being left, so the tap did nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TabRootTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> AesHistoryCipher { key } }
    private val requests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    private lateinit var studio: StudioViewModel

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    private val ADD = "Add a connection"
    private val ADDRESS = "https://gpu.example.com/v1"

    private enum class Page { HOME, NOTES, INSIGHTS, SETTINGS, TYPING, RECORDER, NOTE }

    @org.junit.After fun removeKeyStore() = FakeAndroidKeyStore.remove()

    @Before fun setup() {
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
    }

    private fun start(show: (@Composable () -> Unit) -> Unit = { compose.setContent(it) }) {
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "tab-h-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "tab-v-${UUID.randomUUID()}.db"), cipher))
        runBlocking { repo.save(TranscriptEntry(id = "n", text = "um hello there", title = "Mine"), repo.policy()) }
        shadowOf(app.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(app, repo, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
        show { BabbleFlowApp(compose.activity, Routes.HOME, repo, studio, screenRequests = requests) }
        on(Page.HOME)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun shown() = buildList {
        if (exists("home-week-card")) add(Page.HOME)
        if (exists("swipe-note:n")) add(Page.NOTES)
        if (exists("insight-summary") || exists("insights-empty-record")) add(Page.INSIGHTS)
        if (exists("settings-step-speech")) add(Page.SETTINGS)
        if (compose.onAllNodesWithText("Size and position").fetchSemanticsNodes().isNotEmpty()) add(Page.TYPING)
        if (exists("record-button")) add(Page.RECORDER)
        if (exists("note-dock")) add(Page.NOTE)
    }
    /** Waits until [page] is the one page on screen, so a page still fading out does not count. */
    private fun on(page: Page) { compose.waitUntilIdling { shown() == listOf(page) } }
    private fun tab(title: Int) { compose.onAllNodes(hasText(app.getString(title)) and hasClickAction()).onLast().performClick(); compose.waitForIdle() }
    private fun home() = tab(R.string.bar_home)
    private fun notes() = tab(R.string.bar_notes)
    private fun settings() = tab(R.string.bar_settings)
    private fun ask(screen: String) { compose.runOnIdle { requests.tryEmit(screen) }; compose.waitForIdle() }
    private fun back() { compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }; compose.waitForIdle() }
    private fun typing() {
        compose.waitUntilIdling { exists("settings-step-Typing") || compose.onAllNodesWithText(app.getString(R.string.routes_title_typing)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.routes_title_typing)).performScrollTo().performClick(); on(Page.TYPING)
    }

    @Test fun `the Settings tab on a settings page goes to the settings board`() {
        start(); settings(); on(Page.SETTINGS); typing()
        settings(); on(Page.SETTINGS)
        back(); on(Page.HOME)
    }

    @Test fun `the Settings tab still goes to the board after the settings page was left and restored`() {
        start(); settings(); typing(); home(); on(Page.HOME)
        settings(); on(Page.TYPING)
        settings(); on(Page.SETTINGS)
    }

    @Test fun `the Home tab on the Recorder goes to Home`() {
        start(); ask(Routes.STUDIO); on(Page.RECORDER)
        home(); on(Page.HOME)
    }

    @Test fun `the Notes tab on Insights goes to the notes list`() {
        start(); notes(); on(Page.NOTES); ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        notes(); on(Page.NOTES)
    }

    @Test fun `the Notes tab on Insights opened from Home goes to the notes list`() {
        start(); ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        notes(); on(Page.NOTES)
    }

    /** Insights under Notes is left for another tab, then Insights is opened again from Home: Notes must still give the list. */
    @Test fun `the Notes tab on Insights goes to the list when Insights was also left under Notes`() {
        start(); notes(); ask(Routes.INSIGHTS); settings(); on(Page.SETTINGS); home(); on(Page.HOME)
        ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        notes(); on(Page.NOTES)
    }

    @Test fun `the Home tab leaves Insights that sits under Notes, and Notes brings it back`() {
        start(); notes(); ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        home(); on(Page.HOME)
        notes(); on(Page.INSIGHTS)
    }

    @Test fun `another tab brings back the page left in each tab`() {
        start(); ask(Routes.STUDIO); on(Page.RECORDER)
        settings(); typing()
        home(); on(Page.RECORDER)
        settings(); on(Page.TYPING)
        notes(); on(Page.NOTES)
        home(); on(Page.RECORDER)
    }

    // ---- unsaved words stay ----

    /** Types on the note "n", which hides the bar, and opens the Recorder over it as the note's own buttons do. */
    private fun typedNoteUnderRecorder() {
        compose.waitUntilIdling { exists("transcript-text") }
        compose.awaitNotePageSettled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("words I typed")
        compose.waitUntilIdling { exists("note-save") }
        ask(Routes.STUDIO); on(Page.RECORDER)
    }
    private fun typedWords() = compose.waitUntilIdling {
        compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text == "words I typed"
    }

    private fun saysSaveFirst() = compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.na_save_first)).fetchSemanticsNodes().isNotEmpty() }
    private fun noteOnHome() = compose.onAllNodesWithText("Mine").onFirst().performScrollTo().performClick()

    @Test fun `the Notes tab stops at a note with typed words`() {
        start(); notes(); on(Page.NOTES); OpenNote.request("n"); ask(Routes.HISTORY); typedNoteUnderRecorder()
        notes(); typedWords()
        saysSaveFirst()
    }

    @Test fun `the Home tab stops at a note with typed words opened over Home`() {
        start(); compose.onAllNodesWithText("Mine").onFirst().performScrollTo().performClick(); typedNoteUnderRecorder()
        home(); typedWords()
    }

    @Test fun `typed words left under Notes come back when Notes is tapped on Insights`() {
        start(); notes(); on(Page.NOTES); OpenNote.request("n"); ask(Routes.HISTORY); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS); home(); on(Page.HOME); ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        notes(); typedWords()
    }

    /** Records a take, types over its result and leaves the words unsaved. */
    private fun typedOnRecorder() {
        ask(Routes.STUDIO); on(Page.RECORDER)
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { exists("result-text") }
        compose.onNodeWithTag("result-text").performTextReplacement("words I typed")
        compose.waitUntilIdling { studio.state.value.draftDirty }
    }
    /** The words are on the Recorder again, still not saved. */
    private fun recorderHasTypedWords() {
        // A Recorder with a result on it shows no record button, so the result box is what marks the page.
        compose.waitUntilIdling { exists("result-text") && shown().isEmpty() }
        compose.onNodeWithTag("result-text").assert(hasText("words I typed"))
        assertTrue(studio.state.value.draftDirty)
    }
    private fun noSaveFirst() = assertTrue(compose.onAllNodesWithText(app.getString(R.string.na_save_first)).fetchSemanticsNodes().isEmpty())

    @Test fun `the Home tab leaves the Recorder and the words typed on it are still there on return`() {
        start(); typedOnRecorder()
        home(); on(Page.HOME); noSaveFirst()
        ask(Routes.STUDIO); recorderHasTypedWords()
    }

    @Test fun `words typed on the Recorder stay after Settings then Home`() {
        start(); typedOnRecorder()
        settings(); on(Page.SETTINGS); home()
        recorderHasTypedWords()
        home(); on(Page.HOME)
        ask(Routes.STUDIO); recorderHasTypedWords()
    }

    @Test fun `words typed on the Recorder stay after Notes then Home`() {
        start(); typedOnRecorder()
        notes(); on(Page.NOTES); home()
        recorderHasTypedWords()
    }

    @Test fun `words typed on the Recorder stay after Back`() {
        start(); typedOnRecorder()
        back(); on(Page.HOME)
        ask(Routes.STUDIO); recorderHasTypedWords()
    }

    @Test fun `typed words over Home are kept after the Home tab closed a page`() {
        start(); settings(); on(Page.SETTINGS); back(); on(Page.HOME)
        ask(Routes.STUDIO); on(Page.RECORDER); home(); on(Page.HOME)
        noteOnHome(); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS)
        home(); on(Page.RECORDER)
        back(); typedWords()
    }

    @Test fun `the Home tab on Notes opened over a typed note shows the note`() {
        start(); noteOnHome()
        compose.waitUntilIdling { exists("transcript-text") }
        compose.awaitNotePageSettled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("words I typed")
        compose.waitUntilIdling { exists("note-save") }
        OpenNote.requestList(); ask(Routes.HISTORY); on(Page.NOTES)
        home(); typedWords()
        saysSaveFirst()
    }

    /** Settings, then Connections, which shows no bottom bar. */
    private fun connections() {
        settings(); on(Page.SETTINGS); ask(Routes.PROVIDERS)
        compose.waitUntilIdling { compose.onAllNodesWithText(ADD).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun openEditor() {
        compose.onNodeWithText(ADD).performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Base URL").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun typeAnAddress() {
        openEditor()
        compose.onNodeWithText("Base URL").performTextInput(ADDRESS)
        compose.waitForIdle()
    }
    private fun editorGone() = compose.waitUntilIdling { compose.onAllNodesWithText("Base URL").fetchSemanticsNodes().isEmpty() }
    private fun addressKept() = compose.waitUntilIdling { compose.onAllNodesWithText(ADDRESS).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `a request for a settings page keeps what is typed in the connection editor`() {
        start(); connections(); typeAnAddress()
        ask(Routes.MODELS); editorGone()
        back(); addressKept()
    }

    @Test fun `the Settings tab over an open connection editor brings the typed text back`() {
        start(); connections(); typeAnAddress()
        ask(Routes.STUDIO); editorGone(); on(Page.RECORDER)
        settings(); addressKept()
    }

    /** The bar is hidden on Connections, so only a request can ask for Settings from there. */
    @Test fun `Settings asked for on Connections lands on the board`() {
        start(); connections()
        assertTrue(compose.onAllNodesWithText(app.getString(R.string.bar_settings)).fetchSemanticsNodes().isEmpty())
        ask(Routes.SETTINGS); on(Page.SETTINGS)
    }

    @Test fun `a lit tab still goes to its first page after the app is restored`() {
        val restoration = StateRestorationTester(compose)
        start { restoration.setContent(it) }
        ask(Routes.STUDIO); on(Page.RECORDER); settings(); typing()
        restoration.emulateSavedInstanceStateRestore(); on(Page.TYPING)
        settings(); on(Page.SETTINGS)
        home(); on(Page.RECORDER)
        home(); on(Page.HOME)
    }

    // ---- typed words over Home, after a longer path ----

    /** Home's saved pages are not overwritten by a later visit, so a tab left and backed out of once must not decide what is kept afterwards. */
    @Test fun `words typed in a note survive Settings, Back, the note, the Recorder, Settings and Home`() {
        start(); settings(); on(Page.SETTINGS); back(); on(Page.HOME)
        noteOnHome(); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS)
        home(); on(Page.RECORDER)
        back(); typedWords()
    }

    @Test fun `words typed in a note survive Notes, Back, the note, the Recorder, Notes and Home`() {
        start(); notes(); on(Page.NOTES); back(); on(Page.HOME)
        noteOnHome(); typedNoteUnderRecorder()
        notes(); on(Page.NOTES)
        home(); on(Page.RECORDER)
        back(); typedWords()
    }

    @Test fun `the same note opened from Notes shows the words typed on it from Home`() {
        start(); noteOnHome(); typedNoteUnderRecorder()
        notes(); on(Page.NOTES)
        noteOnHome(); typedWords()
    }

    @Test fun `the same note asked for from outside shows the words typed on it from Home`() {
        start(); noteOnHome(); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS)
        OpenNote.request("n"); ask(Routes.HISTORY); typedWords()
    }

    @Test fun `the same note opened from Home after Back from another tab shows the typed words`() {
        start(); noteOnHome(); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS); back(); on(Page.HOME)
        noteOnHome(); typedWords()
    }

    @Test fun `words typed over Home survive a page opened from Home after Back from another tab`() {
        start(); noteOnHome(); typedNoteUnderRecorder()
        settings(); on(Page.SETTINGS); back(); on(Page.HOME)
        ask(Routes.INSIGHTS); on(Page.INSIGHTS)
        settings(); on(Page.SETTINGS)
        home(); on(Page.INSIGHTS)
        back(); typedWords()
    }

    // ---- the connection editor ----

    private fun dialogBack() { compose.runOnUiThread { org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed() }; compose.waitForIdle() }
    private fun arrow() { compose.onNodeWithContentDescription(app.getString(R.string.prv_back)).performClick(); compose.waitForIdle() }
    private fun asks() = compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.note_unsaved_title)).fetchSemanticsNodes().isNotEmpty() }
    private fun answer(button: Int) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText(app.getString(button)).performClick(); compose.waitForIdle()
    }

    @Test fun `system Back on a connection editor with typed text asks, and Keep editing keeps it`() {
        start(); connections(); typeAnAddress()
        dialogBack(); asks()
        answer(R.string.note_unsaved_keep); addressKept()
    }

    @Test fun `the back arrow on a connection editor with typed text asks, and Discard closes it`() {
        start(); connections(); typeAnAddress()
        arrow(); asks()
        answer(R.string.note_unsaved_discard); editorGone()
        assertTrue(Connections.all(app).none { it.baseUrl == ADDRESS })
    }

    @Test fun `a typed API key alone makes the back arrow ask`() {
        start(); connections(); openEditor()
        compose.onNodeWithText("API key").performTextInput("typed-key-for-test"); compose.waitForIdle()
        arrow(); asks()
    }

    @Test fun `Save and close on the question saves the connection`() {
        FakeAndroidKeyStore.install()
        start(); connections(); typeAnAddress()
        compose.onNodeWithText("API key").performTextInput("typed-key-for-test"); compose.waitForIdle()
        arrow(); asks()
        answer(R.string.note_unsaved_save); editorGone()
        compose.waitUntilIdling { Connections.all(app).any { it.baseUrl == ADDRESS } }
    }

    @Test fun `an untouched connection editor closes without asking`() {
        start(); connections(); openEditor()
        arrow(); editorGone()
        assertTrue(compose.onAllNodesWithText(app.getString(R.string.note_unsaved_title)).fetchSemanticsNodes().isEmpty())
    }

    @Test fun `Settings asked for keeps a connection editor with typed text`() {
        start(); connections(); typeAnAddress()
        ask(Routes.SETTINGS); addressKept()
        saysSaveFirst()
    }

    @Test fun `Settings asked for closes an editor again once its text is discarded and reopened untouched`() {
        start(); connections(); typeAnAddress()
        arrow(); asks(); answer(R.string.note_unsaved_discard); editorGone()
        openEditor()
        ask(Routes.SETTINGS); on(Page.SETTINGS)
    }

    @Test fun `the sample model alone does not make the editor ask, because Save never stores it`() {
        start(); connections(); openEditor()
        compose.onNodeWithText(app.getString(R.string.prv_sample_model)).performScrollTo().performTextReplacement("another-model"); compose.waitForIdle()
        arrow(); editorGone()
        assertTrue(compose.onAllNodesWithText(app.getString(R.string.note_unsaved_title)).fetchSemanticsNodes().isEmpty())
    }

    @Test fun `an editor whose connection is removed no longer holds Settings back`() {
        start(); connections()
        val connection = Connections.all(app).single()
        compose.onNodeWithContentDescription(app.getString(R.string.prv_edit_desc, connection.name)).performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Base URL").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.prv_name)).performTextReplacement("another name"); compose.waitForIdle()
        compose.runOnIdle { Connections.remove(app, connection); app.appPrefs().edit().putLong("test_bump", 1).apply() }
        editorGone()
        ask(Routes.SETTINGS); on(Page.SETTINGS)
    }

    @Test fun `Connections asked for over a page on a typed editor goes back to it`() {
        start(); connections(); typeAnAddress()
        ask(Routes.MODELS); editorGone()
        ask(Routes.PROVIDERS); addressKept()
    }

    @Test fun `a double tap on the lit tab lands on its first page and Back leaves it once`() {
        start(); settings(); typing()
        settings(); settings(); on(Page.SETTINGS)
        back(); on(Page.HOME)
    }
}
