package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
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
 * The note screens and the recorder bar banner show the phone's language, never an exception's own text and never fixed English.
 * Everything runs in French, so a string that falls back to English fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoRawMessagesOnNoteScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nr-h-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "nr-v-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "nr-${UUID.randomUUID()}"), cipher)
    }
    @After fun cleanup() { VoiceRecordingStore.resetForTest(); store.root.deleteRecursively() }

    private fun text(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun english(id: Int): String {
        val c = android.content.res.Configuration(app.resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
        return app.createConfigurationContext(c).getString(id)
    }

    @Test fun `the test runs in French, where the resources differ from English`() {
        assertNotEquals(english(R.string.recordings_action_failed), app.getString(R.string.recordings_action_failed))
        assertNotEquals(english(R.string.settings_writing_check), app.getString(R.string.settings_writing_check))
        assertNotEquals(english(R.string.studio_rerun_same), app.getString(R.string.studio_rerun_same))
    }

    @Test fun `a failing audio action says the French fallback and never the exception's own words`() {
        // A recording the store has no files for: exporting it throws from inside the store, with a message of its own.
        val missing = VoiceRecording(id = "missing-take", createdAt = 1L, sampleRate = 16000, status = "complete")
        val raw = runCatching { store.get(missing.id) }.exceptionOrNull()?.message
        assertFalse("the exception carries a message of its own", raw.isNullOrBlank())
        val target = android.net.Uri.fromFile(File(app.cacheDir, "nr-out-${UUID.randomUUID()}.wav"))
        // Answers the Save as dialog at once, as if the person picked a file.
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                @Suppress("UNCHECKED_CAST") dispatchResult(requestCode, target as O)
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        compose.setContent {
            BabbleFlowTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    AudioOnlyDetail(app, missing, RowState.NOT_TRANSCRIBED, null, {}, {})
                }
            }
        }
        compose.onNodeWithText(app.getString(R.string.notes_audio_export)).performScrollTo().performClick()
        val failed = app.getString(R.string.recordings_action_failed)
        compose.waitUntilIdling { compose.onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(failed).assertExists()
        assertTrue("the exception's text is not on the screen", compose.onAllNodesWithText(raw!!, substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun `the bar banner shows a known controller message in French`() {
        val state = StudioState(phase = StudioPhase.ERROR, source = "studio", sessionId = "s1", message = StudioController.RERUN_SAME_MESSAGE, retry = true)
        compose.setContent { BabbleFlowTheme { BottomBar(Routes.HOME, state, {}, { false }, {}, {}) } }
        compose.waitForIdle()
        assertEquals(app.getString(R.string.studio_rerun_same), text("bar-banner-text"))
    }

    @Test fun `the bar banner shows a message the app does not know as it is, and the processing fallback in French`() {
        val own = "Groq says: model not found"
        var state by androidx.compose.runtime.mutableStateOf(StudioState(phase = StudioPhase.ERROR, source = "studio", sessionId = "s2", message = own, retry = true))
        compose.setContent { BabbleFlowTheme { BottomBar(Routes.HOME, state, {}, { false }, {}, {}) } }
        compose.waitForIdle()
        assertEquals(own, text("bar-banner-text"))
        state = StudioState(phase = StudioPhase.PROCESSING, source = "studio", sessionId = "s3", message = "")
        compose.waitForIdle()
        assertEquals(app.getString(R.string.bar_banner_processing), text("bar-banner-text"))
    }

    @Test fun `a writing choice that cannot be saved shows the French fixed text and not the exception's words`() {
        val connection = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        app.saveConnection(connection, "")
        val note = TranscriptEntry(id = "n", text = "Treffen um 11 Uhr am Freitag.", original = "Treffen um 11 Uhr am Freitag.", title = "Mine", reportedLanguage = "de")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
        val messages = mutableListOf<String>()
        PolishedIn.saveTabs(app.appPrefs(), listOf("en"))
        compose.setContent { BabbleFlowTheme { PolishedInTabs(app, repo, note.id, note.text, note.text, false, {}, {}, { messages += it }) } }
        // The tab takes a tap only once the row has read the note; a tap before that is dropped.
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tab-lang-en") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tab-lang-en").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-offer-change").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-offer-change").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("OpenRouter", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("OpenRouter", substring = true).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("step-sheet").fetchSemanticsNodes().isNotEmpty() }
        // The connection is removed while the model question is open: saving then fails with the app's own English sentence.
        Connections.remove(app, Connections.all(app).first { it.id == "or" })
        assertEquals("This connection no longer exists", runCatching { WritingChoices.save(app, WritingChoice(1, "or", "m")) }.exceptionOrNull()?.message)
        compose.onNodeWithText(app.getString(R.string.l10n_su_w_use_model)).performClick()
        compose.waitUntilIdling { messages.isNotEmpty() }
        assertEquals(listOf(app.getString(R.string.settings_writing_check)), messages)
    }

    @Test fun `the writing choice reason the app translates shows in French and any other failure shows the fixed text`() {
        assertEquals(app.getString(R.string.step_err_choose_model), writingSaveProblem(app, IllegalArgumentException(WritingChoice.CHOOSE_MODEL)))
        assertNotEquals(WritingChoice.CHOOSE_MODEL, writingSaveProblem(app, IllegalArgumentException(WritingChoice.CHOOSE_MODEL)))
        assertEquals(app.getString(R.string.settings_writing_check), writingSaveProblem(app, IllegalArgumentException("This connection cannot write text")))
        assertEquals(app.getString(R.string.settings_writing_check), writingSaveProblem(app, java.io.IOException("disk is full")))
    }
}
