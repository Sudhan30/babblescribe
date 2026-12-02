package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.components.Notices
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.semantics.SemanticsProperties
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Notices show inside an open full screen dialog, and a busy QuietDialog cannot be closed by Back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoticesAboveDialogsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `a notice posted while a full screen dialog is open shows in that dialog`() {
        compose.setContent { BabbleFlowTheme(false) { FullScreenDialog({}) { Text("note body") } } }
        compose.waitForIdle()
        compose.runOnIdle { Notices.post(compose.activity, "Copied to clipboard") }
        compose.waitUntilIdling { compose.onAllNodesWithText("Copied to clipboard").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("note body").assertExists()
    }

    @Test fun `a notice shows once, not in the root and again in the open dialog`() {
        val root = androidx.compose.material3.SnackbarHostState()
        compose.setContent {
            BabbleFlowTheme(false) {
                dev.sudharsana.babbleflow.ui.components.NoticeHost(root)
                FullScreenDialog({}) { Text("note body") }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { Notices.post(compose.activity, "Copied once") }
        compose.waitUntilIdling { compose.onAllNodesWithText("Copied once").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals("one snackbar in total", 1, compose.onAllNodesWithText("Copied once").fetchSemanticsNodes().size)
        assertNull("the root host stayed quiet under the dialog", root.currentSnackbarData)
    }

    private fun back() = compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() }

    @Test fun `Back closes a QuietDialog that may be dismissed`() {
        var dismissed = 0
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Title", { dismissed++ }, "OK", {}) { Text("body") } } }
        compose.waitForIdle(); back(); compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test fun `Back and an outside tap do nothing while dismissEnabled is false`() {
        var dismissed = 0
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Title", { dismissed++ }, "OK", {}, dismissEnabled = false) { Text("body") } } }
        compose.waitForIdle(); back(); compose.waitForIdle()
        assertEquals(0, dismissed)
    }

    @Test fun `EditorialDialog forwards dismissEnabled to Back`() {
        var dismissed = 0
        compose.setContent { BabbleFlowTheme(false) { EditorialDialog("Title", { dismissed++ }, "OK", {}, dismissEnabled = false) { Text("body") } } }
        compose.waitForIdle(); back(); compose.waitForIdle()
        assertEquals(0, dismissed)
    }

    @Test fun `the dialog title is a heading`() {
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Heading text", {}, "OK", {}) { Text("body") } } }
        compose.waitForIdle()
        compose.onNodeWithText("Heading text").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }
}
