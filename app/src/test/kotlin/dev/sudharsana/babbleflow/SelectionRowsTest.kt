package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.components.CheckboxRow
import dev.sudharsana.babbleflow.ui.components.RadioRow
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shared checkbox row and radio row read to a screen reader as ONE control: the row carries the role and the state, and the box or
 * button inside it adds no second control. These tests look at the unmerged tree, where a stray second control would show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SelectionRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val hasRole = SemanticsMatcher.keyIsDefined(SemanticsProperties.Role)
    private val hasToggle = SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
    private val hasSelected = SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
    private fun role(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role)

    private fun showCheckbox(initial: Boolean = false, enabled: Boolean = true) = compose.setContent {
        BabbleFlowTheme(false) {
            var on by androidx.compose.runtime.remember { mutableStateOf(initial) }
            CheckboxRow("Include versions", on, { on = it }, Modifier.testTag("row"), enabled = enabled)
        }
    }

    private fun showRadio(selected: Boolean = false, enabled: Boolean = true, onSelect: () -> Unit = {}) = compose.setContent {
        BabbleFlowTheme(false) { RadioRow("Every day", selected, onSelect, Modifier.testTag("row"), enabled = enabled) }
    }

    @Test fun `a checkbox row is one node with the checkbox role and a toggleable state`() {
        showCheckbox()
        compose.onAllNodes(hasToggle, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasRole, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(Role.Checkbox, role("row"))
        val state = compose.onNodeWithTag("row", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState)
        assertEquals(ToggleableState.Off, state)
        compose.onNodeWithTag("row").assertTextContains("Include versions")
    }

    @Test fun `tapping the label of a checkbox row toggles it`() {
        showCheckbox()
        compose.onNodeWithTag("row").assertIsOff()
        compose.onNodeWithTag("row").performClick()
        compose.onNodeWithTag("row").assertIsOn()
    }

    @Test fun `a disabled checkbox row is disabled as a whole`() {
        showCheckbox(initial = true, enabled = false)
        compose.onAllNodes(hasToggle, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("row").assertIsNotEnabled()
        compose.onNodeWithTag("row").assertIsOn()
    }

    @Test fun `a radio row is one node with the radio button role and a selected state`() {
        showRadio(selected = true)
        compose.onAllNodes(hasSelected, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasRole, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(Role.RadioButton, role("row"))
        compose.onNodeWithTag("row").assertIsSelected()
        compose.onNodeWithTag("row").assertTextContains("Every day")
    }

    @Test fun `an unselected radio row says so and tapping it selects`() {
        var picked = 0
        showRadio(selected = false, onSelect = { picked++ })
        compose.onNodeWithTag("row").assertIsNotSelected()
        compose.onNodeWithTag("row").assertIsEnabled()
        compose.onNodeWithTag("row").performClick()
        assertEquals(1, picked)
    }

    @Test fun `a disabled radio row does not select`() {
        var picked = 0
        showRadio(selected = false, enabled = false, onSelect = { picked++ })
        compose.onNodeWithTag("row").assertIsNotEnabled()
        compose.onNodeWithTag("row").performClick()
        assertEquals(0, picked)
    }

    @Test fun `the delete dialog server checkbox is one checkbox node`() {
        compose.setContent { BabbleFlowTheme(false) { NoteDeleteDialog(true, false, null, true, {}, {}, {}) } }
        compose.waitForIdle()
        compose.onAllNodes(hasToggle, useUnmergedTree = true).assertCountEquals(1)
        assertEquals(Role.Checkbox, role("delete-also-server"))
    }
}
