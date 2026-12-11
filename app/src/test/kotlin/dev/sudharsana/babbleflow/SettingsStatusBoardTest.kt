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
        assertEquals(listOf("speech", "polishing", "typing", "more", "advanced"), SettingsBoard.steps)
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
            assertEquals(step, Routes.resolveInternal(step))
            if (step == Routes.ADVANCED) assertEquals(Routes.HOME, Routes.resolve(step)) else assertEquals(step, Routes.resolve(step))
        }
    }

    @Test fun `the summary lines follow the stored choices`() {
        android.provider.Settings.Secure.putString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "${c.packageName}/dev.sudharsana.babbleflow.DictationOverlayService")
        PolishFlows.save(c, PolishFlow(1, false, emptyList()))
        var s = settingsSummary(c, c.appPrefs())
        assertEquals("Polishing is off", s.line(Routes.POLISHING))
        assertEquals("Not set up", s.writing)
        assertEquals("Voice keyboard off, floating mic on", s.line(Routes.TYPING))
        assertTrue(s.line(Routes.SPEECH)!!.contains("No model chosen yet"))
        assertNull(s.line(Routes.MORE))
        assertEquals(c.getString(R.string.settings_board_advanced_helper), s.line(Routes.ADVANCED))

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

    private fun mainDir(): File =
        listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }

    private val expertRoutes = setOf(
        "FLOW", "MODELS", "SPEAKER_FLOW", "POLISH_FLOW", "WRITING", "PROVIDERS", "SERVER", "USAGE", "PERSONAL_VOICE",
    )

    private fun navigateTargets(source: String): List<String> =
        Regex("""navigate\(([^)]*)\)""").findAll(source).map { it.groupValues[1].trim() }.toList()

    /** The one row rule, restated: every expert screen has one standing row, on the Advanced page. */
    @Test fun `every expert screen has exactly one standing row, on the Advanced page`() {
        val advanced = File(mainDir(), "AdvancedSettingsScreen.kt").readText()
        for (name in expertRoutes) {
            val opens = Regex("""navigate\(Routes\.$name\)""").findAll(advanced).count()
            assertEquals("$name must be opened exactly once on AdvancedSettingsScreen.kt", 1, opens)
        }
        val targets = navigateTargets(advanced)
        assertTrue(
            "AdvancedSettingsScreen.kt may only navigate to expert routes: $targets",
            targets.all { it.startsWith("Routes.") && it.removePrefix("Routes.") in expertRoutes },
        )
    }

    /** A simple page opens an expert screen only from the allowed list (S2 column). */
    @Test fun `a simple page opens an expert screen only from the allowed list`() {
        val simpleAllowed = mapOf(
            "SettingsScreen.kt" to emptyMap(),
            "SpeechSettingsScreen.kt" to mapOf("MODELS" to 1, "FLOW" to 1, "SERVER" to 1, "PROVIDERS" to 1),
            "PolishingSettingsScreen.kt" to mapOf("POLISH_FLOW" to 1),
            "PolishStyleScreen.kt" to mapOf("POLISH_FLOW" to 1),
            "TypingSettingsScreen.kt" to emptyMap(),
            "MoreSettingsScreen.kt" to emptyMap(),
            "FirstRun.kt" to emptyMap(),
            "GuidedSetup.kt" to emptyMap(),
            "SetupPolishStep.kt" to emptyMap(),
        )
        val dir = mainDir()
        for ((fileName, expected) in simpleAllowed) {
            val source = File(dir, fileName).readText()
            for (name in expertRoutes) {
                val count = Regex("""navigate\(Routes\.$name\)""").findAll(source).count()
                assertEquals("$fileName: unexpected count for Routes.$name", expected[name] ?: 0, count)
            }
            for (target in navigateTargets(source)) {
                if (fileName == "SettingsScreen.kt" && target == "step") continue
                val isConstant = target.startsWith("Routes.") && target.removePrefix("Routes.").matches(Regex("[A-Z_]+"))
                val isModelsLang = target.startsWith("Routes.models(")
                assertTrue("$fileName has disallowed navigate target: $target", isConstant || isModelsLang)
            }
        }
    }

    @Test fun `each sub screen of a simple page has one row`() {
        val dir = mainDir()
        val simpleSource = listOf("SettingsScreen", "SpeechSettingsScreen", "PolishingSettingsScreen", "TypingSettingsScreen", "MoreSettingsScreen")
            .joinToString("\n") { File(dir, "$it.kt").readText() }
        for (name in listOf("SNIPPETS", "BACKUP", "SETUP", "MODEL_LICENCES", "LICENCES")) {
            val opens = Regex("""navigate\(Routes\.$name\)""").findAll(simpleSource).count()
            assertEquals("$name must be opened from exactly one simple page row", 1, opens)
        }
    }

    @Test fun `the test sees every file that opens an expert screen`() {
        val dir = mainDir()
        val known = mapOf(
            "AdvancedSettingsScreen.kt" to 9,
            "SpeechSettingsScreen.kt" to 4,
            "PolishingSettingsScreen.kt" to 1,
            "PolishStyleScreen.kt" to 1,
            "FlowScreen.kt" to 1,
            "SpeakerFlowScreen.kt" to 2,
            "PolishFlowScreen.kt" to 1,
            "ModelsPolishing.kt" to 1,
        )
        val found = dir.listFiles { f -> f.extension == "kt" }.orEmpty().mapNotNull { file ->
            val text = file.readText()
            val count = expertRoutes.sumOf { name -> Regex("""navigate\(Routes\.$name\)""").findAll(text).count() }
            if (count > 0) file.name to count else null
        }.toMap()
        assertEquals("Every file opening an expert route must be accounted for with its exact count", known, found)
    }
}
