package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The Settings status board (design settings-and-routing, Part 4): row order, one summary line per row, one row per step screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class SettingsStatusBoardTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Before fun reset() {
        c.appPrefs().edit().clear().commit()
    }

    private fun showBoard(opened: MutableList<String> = mutableListOf()) {
        compose.setContent { BabbleFlowTheme(false) { SettingsScreen(c, c.appPrefs(), 0) { opened += it } } }
    }

    private fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top

    @Test fun `the board lists the steps in the order a recording travels, under On this phone only`() {
        assertEquals(listOf("speech", "polishing", "writing", "typing", "more"), SettingsBoard.steps)
        showBoard()
        val tops = SettingsBoard.steps.map { top("settings-step-$it") }
        assertEquals("rows must run top to bottom in step order", tops.sorted(), tops)
        assertEquals("rows must be distinct", tops.toSet().size, tops.size)
        assertTrue("On this phone only sits above every step", top("settings-phone-only") < tops.first())
    }

    @Test fun `each step row shows its title, and One tap opens exactly that step`() {
        val opened = mutableListOf<String>()
        showBoard(opened)
        for (step in SettingsBoard.steps) {
            compose.onNodeWithText(Routes.title(c, step)).assertIsDisplayed()
            compose.onNodeWithTag("settings-step-$step").performScrollTo().performClick()
            assertEquals(step, opened.last())
        }
        assertEquals(SettingsBoard.steps, opened)
    }

    @Test fun `every step is a destination under Settings and none repeats`() {
        assertEquals(SettingsBoard.steps.size, SettingsBoard.steps.toSet().size)
        for (step in SettingsBoard.steps) {
            assertEquals(listOf(Routes.SETTINGS), Routes.parents(step))
            assertEquals(step, Routes.resolve(step))
        }
    }

    @Test fun `the summary lines follow the stored choices`() {
        android.provider.Settings.Secure.putString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "${c.packageName}/dev.sudharsana.babbleflow.DictationOverlayService")
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        var s = settingsSummary(c, c.appPrefs())
        assertEquals("Polishing is off", s.line(Routes.POLISHING))
        assertEquals("Not set up", s.line(Routes.WRITING))
        assertEquals("Voice keyboard off, floating mic on", s.line(Routes.TYPING))
        assertTrue(s.line(Routes.SPEECH)!!.contains("No model chosen yet"))
        assertNull(s.line(Routes.MORE))

        PolishFlows.save(c, PolishFlow(1, true, emptyList()))
        c.appPrefs().edit().putBoolean("service_master_enabled", false).commit()
        s = settingsSummary(c, c.appPrefs())
        assertEquals("Light polish · punctuation and fewer fillers", s.line(Routes.POLISHING))
        assertEquals("Voice keyboard off, floating mic off", s.line(Routes.TYPING))
    }

    @Test fun `the Writing line names the connection and its model`() {
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(text, "")
        c.selectWriting(text)
        assertEquals("Google Gemini · gemini-2.5-flash", settingsSummary(c, c.appPrefs()).writing)
    }

    /** Navigation structure: every screen that lives under a step is opened from exactly one row, across all step screens. */
    @Test fun `each screen under a step is reached from exactly one row`() {
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }
        val boardFiles = listOf("SettingsScreen", "SpeechSettingsScreen", "PolishingSettingsScreen", "WritingSettingsScreen", "TypingSettingsScreen", "MoreSettingsScreen")
            .joinToString("\n") { File(dir, "$it.kt").readText() }
        val owned = listOf(
            "WELCOME", "MODELS", "FLOW", "SPEAKER_FLOW", "POLISH_STYLE", "POLISH_FLOW", "SNIPPETS",
            "USAGE", "BACKUP", "SERVER", "PROVIDERS", "SETUP", "MODEL_LICENCES", "LICENCES",
        )
        for (name in owned) {
            val opens = Regex("""navigate\(Routes\.$name\)""").findAll(boardFiles).count()
            assertEquals("$name must be opened from exactly one Settings row", 1, opens)
        }
    }
}
