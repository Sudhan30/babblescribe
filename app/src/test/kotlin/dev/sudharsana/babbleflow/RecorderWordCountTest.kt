package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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

/** The word count over the Recorder's result is in the phone's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderWordCountTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        compose.activity.appPrefs().edit().clear().commit()
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test fun `the word count follows the phone's language`() {
        val c = compose.activity
        val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> AesHistoryCipher { key } }
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "wc-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(c, "wcv-${UUID.randomUUID()}.db"), cipher))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        val studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
        compose.setContent { BabbleFlowTheme(false) { StudioScreen(c, c.appPrefs(), history, studio, true, {}, {}) } }
        compose.runOnIdle { studio.start() }
        compose.runOnIdle { studio.stop() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        compose.waitUntilIdling { compose.onAllNodesWithText("2 palabras").fetchSemanticsNodes().isNotEmpty() }
    }
}
