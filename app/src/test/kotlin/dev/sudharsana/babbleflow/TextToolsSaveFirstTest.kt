package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** W3 P2.1.2b: Create draft waits while the note has unsaved edits, so no request is spent on a draft that cannot be kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextToolsSaveFirstTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    private fun show(text: String, saved: String?, inNote: Boolean = true) {
        compose.setContent {
            BabbleFlowTheme(false) {
                if (inNote) TextTools(app, text, {}, false, base = { null }, keep = { _, _, _, _ -> null }, savedText = saved)
                else TextTools(app, text, {}, false)
            }
        }
        compose.waitForIdle()
    }
    private fun create() = compose.onNode(hasText("draft", substring = true) and hasText("Create", substring = true) and hasClickAction())

    @Test fun `unsaved edits disable Create draft and say to save first`() {
        show("edited words", "saved words")
        create().assertIsNotEnabled()
        compose.onNodeWithTag("draft-save-first").assertTextEquals("Save your changes first, then create the draft again.")
    }

    @Test fun `a saved note can create a draft`() {
        show("same words", "same words")
        create().assertIsEnabled()
        compose.onAllNodesWithTag("draft-save-first").assertCountEquals(0)
    }

    @Test fun `outside a note nothing waits`() {
        show("any words", null, inNote = false)
        create().assertIsEnabled()
    }
}
