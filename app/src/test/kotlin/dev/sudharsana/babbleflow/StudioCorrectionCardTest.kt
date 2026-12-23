package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/** ADR-010 BW-007 H13 in the Recorder: the card after Save edits, with the same guards as the note screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioCorrectionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var versionStore: NoteVersions
    private lateinit var studio: StudioViewModel
    private val spoken = "My address is 12 Rosewud Lane Springfield"
    private val fixed = "My address is 12 Rosewood Lane Springfield"
    private val originalExpansions = CorrectionOffers.expansionSource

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
        versionStore = NoteVersions(NoteVersionDatabase(c, "scv-${UUID.randomUUID()}.db"), AesHistoryCipher { key })
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "sc-${UUID.randomUUID()}.db"), AesHistoryCipher { key }), null, versionStore)
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true })
    }
    @After fun restore() { CorrectionOffers.expansionSource = originalExpansions }

    private fun recordAndFix() {
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { BabbleFlowApp(compose.activity, "studio", history, studio) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        compose.onNodeWithTag("result-text").performTextReplacement(fixed)
        // A take is saved as it finishes, so the edit is saved with Save edits.
        compose.waitUntilIdling { studio.state.value.entryId != null }
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Changes saved", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    @Test fun `Save changes keeps words saved on the note page since, and otherwise updates one edit`() {
        CorrectionOffers.expansionSource = { emptyList() }
        recordAndFix()
        val id = studio.state.value.entryId!!
        fun versions() = kotlinx.coroutines.runBlocking { history.versionsOf(id) }.map { it.text }
        fun saveOnRecorder(words: String) {
            compose.onNodeWithTag("result-text").performScrollTo().performTextReplacement(words)
            compose.onNodeWithText("Save changes").performScrollTo().performClick()
            compose.waitUntilIdling { words in versions() && studio.state.value.text?.text == words }
        }
        // The next save merges into the newest row, so the first recognition is moved back: it can then never be listed after the edit.
        val epoch = history.policy().epoch
        versionStore.list(id, epoch).single { it.baseline }.let { versionStore.put(it.copy(createdAt = it.createdAt - 60_000L), epoch, setOf(it.id)) }
        saveOnRecorder("A second fix")
        assertEquals(listOf(spoken, "A second fix").sorted(), versions().sorted())
        kotlinx.coroutines.runBlocking { history.update(id, "Words saved on the note page", "", false, "note") }
        saveOnRecorder("A third fix")
        assertTrue(versions().toString(), "Words saved on the note page" in versions())
    }
    @Test fun `Save changes on the Recorder never files a fix under a language tab whose text equals the original`() {
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { BabbleFlowApp(compose.activity, "studio", history, studio) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
        val id = studio.state.value.entryId!!
        fun versions() = kotlinx.coroutines.runBlocking { history.versionsOf(id) }
        // On the note page, the English tab answered with the same words, and it is the version in use.
        kotlinx.coroutines.runBlocking {
            val now = history.entry(id)!!
            history.keepRewrite(id, now.text, "polished_in_en", "m", NoteLabels.hash(now.text), NoteLabels.hash(now.original), history.policy().epoch)!!
        }
        compose.onNodeWithTag("result-text").performScrollTo().performTextReplacement(fixed)
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntilIdling { versions().any { it.text == fixed } }
        val edit = versions().first { it.text == fixed }
        assertEquals(VersionKind.EDIT, edit.kind); assertNull(edit.style)
        assertEquals(listOf(spoken), versions().filter { it.style == "polished_in_en" }.map { it.text })
    }
    @Test fun `a typed fix then Save edits shows the card`() {
        CorrectionOffers.expansionSource = { emptyList() }
        recordAndFix()
        compose.waitUntilIdling { compose.onAllNodesWithTag("correction-card").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("correction-term-0").assertTextEquals("Rosewood")
    }
    @Test fun `a fix inside a stored snippet's text shows no card`() {
        CorrectionOffers.expansionSource = { listOf("12 Rosewood Lane\nSpringfield") }
        recordAndFix()
        compose.onAllNodesWithTag("correction-card").assertCountEquals(0)
    }
}
