package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import dev.sudharsana.babbleflow.ui.components.ActionChip
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.CardBody
import dev.sudharsana.babbleflow.ui.components.CardSlice
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator
import kotlin.math.abs

/**
 * A card clips nothing and pads evenly. [Card] adds no vertical padding (rows pad themselves), so plain content must sit in
 * [CardBody]. These tests fail when a card's first or last child touches its border, at font scale 1.0 and 1.3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CardInsetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val cleanUsage = CleanUsageSinkRule()

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun dp(value: androidx.compose.ui.unit.Dp) = value.value * compose.activity.resources.displayMetrics.density

    private val fontScale = androidx.compose.runtime.mutableFloatStateOf(1f)
    private var shown = false

    /** Content is set once per test; later calls only change the font scale. */
    private fun show(scale: Float, content: (@androidx.compose.runtime.Composable () -> Unit)? = null) {
        fontScale.floatValue = scale
        if (!shown && content != null) {
            shown = true
            compose.setContent {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale.floatValue)) { BabbleFlowTheme(false) { content() } }
            }
        }
        compose.waitForIdle()
    }

    @Test fun `plain content in a card body keeps equal room above and below at both font scales`() {
        listOf(1.0f, 1.3f).forEach { scale ->
            show(scale) {
                Card(Modifier.testTag("card")) {
                    CardBody {
                        Text("First line of a long explanation that wraps onto a second line at large text", Modifier.testTag("first"))
                        SecondaryButton("Last child", {}, Modifier.testTag("last"))
                    }
                }
            }
            val card = bounds("card"); val first = bounds("first"); val last = bounds("last")
            val top = first.top - card.top; val bottom = card.bottom - last.bottom
            assertTrue("scale $scale: top inset $top", top >= dp(Spacing.s16) - 1)
            assertTrue("scale $scale: bottom inset $bottom", bottom >= dp(Spacing.s16) - 1)
            assertTrue("scale $scale: uneven $top vs $bottom", abs(top - bottom) <= 1.5f)
        }
    }

    @Test fun `stacked card slices keep their plain content off the border at both font scales, like a card`() {
        listOf(1.0f, 1.3f).forEach { scale ->
            show(scale) {
                Column {
                    CardSlice(true, false, Modifier.testTag("slice-top")) {
                        CardBody { Text("First slice with a long explanation that wraps onto a second line at large text", Modifier.testTag("slice-first")) }
                    }
                    CardSlice(false, true, Modifier.testTag("slice-bottom")) {
                        CardBody { SecondaryButton("Last child", {}, Modifier.testTag("slice-last")) }
                    }
                }
            }
            val top = bounds("slice-top"); val first = bounds("slice-first"); val bottom = bounds("slice-bottom"); val last = bounds("slice-last")
            assertTrue("scale $scale: top inset ${first.top - top.top}", first.top - top.top >= dp(Spacing.s16) - 1)
            assertTrue("scale $scale: bottom inset ${bottom.bottom - last.bottom}", bottom.bottom - last.bottom >= dp(Spacing.s16) - 1)
            assertTrue("scale $scale: side inset ${first.left - top.left}", first.left - top.left >= dp(Spacing.s16) - 1)
        }
    }

    @Test fun `a quiet section is not a card and its rows line up with the heading, not with a card edge`() {
        show(1.0f) {
            Column {
                Section("Quiet group") { Text("Row in a quiet group", Modifier.testTag("quiet-row")) }
                Section("Primary group", style = GroupStyle.Primary) { Text("Row in a card", Modifier.testTag("card-row")) }
            }
        }
        val quiet = bounds("quiet-row").left
        val inCard = bounds("card-row").left
        assertTrue("a quiet row sits at the page edge ($quiet), a card row is inset by the card padding ($inCard)", inCard - quiet >= dp(Spacing.s16) - 1)
    }

    @Test fun `a bare column in a card touches the border, which is why card body exists`() {
        show(1.0f) {
            Card(Modifier.testTag("card")) { Column { Text("Bare", Modifier.testTag("only")) } }
        }
        assertTrue(bounds("only").top - bounds("card").top < dp(Spacing.s4))
    }

    @Test fun `every card on the note screen keeps its first and last child off the border`() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "card-inset-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        runBlocking {
            history.save(
                TranscriptEntry(
                    id = "inset-note", text = "Remember to send the report on Friday.", title = "Inset report", durationMs = 42000, provider = "OpenRouter",
                    model = "google/gemini-3.5-transcribe", languages = setOf("en"),
                    speechSteps = listOf(SpeechStepRow(1, 1, "OpenRouter", "google/gemini-3.5-transcribe", SpeechStepRow.OK, null, null, 1600, 42000, false)),
                ),
                history.policy(),
            )
        }
        show(1.0f) { BabbleFlowApp(c, "home", history) }
        compose.waitUntilIdling { compose.onAllNodesWithText("Inset report").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Inset report").performClick()
        // The technical cards are folded into one closed section, so open it first.
        compose.waitUntilIdling { compose.onAllNodesWithText("Details").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("Details").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("how-transcribed", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        listOf(1.0f, 1.3f).forEach { scale ->
            show(scale)
            compose.onNodeWithTag("how-transcribed", useUnmergedTree = true).performScrollTo()
            val body = compose.onNodeWithTag("how-transcribed", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            // The card is exactly as tall as its body, so a child at the body's edge touches the border.
            val inner = compose.onAllNodes(hasText("Part 1", substring = true), useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot
            assertTrue("scale $scale: top ${inner.top - body.top}", inner.top - body.top >= dp(Spacing.s16) - 1)
            assertTrue("scale $scale: bottom ${body.bottom - inner.bottom}", body.bottom - inner.bottom >= dp(Spacing.s16) - 1)
        }
    }

    /**
     * Every card whose content is a field or a button (not list rows) keeps those controls off its border. Returns how many such controls
     * it checked, so a screen that quietly stops showing any fails its own "found some" assertion. Rows are exempt: they pad themselves.
     */
    /** Position and size without the scroll viewport's clip, so a card scrolled half off screen measures whole. */
    private fun unclipped(n: androidx.compose.ui.semantics.SemanticsNode) = Rect(n.positionInRoot, androidx.compose.ui.geometry.Size(n.size.width.toFloat(), n.size.height.toFloat()))

    private fun spansCard(control: Rect, card: Rect) = control.left <= card.left + 1f && control.right >= card.right - 1f

    private fun checkCardControls(label: String): Int {
        fun descendants(n: androidx.compose.ui.semantics.SemanticsNode): List<androidx.compose.ui.semantics.SemanticsNode> = n.children.flatMap { listOf(it) + descendants(it) }
        fun isControl(n: androidx.compose.ui.semantics.SemanticsNode): Boolean {
            val c = n.config
            val field = c.contains(androidx.compose.ui.semantics.SemanticsProperties.EditableText)
            // A Material button has a Button role; the Learn more row also does but carries a state description and pads itself.
            val button = c.contains(androidx.compose.ui.semantics.SemanticsProperties.Role) && c[androidx.compose.ui.semantics.SemanticsProperties.Role] == androidx.compose.ui.semantics.Role.Button &&
                !c.contains(androidx.compose.ui.semantics.SemanticsProperties.StateDescription)
            return field || button
        }
        var checked = 0
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(dev.sudharsana.babbleflow.ui.components.IsCardKey), useUnmergedTree = true).fetchSemanticsNodes().forEach { card ->
            val box = unclipped(card)
            // A list row is a button for a screen reader and spans the card edge to edge (it pads itself), so a control as wide as the card is a row, not a button.
            descendants(card).filter { isControl(it) && !unclipped(it).isEmpty && !spansCard(unclipped(it), box) }.forEach { control ->
                val b = unclipped(control)
                val top = b.top - box.top; val bottom = box.bottom - b.bottom
                checked++
                assertTrue("$label: control at ${b} has top inset $top in card $box", top >= dp(Spacing.s8))
                assertTrue("$label: control at ${b} has bottom inset $bottom in card $box", bottom >= dp(Spacing.s8))
            }
        }
        return checked
    }

    @Test fun `cards of fields and buttons on the settings screens keep their controls off the border at both font scales`() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").putBoolean("provider_profiles_migrated", true).commit()
        val route = androidx.compose.runtime.mutableStateOf(Routes.PROVIDERS)
        show(1.0f) { androidx.compose.runtime.key(route.value) { BabbleFlowApp(c, route.value) } }
        // Screens that hold a field or button directly in a card must show at least one, or this test checks nothing.
        val mustHaveControls = setOf(Routes.SERVER, Routes.BACKUP)
        listOf(Routes.SERVER, Routes.BACKUP, Routes.MODELS, Routes.USAGE, Routes.SETUP, Routes.SETTINGS, Routes.SNIPPETS, Routes.POLISH_STYLE, Routes.POLISH_FLOW, Routes.FLOW, Routes.PROVIDERS, Routes.INSIGHTS, Routes.STUDIO).forEach { target ->
            compose.runOnIdle { route.value = target }
            compose.waitForIdle()
            listOf(1.0f, 1.3f).forEach { scale ->
                show(scale)
                val n = checkCardControls("$target at $scale")
                if (target in mustHaveControls) assertTrue("$target at $scale: no card controls found", n > 0)
            }
        }
    }

    @Test fun `the connection editor cards keep the key field and the test button off the border at both font scales`() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").putBoolean("provider_profiles_migrated", true).commit()
        show(1.0f) { BabbleFlowApp(c, Routes.PROVIDERS) }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertIsDisplayed()
        listOf(1.0f, 1.3f).forEach { scale ->
            show(scale)
            assertTrue("scale $scale: expected the name, URL and key fields plus the test button", checkCardControls("editor at $scale") >= 4)
        }
    }

    @Test fun `chips read as actions when enabled and stay readable when disabled`() {
        show(1.0f) {
            Column {
                ActionChip({}, { Text("On") }, Modifier.testTag("on"), enabled = true)
                ActionChip({}, { Text("Off") }, Modifier.testTag("off"), enabled = false)
            }
        }
        compose.onNodeWithTag("on").assertIsEnabled()
        compose.onNodeWithTag("off").assertIsNotEnabled()
        // Contrast of the label colours the chip uses, against the page paper: ink (enabled) and muted (disabled) both pass 4.5.
        listOf(Triple("light", dev.sudharsana.babbleflow.ui.theme.LightColorScheme, 4.5), Triple("dark", dev.sudharsana.babbleflow.ui.theme.DarkColorScheme, 4.5)).forEach { (mode, scheme, min) ->
            assertTrue("$mode enabled", ratio(scheme.onSurface, scheme.background) >= min)
            assertTrue("$mode disabled", ratio(scheme.onSurfaceVariant, scheme.background) >= min)
            assertTrue("$mode border stronger than the hairline", ratio(scheme.outline, scheme.background) > ratio(scheme.outlineVariant, scheme.background))
        }
    }

    private fun lum(c: Color): Double {
        fun ch(v: Float) = v.toDouble().let { if (it <= 0.03928) it / 12.92 else Math.pow((it + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }
    private fun ratio(a: Color, b: Color) = listOf(lum(a), lum(b)).sortedDescending().let { (it[0] + 0.05) / (it[1] + 0.05) }
}
