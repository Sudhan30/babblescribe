package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The note page reads the recorder it is given, not only the process wide one. Mid take the Private session switch is already spent
 * (privateSession=false) and only the take's own flag (takePrivate) is set. The title button and the Tools chips must still go off for a cloud
 * connection. The recorder here is deliberately NOT installed in [RecordingRuntime], so the readers that look there cannot cover for the page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotePagePrivateTakeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val mic = StudioViewModelTest.FakeMic()
    private val pending = CompletableDeferred<StudioText>()
    private lateinit var repo: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private lateinit var note: TranscriptEntry

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "npt-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "npv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(id = "n", text = "We need to pay the rent and fix the tap.", original = "We need to pay the rent and fix the tap.", title = "", reportedLanguage = "en")
        runBlocking { repo.save(note, repo.policy()) }
        val controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> pending.await() },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", "whisper-large-v3", "auto", true, allowNoKey = true)) }, { true })
        studio = StudioViewModel(controller, true)
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, {}, controller = studio) } }
        compose.awaitNotePageSettled()
    }
    @After fun teardown() { pending.complete(StudioText("x")); studio.cancel() }

    /** A private take whose audio is captured: the switch is spent and the take keeps its own flag. */
    private fun privateTakeInFlight() {
        studio.privateSession(true); studio.start()
        mic.finish(CapturedAudio(TestPcm.speech1s()))
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.PROCESSING }
        val s = studio.state.value
        assertFalse(s.privateSession); assertTrue(s.takePrivate)
    }

    @Test fun `the title button goes away mid private take although the switch is spent`() {
        compose.waitUntilIdling { runCatching { compose.onNodeWithTag("suggest-title").assertIsEnabled() }.isSuccess }
        privateTakeInFlight()
        compose.waitUntilIdling { compose.onAllNodesWithTag("suggest-title").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun `the Tools chips go off mid private take although the switch is spent`() {
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-light") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        privateTakeInFlight()
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-light") and isEnabled()).fetchSemanticsNodes().isEmpty() }
    }
}
