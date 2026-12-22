package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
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

/** Words typed on the Recorder and not saved stay until a save, a close or a new recording the person agreed to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderDraftTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val originalExpansions = CorrectionOffers.expansionSource
    private val spoken = "Hello world."

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "rd-${UUID.randomUUID()}.db"), AesHistoryCipher { key }), null,
            NoteVersions(NoteVersionDatabase(c, "rdv-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true })
    }
    @After fun restore() { CorrectionOffers.expansionSource = originalExpansions }

    private var shown by mutableStateOf(true)
    private fun screen() {
        compose.setContent { BabbleFlowTheme(false) { if (shown) StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        take()
    }
    private fun take() {
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
        compose.waitUntilIdling { editor() == spoken }
    }
    private fun editor() = compose.onAllNodesWithTag("result-text").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text
    private fun type(words: String) { compose.onNodeWithTag("result-text").performScrollTo().performTextReplacement(words); compose.waitForIdle() }
    private fun leaveAndReturn() {
        compose.runOnIdle { shown = false }; compose.waitUntilIdling { editor() == null }
        compose.runOnIdle { shown = true }; compose.waitForIdle()
    }
    private fun noteText() = runBlocking { history.entry(studio.state.value.entryId!!)!!.text }
    private fun saveChanges() {
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { !studio.state.value.draftDirty }
    }

    @Test fun `typed words outlast the screen and still hold off a new take`() {
        screen(); type("words I typed")
        leaveAndReturn()
        assertEquals("words I typed", editor())
        assertEquals(TakeHold.DRAFT, studio.takeHeldFor(""))
        assertTrue(studio.state.value.holdsUnsavedText)
        assertEquals("nothing was saved without asking", spoken, noteText())
        saveChanges()
        assertEquals("words I typed", noteText())
        assertEquals(TakeHold.NONE, studio.takeHeldFor(""))
    }

    @Test fun `typed words outlast a rotation`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BabbleFlowTheme(false) { StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        take(); type("words I typed")
        restoration.emulateSavedInstanceStateRestore(); compose.waitForIdle()
        assertEquals("words I typed", editor())
    }

    @Test fun `typing the saved words back is no draft, and a cancel or a new take ends one`() {
        screen(); type("words I typed"); type(spoken)
        assertFalse(studio.state.value.draftDirty); assertNull(studio.state.value.draft)
        type("words I typed")
        compose.runOnUiThread { studio.cancel() }; compose.waitForIdle()
        assertNull(studio.state.value.draft); assertFalse(studio.state.value.draftDirty)
        take()
        assertEquals(spoken, editor())
    }

    @Test fun `a draft of an earlier take never lands on the take that is shown`() {
        screen()
        val old = studio.state.value.sessionId
        compose.runOnUiThread { studio.cancel() }; compose.waitForIdle(); take()
        compose.runOnUiThread { studio.setDraft(old, "stale words") }; compose.waitForIdle()
        assertNull(studio.state.value.draft); assertEquals(spoken, editor())
    }

    @Test fun `words typed while a save runs stay a draft`() {
        screen(); type("first fix")
        compose.runOnUiThread { studio.setDraft(studio.state.value.sessionId, "second fix") }
        compose.runOnUiThread { studio.acceptEdits("first fix") }; compose.waitForIdle()
        assertEquals("second fix", editor())
        assertTrue(studio.state.value.draftDirty)
        assertEquals(NoteLabels.hash("first fix"), studio.state.value.draftBase)
    }

    @Test fun `words the app put in the box are still not mined for corrections after the screen was left`() {
        CorrectionOffers.expansionSource = { emptyList() }
        screen()
        val words = "Hello Rosewood."
        compose.runOnUiThread { studio.setDraft(studio.state.value.sessionId, words, typed = false) }
        leaveAndReturn()
        saveChanges()
        compose.waitUntilIdling { compose.onAllNodesWithText("Changes saved", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }

    @Test fun `Save after words were saved elsewhere keeps them, also when the screen was left`() {
        screen(); type("words I typed")
        leaveAndReturn()
        val id = studio.state.value.entryId!!
        runBlocking { history.update(id, "Words saved on the note page", "", false, "note") }
        saveChanges()
        assertTrue("Words saved on the note page" in runBlocking { history.versionsOf(id) }.map { it.text })
    }
}
