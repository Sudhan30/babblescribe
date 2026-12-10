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

/** W2-3 P1.3.5b: a failed model lookup says why and nothing more. "This service does not list its models" is only true after a lookup that worked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StepSheetModelListTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Test fun `a lookup that fails for a missing key shows the error and not the no list hint`() {
        val connection = ProviderProfile("x", "Xservice", "speech", "transcription", "https://x.example.com/v1", "m").toConnection()
        compose.setContent {
            BabbleFlowTheme { ModelStepDialog(c, connection, Task.SPEECH, "Xservice: choose a model", "m", "auto", "Save", onDismiss = {}, onConfirm = { _, _ -> }) }
        }
        val browse = compose.onAllNodes(hasText("Choose from latest models") or hasText("Choose a speech to text model"))
        browse.onFirst().performClick()
        // The reason is the typed note rendered from the resource files, not the exception's English words.
        val reason = c.getString(R.string.cm_key_needed)
        compose.waitUntilIdling { compose.onAllNodesWithText(reason).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("the failure reason is shown", compose.onAllNodesWithText(reason).fetchSemanticsNodes().isNotEmpty())
        compose.onAllNodesWithText(MODEL_LIST_HINT).assertCountEquals(0)
    }
}
