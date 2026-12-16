package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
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
import java.io.File

/** "Polish my dictation" is declared once on the Polishing page and reused on the first run polishing stage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishSwitchOnePlaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    @Test fun `only the Polishing flow source declares the switch`() {
        val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }
        val declaring = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""(?:SwitchRow|Switch\w*)\(\s*(?:"Polish my dictation"|\w+\.getString\(R\.string\.settings_polishing_switch_title\))""").containsMatchIn(it.readText()) }
            .map { it.name }.toList()
        assertEquals(listOf("PolishingSettingsScreen.kt"), declaring)
    }

    @Test fun `the Polishing page shows the switch exactly once`() {
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(1)
    }

    @Test fun `the first run polishing stage shows the switch exactly once`() {
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(app, {}, {}) } }
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(1)
    }

    @Test fun `the Polishing flow screen no longer shows it`() {
        compose.setContent { BabbleFlowTheme(false) { PolishFlowScreen(app, 0, emptyList()) {} } }
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(0)
    }

    @Test fun `Connections does not show the switch`() {
        compose.setContent { BabbleFlowTheme(false) { ProvidersScreen(app, app.appPrefs(), 0) {} } }
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(0)
    }

    @Test fun `Models does not link to Connections`() {
        compose.setContent { BabbleFlowTheme(false) { ModelsScreen(app, app.appPrefs(), 0) {} } }
        compose.onAllNodesWithText("Connections").assertCountEquals(0)
    }
}
