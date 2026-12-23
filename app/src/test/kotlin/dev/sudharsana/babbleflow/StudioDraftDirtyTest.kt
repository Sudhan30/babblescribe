package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** The Recorder's draft lives on the controller state: it outlasts the screen, and a save, a cancel or a new take ends it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioDraftDirtyTest {
    @get:org.junit.Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    private fun ready(): Pair<StudioViewModel, TranscriptRepository> {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "sdd-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        return StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true }) to history
    }

    private fun StudioViewModel.edit(words: String = "Typed.") = setDraft(state.value.sessionId, words)

    @Test fun `an edit sets the fact, a save clears it, and leaving the screen keeps it`() {
        val (studio, history) = ready()
        var show by mutableStateOf(true)
        compose.setContent { BabbleFlowTheme(false) { if (show) StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
        compose.waitUntilIdling { compose.onAllNodesWithTag("result-text").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(studio.state.value.draftDirty)
        compose.onNodeWithTag("result-text").performTextReplacement("Edited.")
        compose.waitUntilIdling { studio.state.value.draftDirty }
        assertTrue(studio.state.value.holdsUnsavedText)
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { !studio.state.value.draftDirty }
        compose.onNodeWithTag("result-text").performTextReplacement("Edited again.")
        compose.waitUntilIdling { studio.state.value.draftDirty }
        compose.runOnIdle { show = false }
        compose.waitForIdle()
        assertTrue("typed words outlast the screen", studio.state.value.draftDirty)
        assertEquals("Edited again.", studio.state.value.draft)
    }

    private fun takeResult(studio: StudioViewModel) {
        studio.start(); compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        studio.stop(); compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
    }

    @Test fun `the controller clears the fact itself on acceptEdits and on a save`() {
        val (studio, _) = ready()
        compose.setContent { }
        takeResult(studio)
        studio.edit(); assertTrue(studio.state.value.holdsUnsavedText)
        studio.acceptEdits("Typed."); assertFalse(studio.state.value.draftDirty)
        studio.edit("Typed twice.")
        studio.saveResult("Typed twice.")
        compose.waitUntilIdling { !studio.state.value.saving && !studio.state.value.draftDirty }
    }

    @Test fun `starting or cancelling a take clears the fact`() {
        val (studio, _) = ready()
        compose.setContent { }
        takeResult(studio)
        studio.edit(); studio.cancel(); assertFalse(studio.state.value.draftDirty)
        takeResult(studio)
        studio.edit(); studio.start()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        assertFalse(studio.state.value.draftDirty); studio.cancel()
    }
}
