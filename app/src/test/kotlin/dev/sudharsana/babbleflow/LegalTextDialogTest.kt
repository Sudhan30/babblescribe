package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The 2.25 MB third party notice must open without freezing the screen: read off the main thread, shown in a lazy list, never as one Text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegalTextDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val rowTag = "legal-row-litertlm-THIRD_PARTY_NOTICE.txt"

    @Test fun `the chunks hold the whole file and no chunk is large`() {
        val whole = readLegalAsset(compose.activity, LITERTLM_NOTICE_ASSET)
        val started = System.nanoTime()
        val chunks = readLegalChunks(compose.activity, LITERTLM_NOTICE_ASSET)
        println("LegalTextDialogTest read and chunked the notice in ${(System.nanoTime() - started) / 1_000_000} ms")
        assertTrue("expected thousands of chunks, got ${chunks.size}", chunks.size > 1_000)
        val longest = chunks.maxOf { it.length }
        assertTrue("longest chunk is $longest characters", longest < 20_000)
        // Reading by line drops only the line break kinds; every other character is there.
        assertEquals(whole.replace("\r\n", "\n").replace("\r", "\n").trimEnd('\n'), chunks.joinToString("\n"))
    }

    @Test fun `the dialog reads the file on the IO dispatcher`() {
        val source = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }.resolve("dev/sudharsana/babbleflow/LegalTextDialog.kt").readText()
        assertTrue(source.contains("withContext(Dispatchers.IO) { readLegalChunks("))
    }

    @Test fun `an unreadable asset gives the unavailable line`() {
        assertEquals(listOf("Licence text unavailable."), readLegalChunks(compose.activity, "legal/licenses/does-not-exist.txt"))
    }

    @Test fun `opening the notice row shows a lazy list of chunks, not one node holding the file`() {
        compose.setContent { BabbleFlowTheme(false) { LicencesScreen(compose.activity) } }
        compose.onNodeWithTag(rowTag).performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("legal-text-list").fetchSemanticsNodes().isNotEmpty() }
        val list = compose.onNodeWithTag("legal-text-list")
        // A lazy list reports its full item count but composes only the ones in view.
        val total = list.fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.CollectionInfo)?.rowCount ?: -1
        assertTrue("the list should report every chunk, got $total", total > 1_000)
        val composed = list.onChildren().fetchSemanticsNodes()
        val lengths = composed.mapNotNull { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString("") { t -> t.text }?.length }
        val biggest = lengths.maxOrNull() ?: 0
        println("LegalTextDialogTest measured: $total chunks, ${composed.size} composed, biggest node $biggest characters")
        assertTrue("no single node may hold the file, the biggest holds $biggest characters", biggest in 1 until 20_000)
        assertTrue("only the items in view are composed, found ${composed.size} of $total", composed.size < 40)
        // Scrolling to the end composes the last chunk and drops the first.
        list.performScrollToIndex(total - 1)
        compose.waitForIdle()
        val all = readLegalChunks(compose.activity, LITERTLM_NOTICE_ASSET)
        val lastStart = all.last().lines().first { it.isNotBlank() }.trim().take(40)
        val firstStart = all.first().lines().first { it.isNotBlank() }.trim().take(40)
        assertEquals("Abseil", firstStart)
        assertTrue("the last chunk should be composed after scrolling to the end", compose.onAllNodesWithText(lastStart, substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("the first chunk should be gone after scrolling to the end", compose.onAllNodesWithText(firstStart, substring = true).fetchSemanticsNodes().isEmpty())
    }
}
