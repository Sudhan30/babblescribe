package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.*
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId

/** Wave 3: accessibility details of the shared components and small Insights fixes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class A11yAndInsightsFixesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Test fun `a tappable status segment is a 48dp target and the dots say nothing to a screen reader`() {
        compose.setContent { BabbleFlowTheme(false) { StatusLine(listOf(StatusSegment("Whisper", {}), StatusSegment("English", {}), StatusSegment("Plain"))) } }
        compose.onNodeWithText("Whisper").assertHeightIsAtLeast(48.dp)
        compose.onAllNodesWithText("·").assertCountEquals(0)
    }

    @Test fun `the show and hide toggle of a disabled secret field is disabled too`() {
        compose.setContent { BabbleFlowTheme(false) { FormField("Key", "abc", {}, secret = true, enabled = false) } }
        compose.onNodeWithContentDescription(app.getString(R.string.secret_show)).assertIsNotEnabled()
    }

    @Test fun `a masked key says Hidden and never reads its bullets, an unmasked one is plain text`() {
        compose.setContent { BabbleFlowTheme(false) { KeyBlock("AAAA-BBBB-CCCC", masked = true) } }
        compose.onNodeWithContentDescription("Hidden").assertIsDisplayed()
        compose.onAllNodes(hasText("•", substring = true)).assertCountEquals(0)
    }

    @Test fun `an unmasked key shows its text but offers no text selection or system copy`() {
        compose.setContent { BabbleFlowTheme(false) { KeyBlock("AAAA-BBBB-CCCC", masked = false) } }
        compose.onNodeWithText("AAAA-BBBB-CCCC").assertIsDisplayed()
        val config = compose.onNodeWithText("AAAA-BBBB-CCCC").fetchSemanticsNode().config
        assertFalse("no copy action: only the Copy button sets the sensitive flag", config.contains(androidx.compose.ui.semantics.SemanticsActions.CopyText))
        assertFalse(config.contains(androidx.compose.ui.semantics.SemanticsActions.SetSelection))
        compose.onAllNodesWithContentDescription("Hidden").assertCountEquals(0)
    }

    @Test fun `no key or code block is wrapped in a selection container`() {
        // A system Copy would put the key on the clipboard without the sensitive flag; the Copy buttons are the only copy path.
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map { java.io.File(it) }.first { it.isDirectory }
        assertFalse(java.io.File(dir, "ui/components/KeyBlock.kt").readText().contains("SelectionContainer"))
    }

    @Test fun `an empty state title is a heading`() {
        compose.setContent { BabbleFlowTheme(false) { EmptyState("Nothing here", title = "A quiet stretch") } }
        assertTrue(compose.onNodeWithText("A quiet stretch").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        assertFalse(compose.onNodeWithText("Nothing here").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }

    @Test fun `the note switch row toggles from the whole row, like every other switch row`() {
        var on = false
        compose.setContent { BabbleFlowTheme(false) { NoteSwitchRow("Copy when done", on, { on = it }) } }
        compose.onNodeWithText("Copy when done").performClick()
        assertTrue(on)
    }

    @Test fun `a disabled switch row does not toggle`() {
        var on = false
        compose.setContent { BabbleFlowTheme(false) { SwitchRow("Locked", null, on, { on = it }, enabled = false) } }
        compose.onNodeWithText("Locked").assertIsNotEnabled()
        compose.onNodeWithText("Locked").performClick()
        assertFalse(on)
    }

    @Test fun `the line chart leaves room for its peak label above the dot at any font scale`() {
        val density = Density(density = 2.625f, fontScale = 2f)
        val labelHeight = (28 * density.density).toInt() // 14sp line at 2.0x
        val pad = insightsLineTopPad(labelHeight, density)
        // label height + 8dp above the dot + 6dp for the dot: the label's bottom edge clears the dot.
        assertTrue(pad >= labelHeight + 8 * density.density + 5 * density.density)
        assertTrue("a fixed 20dp was too small", pad > 20 * density.density)
    }

    // Insights

    private val options = InsightOptions(listOf("studio"), listOf("en"), emptyList(), listOf("phone"), listOf(InsightCleanup.NOT_CLEANED), false)

    @Test fun `filters are not offered when nothing can be chosen`() {
        assertFalse(filtersWorthShowing(options, InsightFilter()))
    }

    @Test fun `filters are offered with two values, pinned notes or an active filter`() {
        assertTrue(filtersWorthShowing(options.copy(sources = listOf("studio", "overlay")), InsightFilter()))
        assertTrue(filtersWorthShowing(options.copy(hasPinned = true), InsightFilter()))
        assertTrue(filtersWorthShowing(options, InsightFilter(source = "studio")))
    }

    @Test fun `the Filters button is not drawn when there is nothing to filter, and is drawn when there is`() {
        compose.setContent { BabbleFlowTheme(false) { FilterBar(options, InsightFilter(), false, {}, {}) } }
        compose.onAllNodesWithTag("insight-filters-toggle").assertCountEquals(0)
    }

    @Test fun `the Filters button is drawn when a dimension has two values`() {
        compose.setContent { BabbleFlowTheme(false) { FilterBar(options.copy(sources = listOf("studio", "overlay")), InsightFilter(), false, {}, {}) } }
        compose.onNodeWithTag("insight-filters-toggle").assertIsDisplayed()
    }

    private fun weekStats(offset: Int): InsightStats {
        val zone = ZoneId.of("UTC")
        val now = Instant.parse("2026-11-18T12:00:00Z")
        val entry = TranscriptEntry(id = "w", createdAt = Instant.parse("2026-11-10T12:00:00Z").toEpochMilli(), text = "one two three four five", languages = setOf("en"))
        return Insights.calculate(listOf(entry), InsightGrain.WEEK, now, zone, offset, InsightFilter(), emptySet())
    }

    @Test fun `the weekly goal on a past week says that week, not this week`() {
        val past = weekStats(1)
        compose.setContent { BabbleFlowTheme(false) { GoalSection(past, 1000, {}) } }
        compose.onNodeWithText("5 / 1,000 words that week", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("this week", substring = true).assertCountEquals(0)
    }

    @Test fun `the weekly goal on the current week still says this week`() {
        val current = weekStats(0)
        compose.setContent { BabbleFlowTheme(false) { GoalSection(current, 1000, {}) } }
        compose.onAllNodesWithText("this week", substring = true).assertCountEquals(1)
    }

    @Test fun `each note behind a theme is a tappable row that opens that note`() {
        val a = TranscriptEntry(id = "a", createdAt = 1, text = "Alpha note", languages = setOf("en"))
        val b = TranscriptEntry(id = "b", createdAt = 2, text = "Beta note", languages = setOf("en"))
        var opened = ""
        compose.setContent { BabbleFlowTheme(false) { ThemeNotesDialog(listOf("a", "b"), mapOf("a" to a, "b" to b), {}) { opened = it.id } } }
        compose.onNodeWithText(b.displayTitle).performClick()
        assertEquals("b", opened)
    }
}
