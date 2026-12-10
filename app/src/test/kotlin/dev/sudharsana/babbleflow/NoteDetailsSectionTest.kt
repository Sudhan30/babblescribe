package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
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
 * The note page ends with one section, Details, that starts closed. The two technical cards (how the note was transcribed, and the recognition facts)
 * sit inside it with the content they always had. The row is one button for TalkBack and reads out whether it is open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteDetailsSectionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
    }

    private fun show(note: TranscriptEntry) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nd-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "ndv-${UUID.randomUUID()}.db"), cipher))
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, {}) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        // The page's own reads land from an IO thread and move what is under the title; tap after they have.
        compose.awaitNotePageSettled()
    }

    private val traced = TranscriptEntry(
        id = "n", text = "Remember to send the report on Friday.", original = "remember to send the report on friday", title = "Report",
        provider = "OpenRouter", model = "google/gemini-3.5-transcribe", languages = setOf("en"),
        speechSteps = listOf(SpeechStepRow(1, 1, "OpenRouter", "google/gemini-3.5-transcribe", SpeechStepRow.OK, null, null, 1600, 42000, false)),
    )

    private fun row() = compose.onNode(hasText("Details") and hasClickAction())
    private fun stateOf() = row().fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    @Test fun `the page starts with the technical content hidden and one Details row that says Collapsed`() {
        show(traced)
        compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("How this was transcribed", ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Recognition", ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Show original").assertCountEquals(0)
        compose.onAllNodes(hasText("Details")).assertCountEquals(1)
        row().performScrollTo().assertIsDisplayed()
        assertEquals(app.getString(R.string.state_collapsed), stateOf())
        assertEquals(Role.Button, row().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
    }

    @Test fun `opening the row shows both cards with their content and says Expanded, and closing hides them again`() {
        show(traced)
        row().performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(app.getString(R.string.state_expanded), stateOf())
        compose.onNodeWithText("How this was transcribed", ignoreCase = true).assertExists()
        compose.onNodeWithText("Recognition", ignoreCase = true).assertExists()
        compose.onNodeWithText("Part 1", substring = true).assertExists()
        compose.onNodeWithText("OpenRouter").assertExists()
        compose.onNodeWithText("Show original").assertExists()
        row().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        assertEquals(app.getString(R.string.state_collapsed), stateOf())
        compose.onAllNodesWithText("Show original").assertCountEquals(0)
    }

    @Test fun `a note with no recorded steps still has the row, and only the recognition card inside it`() {
        show(traced.copy(speechSteps = emptyList()))
        compose.onAllNodes(hasText("Details")).assertCountEquals(1)
        row().performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Show original").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("Recognition", ignoreCase = true).assertExists()
    }

    @Test fun `the row is the last thing on the page, under the text, and its touch area is at least 48dp`() {
        show(traced)
        val details = row().performScrollTo().fetchSemanticsNode()
        val text = compose.onNodeWithTag("transcript-text").fetchSemanticsNode()
        assertTrue("Details sits under the text", details.positionInRoot.y >= text.positionInRoot.y + text.size.height)
        assertTrue("the Details row is at least 48dp tall (${details.touchBoundsInRoot.height} px)", details.touchBoundsInRoot.height >= 48 * app.resources.displayMetrics.density - 1f)
    }

    @Test fun `opening and closing the row changes nothing in the note`() {
        show(traced)
        row().performScrollTo().performClick()
        row().performClick()
        compose.onNodeWithTag("transcript-text").assertTextContains("Remember to send the report on Friday.")
    }
}
