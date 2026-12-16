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

/** The Providers screen saves each choice the moment it is made; nothing waits for a button, so Back loses nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProvidersSaveAtOnceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val label = "Custom OpenAI compatible · models.example"

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun connection() {
        Connections.save(app, Connection("conn-a", "Custom OpenAI compatible", ConnectionKind.OPENAI_COMPATIBLE, "https://models.example/v1", false, true, null), "")
    }
    private fun show() = compose.setContent { BabbleFlowTheme(false) { ProvidersScreen(app, app.appPrefs(), 0) {} } }
    private fun polishFlow() = PolishFlows.load(app)

    @Test fun `the Connections screen has no polishing switch and no Apply routing button`() {
        connection(); PolishFlows.choose(app, false, "conn-a", "m1")
        show()
        compose.onAllNodesWithText("Apply routing").assertCountEquals(0)
        compose.onAllNodesWithText("Polish my dictation").assertCountEquals(0)
        compose.runOnIdle { assertFalse(polishFlow().enabled) }
    }

    @Test fun `the Polishing step opens the Polishing flow from Advanced and the old single model picker is gone`() {
        connection(); PolishFlows.choose(app, true, "conn-a", "openai/gpt-x")
        var opened = ""
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0) { opened = it } } }
        compose.onAllNodesWithText("Polishing model").assertCountEquals(0)
        compose.activityRule.scenario.recreate()
        compose.setContent { BabbleFlowTheme(false) { AdvancedSettingsScreen(app, app.appPrefs(), 0) { opened = it } } }
        compose.onNodeWithText("Custom OpenAI compatible · gpt-x").performScrollTo().assertExists()
        compose.onNodeWithText("Polishing flow").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Routes.POLISH_FLOW, opened) }
    }

    @Test fun `agreeing to a writing model saves it and cancelling keeps the old one`() {
        connection(); WritingChoices.save(app, WritingChoice(1, "conn-a", "old"))
        compose.setContent { BabbleFlowTheme(false) { WritingSettingsScreen(app, app.appPrefs(), 0) } }
        compose.onNodeWithText("Writing connection").performScrollTo().performClick()
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText("Model ID").performTextReplacement("new")
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(WritingChoice(1, "conn-a", "old"), WritingChoices.load(app)) }
        // Cancelling the model step goes back to the connection list, so the next pick needs no second trip through Settings.
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText("Model ID").performTextReplacement("new")
        compose.onNodeWithText("Use this model").performClick()
        compose.runOnIdle { assertEquals(WritingChoice(1, "conn-a", "new"), WritingChoices.load(app)) }
    }

    @Test fun `a held step stays held when the screen opens`() {
        connection(); PolishFlows.choose(app, true, "conn-a", "m1"); PolishFlows.hold(app, "conn-a")
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithTag("polish-held").assertTextContains("Open the Polishing flow and tap the step to confirm it.", substring = true)
        compose.runOnIdle { assertTrue(polishFlow().steps.single().held) }
        compose.runOnIdle { assertTrue(polishFlow().enabled) }
    }
}
