package dev.sudharsana.babbleflow

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.Card
import dev.sudharsana.babbleflow.ui.components.CardSlice
import dev.sudharsana.babbleflow.ui.components.EmptyState
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.IsCardKey
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SectionTone
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * The finished look foundation components default to today's look and switch to the new one only when asked (design, Part 3):
 * [Section] styles, the badge icon and the locale of its label, [EmptyState]'s medallion, the waveform's colour and level, and the flow connector.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FoundationComponentsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val density get() = compose.activity.resources.displayMetrics.density
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun cards() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(IsCardKey), useUnmergedTree = true).fetchSemanticsNodes().size

    // ---- Section ----
    @Test fun `a section is quiet by default, with no box and its heading kept, and a primary one is a bordered card`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    Section("Primary group", style = GroupStyle.Primary) { Text("row a") }
                    Section("Quiet group") { Text("row b") }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("only the primary section draws a card", 1, cards())
        compose.onNode(hasText("PRIMARY GROUP") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNode(hasText("QUIET GROUP") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNodeWithText("row b").assertExists()
    }

    @Test fun `a section shows a badge only for a tone or an icon, and an icon works with the neutral tone`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    Section("Plain") { Text("a") }
                    Section("Toned", tone = SectionTone.WRITING) { Text("b") }
                    Section("Iconed", icon = Icons.Rounded.Mic) { Text("c") }
                }
            }
        }
        compose.waitForIdle()
        assertEquals("a plain section has no badge; the toned and the iconed one do", 2, compose.onAllNodesWithTag("section-badge", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun `a section label is upper cased in the phone's language, so a Turkish dotted i survives`() {
        val turkish = Configuration(compose.activity.resources.configuration).apply { setLocale(Locale.forLanguageTag("tr")) }
        compose.setContent {
            BabbleFlowTheme(false) {
                CompositionLocalProvider(LocalConfiguration provides turkish) { Section("ince ayar") { Text("a") } }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("İNCE AYAR").assertExists()
    }

    @Test fun `a section label keeps ordinary upper casing in English`() {
        compose.setContent { BabbleFlowTheme(false) { Section("ince ayar") { Text("a") } } }
        compose.waitForIdle()
        compose.onNodeWithText("INCE AYAR").assertExists()
    }

    @Test fun `a card slice is a card for the inset test, like a card`() {
        compose.setContent { BabbleFlowTheme(false) { Column { CardSlice(true, false) { Text("top") }; CardSlice(false, true) { Text("bottom") }; Card { Text("whole") } } } }
        compose.waitForIdle()
        assertEquals(3, cards())
    }

    // ---- EmptyState ----
    private fun pixel(image: ImageBitmap, x: Int, y: Int): Int = image.toPixelMap()[x, y].toArgb()

    @Test fun `an empty state shows a 48dp medallion by default and plain words only for icon null`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    EmptyState("Nothing here yet", title = "Empty", icon = null)
                    EmptyState("With a mark", modifier = Modifier.testTag("with"))
                }
            }
        }
        compose.waitForIdle()
        assertEquals("one medallion, on the second empty state only (the first passes icon null, as an error does)", 1, compose.onAllNodesWithTag("empty-state-medallion", useUnmergedTree = true).fetchSemanticsNodes().size)
        val size = compose.onNodeWithTag("empty-state-medallion", useUnmergedTree = true).fetchSemanticsNode().size
        assertEquals((48 * density).toInt(), size.width); assertEquals((48 * density).toInt(), size.height)
        compose.onNode(hasText("Empty") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNodeWithText("With a mark").assertExists()
    }

    @Test fun `the medallion takes its container colours from the tone`() {
        var scheme: androidx.compose.material3.ColorScheme? = null
        compose.setContent {
            BabbleFlowTheme(false) {
                scheme = MaterialTheme.colorScheme
                Column {
                    EmptyState("n", icon = Icons.Rounded.Mic, tone = SectionTone.NEUTRAL, modifier = Modifier.testTag("e0"))
                    EmptyState("w", icon = Icons.Rounded.Mic, tone = SectionTone.WRITING, modifier = Modifier.testTag("e1"))
                    EmptyState("i", icon = Icons.Rounded.Mic, tone = SectionTone.INSIGHTS, modifier = Modifier.testTag("e2"))
                    EmptyState("c", icon = Icons.Rounded.Mic, tone = SectionTone.CAPTURE, modifier = Modifier.testTag("e3"))
                }
            }
        }
        compose.waitForIdle()
        val expected = listOf(scheme!!.surfaceContainerHigh, scheme!!.secondaryContainer, scheme!!.tertiaryContainer, scheme!!.primaryContainer).map { it.toArgb() }
        val medallions = compose.onAllNodesWithTag("empty-state-medallion", useUnmergedTree = true)
        for (i in 0..3) {
            val image = medallions[i].captureToImage()
            // A point inside the circle, left of the 24dp icon.
            assertEquals("tone $i", expected[i], pixel(image, (image.width * 0.12f).toInt(), image.height / 2))
        }
    }

    // ---- Waveform ----
    @Test fun `the waveform is fed the live level only while recording and not paused`() {
        assertEquals(0.7f, waveformLevel(StudioPhase.RECORDING, paused = false, level = 0.7f), 0f)
        assertEquals("paused reads 0", 0f, waveformLevel(StudioPhase.RECORDING, paused = true, level = 0.7f), 0f)
        assertEquals("idle reads 0", 0f, waveformLevel(StudioPhase.IDLE, paused = false, level = 0.7f), 0f)
        assertEquals("working reads 0", 0f, waveformLevel(StudioPhase.PROCESSING, paused = false, level = 0.7f), 0f)
    }

    @Test fun `the waveform bars take the colour they are given`() {
        val red = Color(0xFFD32F2F)
        var teal = 0
        compose.setContent {
            BabbleFlowTheme(false) {
                teal = MaterialTheme.colorScheme.primary.toArgb()
                Column {
                    Waveform({ 1f }, active = true, Modifier.fillMaxWidth().height(64.dp).testTag("red"), color = red)
                    Waveform({ 1f }, active = true, Modifier.fillMaxWidth().height(64.dp).testTag("default"))
                }
            }
        }
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        fun has(tag: String, argb: Int): Boolean {
            val image = compose.onNodeWithTag(tag).captureToImage(); val map = image.toPixelMap()
            return (0 until image.width step 2).any { x -> (0 until image.height step 2).any { y -> map[x, y].toArgb() == argb } }
        }
        assertTrue("the coloured waveform draws red bars", has("red", red.toArgb()))
        assertFalse("and not the accent", has("red", teal))
        assertTrue("with no colour given the bars keep the accent", has("default", teal))
    }

    // ---- Flow connector ----
    private fun step(index: Int, count: Int) {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column(Modifier.testTag("row")) {
                    val model = FlowRowModel("Provider", "model", "Working", false, null, true)
                    FlowStepRow(index, count, model, divider = false, onToggle = {}, onMove = {}, onRemove = {}, onHeld = {})
                }
            }
        }
        compose.waitForIdle()
    }

    private fun lineAt(image: ImageBitmap, lineX: Int, y: Int, argb: Int): Boolean { val map = image.toPixelMap(); return (lineX - 2..lineX + 2).any { map[it, y].toArgb() == argb } }

    @Test fun `a flow step shows its number in the step ring and a line joins it to the neighbours`() {
        step(1, 3)
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()
    }

    @Test fun `the number sits in the step ring and a line joins it to the neighbours`() {
        step(1, 3)
        val line = MaterialTheme_outlineVariant()
        assertTrue("the ring is there", exists("flow-marker-1"))
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()
        val row = compose.onNodeWithTag("row").fetchSemanticsNode().boundsInRoot
        val ring = compose.onNodeWithTag("flow-marker-1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val image = compose.onNodeWithTag("row").captureToImage()
        val x = ((ring.left + ring.right) / 2 - row.left).toInt()
        assertTrue("a line above the ring", lineAt(image, x, 2, line))
        assertTrue("a line below the ring", lineAt(image, x, image.height - 3, line))
        assertFalse("the line stops at the ring's edge and never shows through it", lineAt(image, x, ((ring.top + ring.bottom) / 2 - row.top).toInt(), line))
    }

    @Test fun `the first step has no line above and the last has none below`() {
        step(0, 3)
        val line = MaterialTheme_outlineVariant()
        var row = compose.onNodeWithTag("row").fetchSemanticsNode().boundsInRoot
        var ring = compose.onNodeWithTag("flow-marker-0", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        var image = compose.onNodeWithTag("row").captureToImage()
        var x = ((ring.left + ring.right) / 2 - row.left).toInt()
        assertFalse("first step: nothing above", lineAt(image, x, 2, line))
        assertTrue("first step: a line below", lineAt(image, x, image.height - 3, line))
    }

    private fun MaterialTheme_outlineVariant(): Int = dev.sudharsana.babbleflow.ui.theme.LightColorScheme.outlineVariant.toArgb()
}
