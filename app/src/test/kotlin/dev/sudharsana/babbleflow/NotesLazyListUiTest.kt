package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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

/** The Notes page is a lazy list: long lists scroll to the end, compose only what is near the screen, and keep their place when a row changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesLazyListUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private val now = System.currentTimeMillis()
    private var entries by mutableStateOf<List<TranscriptEntry>>(emptyList())

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nll-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    /** Newest first by index: n0 is the newest, spread one per hour so the list has many day headings. */
    private fun notes(count: Int) = List(count) { TranscriptEntry(id = "n$it", createdAt = now - it * 3_600_000L, text = "words of n$it", pinned = it == 1) }
    private fun show() {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, entries, WeeklyScorecard(), false, "", {}) } }
        compose.waitForIdle()
    }
    private fun description(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
    private fun list() = compose.onNode(hasScrollAction())
    private fun composedRows() = compose.onAllNodes(hasTestTag("transcript-"), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun hasTestTag(prefix: String) =
        SemanticsMatcher("tag starts with $prefix") { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true }

    @Test fun `a 500 row list scrolls to its last row`() {
        entries = notes(500)
        show()
        list().performScrollToNode(hasTestTag("transcript-n499"))
        compose.onNodeWithTag("transcript-n499").assertIsDisplayed()
        compose.onNodeWithText("Notes are encrypted on this phone.").assertExists()
    }

    @Test fun `the pinned group and day headings show, and each row is drawn`() {
        entries = notes(5)
        show()
        // The Pinned filter chip carries the same word, so the heading is the node that is not the chip.
        compose.onAllNodesWithText("Pinned").filter(!hasTestTag("notes-filter-pinned")).assertCountEquals(1)
        compose.onNodeWithText("Today").assertExists()
        for (i in 0 until 5) compose.onNodeWithTag("transcript-n$i").assertExists()
    }

    @Test fun `pinned and plain note rows keep their TalkBack descriptions`() {
        entries = notes(3)
        show()
        assertEquals("words of n1. Pinned", description("transcript-n1"))
        assertEquals("words of n0", description("transcript-n0"))
    }

    @Test fun `2000 rows compose only the rows near the screen and the first frame is quick`() {
        entries = notes(2_000)
        // CPU time of the test thread, which composes and measures the screen: a wall clock also counts GC pauses and waits for a core.
        val start = threadCpuNanos()
        show()
        compose.onNodeWithTag("transcript-n0").assertExists()
        val ms = (threadCpuNanos() - start) / 1_000_000
        val composed = composedRows()
        println("NotesLazyListUiTest: 2000 rows first composition ms=$ms composed rows=$composed")
        assertTrue("composed $composed of 2000 rows", composed in 1..60)
        // A generous CPU time gate: the same screen with a plain Column composed every row and took many seconds on this runner.
        assertTrue("first composition took $ms ms", ms < 8_000)
    }

    @Test fun `scroll position survives a row update`() {
        entries = notes(500)
        show()
        list().performScrollToNode(hasTestTag("transcript-n300"))
        compose.onNodeWithTag("transcript-n300").assertIsDisplayed()
        entries = entries.map { if (it.id == "n300") it.copy(title = "Renamed") else it } + TranscriptEntry(id = "oldest", createdAt = 1, text = "oldest")
        compose.waitForIdle()
        compose.onNodeWithTag("transcript-n300").assertIsDisplayed()
        compose.onNodeWithText("Renamed").assertIsDisplayed()
        compose.onAllNodesWithTag("transcript-n0").assertCountEquals(0)
    }

    @Test fun `a note added above the viewport does not move the rows the user is reading`() {
        entries = notes(500)
        show()
        list().performScrollToNode(hasTestTag("transcript-n300"))
        entries = listOf(TranscriptEntry(id = "fresh", createdAt = now + 1_000, text = "fresh")) + entries
        compose.waitForIdle()
        compose.onNodeWithTag("transcript-n300").assertIsDisplayed()
    }
}
