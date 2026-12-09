package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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

/**
 * The one "Learn more" row: the Recorder's three help lines and the Notes list's help line each show one muted sentence, with the detail behind a
 * "Learn more" row that opens in place, announces expanded or collapsed, and keeps its own state across a recreate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OneLearnMoreTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel

    private class Mic : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) {}
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "olm-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello.", language = "en") }, { route }, { true })
    }

    private fun recorder(tester: StateRestorationTester? = null) {
        val content: @androidx.compose.runtime.Composable () -> Unit = { BabbleFlowTheme(false) { StudioScreen(c, c.appPrefs(), history, studio, true, {}, {}) } }
        if (tester != null) tester.setContent(content) else compose.setContent(content)
        compose.waitForIdle()
    }
    private fun notes(tester: StateRestorationTester? = null) {
        val note = TranscriptEntry(id = "n1", createdAt = System.currentTimeMillis() - 1_000, text = "words of n1")
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            BabbleFlowTheme(false) { HistoryScreen(c, c.appPrefs(), history, listOf(note), WeeklyScorecard(), false, "", {}) }
        }
        if (tester != null) tester.setContent(content) else compose.setContent(content)
        compose.waitForIdle()
    }

    private fun rows() = compose.onAllNodesWithText(c.getString(R.string.learn_more))
    private fun stateOf(i: Int) = rows()[i].fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
    private fun text(id: Int) = c.getString(id)

    @Test fun `the Recorder closed shows each summary and no detail`() {
        recorder()
        rows().assertCountEquals(2)
        listOf(R.string.l10n_st_encrypted_on_phone, R.string.l10n_st_recording_continues).forEach { compose.onNodeWithText(text(it)).assertExists() }
        listOf(R.string.studio_private_temporary, R.string.l10n_st_recording_continues_body).forEach { compose.onNodeWithText(text(it)).assertDoesNotExist() }
        (0..1).forEach { assertEquals(text(R.string.state_collapsed), stateOf(it)) }
    }

    @Test fun `on the Recorder a tap opens that row only, it announces expanded and keeps saying Learn more`() {
        recorder()
        rows()[0].performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.studio_private_temporary)).assertExists()
        assertEquals(text(R.string.state_expanded), stateOf(0))
        assertEquals(text(R.string.state_collapsed), stateOf(1))
        compose.onNodeWithText(text(R.string.l10n_st_recording_continues_body)).assertDoesNotExist()
        rows()[0].assertHasClickAction()
        assertEquals(androidx.compose.ui.semantics.Role.Button, rows()[0].fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        rows()[0].performClick()
        compose.onNodeWithText(text(R.string.studio_private_temporary)).assertDoesNotExist()
        assertEquals(text(R.string.state_collapsed), stateOf(0))
    }

    @Test fun `Recorder with history off shows its own sentence and detail`() {
        c.appPrefs().edit().putBoolean("save_history", false).commit()
        recorder()
        compose.onNodeWithText(text(R.string.l10n_st_history_paused)).assertExists()
        compose.onNodeWithText(text(R.string.l10n_st_encrypted_on_phone)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.l10n_st_history_paused_body)).assertDoesNotExist()
        rows()[0].performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.l10n_st_history_paused_body)).assertExists()
    }

    @Test fun `on the Recorder an open row stays open and the others stay closed after a recreate`() {
        val tester = StateRestorationTester(compose)
        recorder(tester)
        rows()[1].performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.l10n_st_recording_continues_body)).assertExists()
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.l10n_st_recording_continues_body)).assertExists()
        assertEquals(text(R.string.state_expanded), stateOf(1))
        assertEquals(text(R.string.state_collapsed), stateOf(0))
        compose.onNodeWithText(text(R.string.studio_private_temporary)).assertDoesNotExist()
    }

    @Test fun `Notes closed shows the summary and not the detail`() {
        notes()
        rows().assertCountEquals(1)
        compose.onNodeWithText(text(R.string.history_learn_summary)).assertExists()
        compose.onNodeWithText(text(R.string.history_learn_detail)).assertDoesNotExist()
        assertEquals(text(R.string.state_collapsed), stateOf(0))
    }

    @Test fun `on Notes a tap opens the detail, the row announces expanded, and it survives a recreate`() {
        val tester = StateRestorationTester(compose)
        notes(tester)
        rows()[0].performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.history_learn_detail)).assertExists()
        assertEquals(text(R.string.state_expanded), stateOf(0))
        tester.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.history_learn_detail)).assertExists()
        assertEquals(text(R.string.state_expanded), stateOf(0))
    }
}
