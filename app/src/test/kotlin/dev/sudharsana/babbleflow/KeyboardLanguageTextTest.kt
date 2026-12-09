package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The language on the voice keyboard is plain text: it has no click action, and drawing it that way moves nothing. The sizes below were
 * measured on origin/main (the filled pill) before the pill was removed. A change that makes the row or the panel taller or shorter fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeyboardLanguageTextTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Heights in pixels of the top row and the panel, and the status text's bounds. */
    private data class Sizes(val row: Int, val panel: Int, val status: Rect)

    private fun sizes(): Sizes {
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val row = bounds("vk-top-row"); val panel = bounds("voice-keyboard")
        return Sizes(row.height.toInt(), panel.height.toInt(), bounds("vk-status"))
    }

    private val listening = PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true)

    /**
     * Origin/main numbers (the filled pill), in pixels at xhdpi (2 px per dp): the top row and panel heights, the status text's top and bottom, and its
     * left edge for idle EN, idle automatic, listening EN and listening automatic. Real glyph widths, so the test runs with native graphics.
     */
    private class Baseline(val row: Int, val panel: Int, val statusTop: Int, val statusBottom: Int, val lefts: List<Int>)

    private fun check(fontScale: Float, base: Baseline) {
        RuntimeEnvironment.setFontScale(fontScale)
        var ui by mutableStateOf(PanelUi())
        var preview by mutableStateOf(SpeechPreview("en", true))
        compose.setContent { VoiceKeyboardPanel(ui, PanelActions(), preview = preview) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("vk-language").fetchSemanticsNodes().isNotEmpty() }
        var at = 0
        for ((name, state) in listOf("idle" to PanelUi(), "listening" to listening)) for (language in listOf("en", "auto")) {
            compose.runOnIdle { ui = state; preview = SpeechPreview(language, true) }
            compose.waitForIdle()
            val seen = sizes()
            val label = "$name $language at scale $fontScale"
            assertEquals("the top row keeps its height: $label", base.row, seen.row)
            assertEquals("the panel keeps its height: $label", base.panel, seen.panel)
            assertEquals("the status text keeps its top: $label", base.statusTop.toFloat(), seen.status.top)
            assertEquals("the status text keeps its bottom: $label", base.statusBottom.toFloat(), seen.status.bottom)
            // Sideways it moves only by the gap between the old 14 sp and the new 12 sp words (4 px or less measured), never by the old pill's width.
            assertEquals("the status text keeps its place across: $label", base.lefts[at++].toFloat(), seen.status.left, 6f)
        }
    }

    @Config(qualifiers = "w360dp-h640dp-xhdpi") @Test fun `portrait at font scale 1 keeps the row, the panel and the status where they were`() =
        check(1f, Baseline(96, 576, 44, 84, listOf(215, 227, 275, 287)))
    @Config(qualifiers = "w360dp-h640dp-xhdpi") @Test fun `portrait at font scale 2 keeps the row, the panel and the status where they were`() =
        check(2f, Baseline(150, 630, 16, 166, listOf(172, 217, 268, 313)))
    @Config(qualifiers = "w892dp-h412dp-land-xhdpi") @Test fun `landscape at font scale 1 keeps the row, the panel and the status where they were`() =
        check(1f, Baseline(96, 468, 36, 76, listOf(747, 759, 807, 819)))
    @Config(qualifiers = "w892dp-h412dp-land-xhdpi") @Test fun `landscape at font scale 2 keeps the row, the panel and the status where they were`() =
        check(2f, Baseline(96, 468, 19, 94, listOf(591, 614, 660, 683)))

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test fun `the language is text with no click action, the same description and it starts on the panel edge`() {
        compose.setContent { VoiceKeyboardPanel(PanelUi(), PanelActions(), preview = SpeechPreview("en", true)) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("vk-language").fetchSemanticsNodes().isNotEmpty() }
        val language = compose.onNodeWithTag("vk-language")
        language.assertContentDescriptionEquals(compose.activity.getString(R.string.vk_cd_language, "EN"))
        val node = language.fetchSemanticsNode()
        assertNull("it is display only, so it has no click action", node.config.getOrNull(SemanticsActions.OnClick))
        assertNull("nor a long click", node.config.getOrNull(SemanticsActions.OnLongClick))
        assertNull("and no button role", node.config.getOrNull(SemanticsProperties.Role))
        // 12 dp at xhdpi: the panel's own side padding, so no pill padding is left inside it.
        val panel = compose.onNodeWithTag("voice-keyboard").fetchSemanticsNode().boundsInRoot
        assertEquals(panel.left + 24f, node.boundsInRoot.left, 0.5f)
    }

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test fun `the automatic label is plain text too`() {
        compose.setContent { VoiceKeyboardPanel(PanelUi(), PanelActions(), preview = SpeechPreview("auto", true)) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("vk-language").fetchSemanticsNodes().isNotEmpty() }
        val node = compose.onNodeWithTag("vk-language").fetchSemanticsNode()
        assertNull(node.config.getOrNull(SemanticsActions.OnClick))
        assertEquals(compose.activity.getString(R.string.vk_cd_language, compose.activity.getString(R.string.vk_language_auto)), node.config.getOrNull(SemanticsProperties.ContentDescription)?.single())
    }

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test fun `there is no language text while the pair toggle is shown`() {
        compose.setContent {
            VoiceKeyboardPanel(PanelUi(toggle = ToggleUi(PairState("en", "ta", "en"), "en", true, true, false)), PanelActions(), preview = SpeechPreview("en", true))
        }
        compose.waitUntilIdling { compose.onAllNodesWithTag("language-toggle").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, compose.onAllNodesWithTag("vk-language").fetchSemanticsNodes().size)
    }
}
