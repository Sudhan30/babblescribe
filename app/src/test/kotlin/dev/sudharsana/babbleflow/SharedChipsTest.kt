package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.components.BadgeTone
import dev.sudharsana.babbleflow.ui.components.ChoiceChip
import dev.sudharsana.babbleflow.ui.components.StatusBadge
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

/**
 * The shared chip vocabulary: [ChoiceChip] to pick, ActionChip to do, [StatusBadge] to show a state. The source scan keeps a new screen from
 * hand copying the choice chip again; [allowed] names the screens that still do and may only shrink as the Settings redesign adopts the parts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedChipsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    // Held screens that keep their own copy until the redesign moves them. Only ever remove names from this set.
    private val allowed = setOf("ModelsScreen.kt", "ServerScreen.kt", "SpeechJobsSection.kt", "PersonalVoiceScreen.kt")

    private fun stripComments(source: String): String =
        source.replace(Regex("""/\*[\s\S]*?\*/"""), "").lines().joinToString("\n") { it.substringBefore("//") }

    /** Every problem in one source file, as "file: what". Only ChoiceChip.kt may build a FilterChip with the shared look. */
    internal fun problems(file: String, raw: String): List<String> {
        if (file == "ChoiceChip.kt" || file in allowed) return emptyList()
        val source = stripComments(raw)
        val out = mutableListOf<String>()
        if (Regex("""(?<![\w])FilterChip\s*\(""").containsMatchIn(source)) out += "$file: a hand built FilterChip (use ChoiceChip)"
        if (Regex("""(?<![\w])filterChipBorder\s*\(""").containsMatchIn(source)) out += "$file: a hand copied filterChipBorder (use ChoiceChip)"
        return out
    }

    @Test fun `no FilterChip or filterChipBorder is hand copied outside ChoiceChip and the held screens`() {
        val files = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("the scan found no sources, so it is broken", files.size > 100 && files.any { it.name == "ChoiceChip.kt" })
        val bad = files.flatMap { problems(it.name, it.readText()) }
        assertTrue("Use ChoiceChip:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun `the scan names a hand built chip`() {
        val copy = "FilterChip(selected = s, onClick = c, label = {}, border = FilterChipDefaults.filterChipBorder(enabled = true, selected = s))"
        assertEquals(2, problems("NewScreen.kt", copy).size)
        assertEquals(emptyList<String>(), problems("ChoiceChip.kt", copy))
        assertEquals(emptyList<String>(), problems("ModelsScreen.kt", copy))
        assertEquals(emptyList<String>(), problems("NewScreen.kt", "// FilterChip( in a comment\nChoiceChip(\"a\", true, {})"))
    }

    @Test fun `a choice chip reports its selected state and a tap`() {
        var taps = 0
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    ChoiceChip("One", true, { taps++ }, Modifier.testTag("on"))
                    ChoiceChip("Two", false, {}, Modifier.testTag("off"))
                }
            }
        }
        compose.onNodeWithTag("on").assertIsSelected().assertHasClickAction()
        compose.onNodeWithTag("off").assertIsNotSelected()
        compose.onNodeWithTag("on").performClick()
        assertEquals(1, taps)
    }

    @Test fun `a status badge shows its words and takes no tap`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    StatusBadge("Private", Modifier.testTag("badge"), Icons.Rounded.Lock, BadgeTone.NEUTRAL)
                    StatusBadge("Problem", Modifier.testTag("bad"), tone = BadgeTone.PROBLEM)
                }
            }
        }
        compose.onNodeWithTag("badge").assertHasNoClickAction()
        compose.onNodeWithTag("bad").assertHasNoClickAction()
        compose.onNodeWithText("Private").assertExists()
        compose.onNodeWithText("Problem").assertExists()
    }
}
