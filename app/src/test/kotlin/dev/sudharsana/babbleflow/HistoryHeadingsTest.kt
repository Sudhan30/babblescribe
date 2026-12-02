package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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

/** History shows labelled groups and no bare number. The match line appears only while a search is typed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryHeadingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private val now = System.currentTimeMillis()
    private val notes = listOf(
        TranscriptEntry(id = "a", createdAt = now - 1_000, text = "alpha plan for the week"),
        TranscriptEntry(id = "b", createdAt = now - 2_000, text = "alpha budget notes"),
        TranscriptEntry(id = "c", createdAt = now - 3_000, text = "dentist reminder", pinned = true),
    )

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "hh-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        compose.setContent {
            BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, notes, WeeklyScorecard(), false, "", {}) }
        }
        compose.waitForIdle()
    }

    private fun texts(): List<String> =
        compose.onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null })
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    @Test fun noBareNumberAndNoPinnedTab() {
        assertTrue("a text node is only digits: ${texts()}", texts().none { it.trim().matches(Regex("\\d+")) })
        compose.onNodeWithText("All notes").assertDoesNotExist()
        compose.onNodeWithTag("history-match-count").assertDoesNotExist()
    }

    @Test fun pinnedAndDayLabelsAreHeadings() {
        val headings = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }
        assertTrue(headings.toString(), "Pinned" in headings && "Today" in headings)
    }

    @Test fun matchLineAppearsOnlyDuringSearch() {
        compose.onNode(hasSetTextAction()).performTextInput("alpha")
        compose.waitForIdle()
        compose.onNodeWithTag("history-match-count").assertTextEquals("2 notes match")
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.waitForIdle()
        compose.onNodeWithTag("history-match-count").assertDoesNotExist()
    }

    @Test fun noMatchesSaysSo() {
        compose.onNode(hasSetTextAction()).performTextInput("zzz")
        compose.waitForIdle()
        // The search result arrives after the text change, not with it.
        compose.waitUntilIdling { compose.onAllNodesWithText("No notes match your search.").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No notes match your search.").assertExists()
        compose.onNodeWithTag("history-match-count").assertDoesNotExist()
    }
}
