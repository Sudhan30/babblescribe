package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/** The dictionary on screen: the Recorder offers the recognised words after a replacement, and the editor refuses a spelling that would do nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioDictionaryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel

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
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "sd-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig(), vocabulary = listOf("Kavya | Kavia"))
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("ask Kavia now", language = "en") }, { route }, { true })
    }

    @Test fun `the Recorder shows the recognised words when only the dictionary changed them`() {
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { BabbleFlowApp(compose.activity, "studio", history, studio) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        compose.onNodeWithText(compose.activity.getString(R.string.note_show_original)).performScrollTo().performClick()
        compose.onNodeWithText("ask Kavia now").assertExists()
    }

    @Test fun `an old line that does nothing does not block other saves`() {
        var saved: List<String>? = null
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { DictionaryEditorDialog(listOf("now | not"), { saved = it }, {}) } }
        compose.onNodeWithText("now | not").performTextReplacement("now | not\nKavya | Kavia")
        compose.onNodeWithText(compose.activity.getString(R.string.save)).performClick()
        assertEquals(listOf("now | not", "Kavya | Kavia"), saved)
    }

    @Test fun `the editor refuses a spelling that drops a negation and saves once it is gone`() {
        var saved: List<String>? = null
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { DictionaryEditorDialog(listOf("now"), { saved = it }, {}) } }
        compose.onNodeWithText("now").performTextReplacement("now | not")
        compose.onNodeWithText(compose.activity.getString(R.string.save)).performClick()
        compose.onNodeWithTag("dictionary-problem").assertExists()
        assertNull(saved)
        compose.onNodeWithText("now | not").performTextReplacement("now | naw")
        compose.onNodeWithText(compose.activity.getString(R.string.save)).performClick()
        assertEquals(listOf("now | naw"), saved)
    }
}
