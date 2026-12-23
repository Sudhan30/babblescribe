package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** After a failed Custom polish on a saved take, Retry polishing on the Recorder is the only way to that result, so a new take asks first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CustomPolishRetryGateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    private fun failedPolish(style: PolishStyle): StudioViewModel {
        shadowOf(app.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "cp-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        app.saveConnection(profile, ""); app.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig(), automaticCleanup = DictationCleanupRoute(style = style, onPhone = true))
        val studio = StudioViewModel(StudioController(app, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("um hello world", language = "en") }, { route }, { true },
            DictationCleaner { doc, _, _, _, _ -> DictationCleanupResult(doc.preview(true), "raw_fallback", "Nothing came back") }), true)
        compose.runOnIdle { studio.start() }
        compose.runOnIdle { studio.stop() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        assertNotNull(studio.state.value.entryId); assertTrue(studio.state.value.cleanupRetry)
        return studio
    }

    @Test fun `a failed Custom polish on a saved take asks before a new take, and says what is true`() {
        val studio = failedPolish(PolishStyle(PolishStyles.CUSTOM, "Make it short"))
        val gate = QuickTakeGate()
        assertFalse(gate.guard(studio.state.value) { true })
        compose.setContent { BabbleFlowTheme(false) { QuickTakeGateDialog(gate) {} } }
        compose.onNodeWithText(app.getString(R.string.l10n_fin_a_polish_unavailable)).assertExists()
        assertTrue(compose.onAllNodesWithText(app.getString(R.string.l10n_su_q_body)).fetchSemanticsNodes().isEmpty())
    }

    @Test fun `a failed Light polish on a saved take does not ask`() {
        assertFalse(failedPolish(PolishStyle(PolishStyles.LIGHT)).state.value.holdsUnsavedText)
    }
}
