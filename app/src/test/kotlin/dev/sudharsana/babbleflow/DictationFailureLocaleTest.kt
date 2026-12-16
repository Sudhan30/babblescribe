package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationFailureLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test @Config(qualifiers = "ru") fun `every FailureKind, low-storage, model and mic constant maps to Russian in UserText`() {
        val c = RuntimeEnvironment.getApplication()
        val items = FailureKind.entries.map { Problems.speech(it) } + listOf(
            Problems.speech(null),
            Problems.MODEL_MISSING,
            Problems.MODEL_NOT_CHOSEN,
            Problems.LOW_STORAGE_START,
            Problems.LOW_STORAGE_DURING,
            Problems.LOW_STORAGE_EMPTY,
            Problems.LOW_STORAGE_DURING_PRIVATE,
            Problems.LOW_STORAGE_SAVE,
            Problems.LOW_STORAGE_SAVE_PRIVATE,
            "Microphone unavailable",
        )
        for (english in items) {
            val localized = userText(c, english)
            assertNotEquals("Still English in ru: $english", english, localized)
        }
        assertEquals(c.getString(R.string.problem_speech_offline), userText(c, Problems.speech(FailureKind.OFFLINE)))
    }

    @Test @Config(qualifiers = "ru-w412dp-h892dp-xhdpi") fun `StudioScreen in Russian shows localized OFFLINE failure`() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "ru-offline-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, "")
        c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        val mic = StudioUiTest.Mic()
        val studio = StudioViewModel(
            c, history, { mic },
            StudioSpeechProcessor { _, _ -> throw UserFacing(Problems.speech(FailureKind.OFFLINE)) },
            { route }, { true },
        )
        compose.setContent {
            BabbleFlowTheme {
                StudioScreen(c, c.appPrefs(), history, studio, true, {}, {})
            }
        }
        compose.onNodeWithContentDescription(c.getString(R.string.l10n_st_orb_start)).performScrollTo().performClick()
        compose.waitUntilIdling(5_000) { studio.state.value.phase == StudioPhase.RECORDING }
        compose.onNodeWithContentDescription(c.getString(R.string.l10n_st_orb_stop)).performScrollTo().performClick()
        compose.waitUntilIdling(5_000) { studio.state.value.phase == StudioPhase.ERROR }
        compose.onNodeWithText(c.getString(R.string.problem_speech_offline)).assertIsDisplayed()
        TranscriptRepository.resetForTest()
    }

    @Test @Config(qualifiers = "ru-w412dp-h892dp-xhdpi") fun `VoiceKeyboardPanel in Russian localizes StatusId LITERAL`() {
        val c = compose.activity
        compose.setContent {
            BabbleFlowTheme {
                VoiceKeyboardPanel(
                    ui = PanelUi(
                        mode = PanelMode.RESULT,
                        status = StatusId.LITERAL,
                        literal = Problems.speech(FailureKind.OFFLINE),
                        icon = PillKind.ERROR,
                    ),
                    actions = PanelActions(),
                )
            }
        }
        compose.onNodeWithText(c.getString(R.string.problem_speech_offline)).assertIsDisplayed()
    }
}
