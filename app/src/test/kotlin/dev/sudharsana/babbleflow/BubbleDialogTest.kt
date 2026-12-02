package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BubbleDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val slider = SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)

    private fun open() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        compose.setContent { BabbleFlowTheme(false) { PreferencesDialog(c, c.appPrefs(), "bubble") {} } }
        compose.waitForIdle()
    }

    private fun slide(index: Int, value: Float) {
        compose.onAllNodes(slider)[index].performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
        compose.waitForIdle()
    }

    @Test fun `the dialog shows size and see-through sliders with their defaults`() {
        open()
        compose.onNodeWithText("Size · 85% · standard").assertIsDisplayed()
        compose.onNodeWithText("See-through when idle · 60% see-through").assertIsDisplayed()
        assertEquals(3, compose.onAllNodes(slider).fetchSemanticsNodes().size)
        val described = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)).fetchSemanticsNodes()
        val texts = described.map { it.config[SemanticsProperties.StateDescription] }
        assertEquals(true, "60 percent see-through when idle" in texts)
        assertEquals(true, "85 percent, standard size" in texts)
    }

    @Test fun `saving writes both the size and the idle opacity`() {
        open()
        slide(0, 100f)
        slide(1, 30f)
        compose.onNodeWithText("See-through when idle · 30% see-through").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        val prefs = compose.activity.appPrefs()
        assertEquals(100, prefs.getInt(BubbleSize.PREFERENCE_KEY, -1))
        assertEquals(70, prefs.getInt(BubbleOpacity.PREFERENCE_KEY, -1))
    }

    @Test fun `a stored size of 100 is kept when only the opacity changes`() {
        val c = compose.activity
        c.appPrefs().edit().clear().putInt(BubbleSize.PREFERENCE_KEY, 100).commit()
        compose.setContent { BabbleFlowTheme(false) { PreferencesDialog(c, c.appPrefs(), "bubble") {} } }
        compose.waitForIdle()
        slide(1, 0f)
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals(100, c.appPrefs().getInt(BubbleSize.PREFERENCE_KEY, -1))
        assertEquals(100, c.appPrefs().getInt(BubbleOpacity.PREFERENCE_KEY, -1))
    }
}
