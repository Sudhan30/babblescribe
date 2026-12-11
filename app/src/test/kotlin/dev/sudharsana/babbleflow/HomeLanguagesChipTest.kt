package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Languages chip on Home opens the dialog over Home. Closing it must not strand the user in Settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeLanguagesChipTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val arm = ArmDeviceRule()

    @Before fun reset() {
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
    }

    private fun onHome() = compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()

    @Test fun dismissingTheDialogLeavesTheUserOnHome() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        onHome()
        compose.onNodeWithText("Detect automatically").performClick()
        compose.onNodeWithText("Dictation languages").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Dictation languages").assertDoesNotExist()
        onHome()
        assertEquals(emptySet<String>(), TranscriptionLanguages.saved(compose.activity.appPrefs()))
    }

    @Test fun choosingALanguageShowsItOnTheHomeChip() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("Detect automatically").performClick()
        compose.onNodeWithText(TranscriptionLanguages.displayName("fr")).performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Dictation languages").fetchSemanticsNodes().isEmpty() }
        onHome()
        compose.waitUntilIdling { compose.onAllNodesWithText(TranscriptionLanguages.displayName("fr")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Detect automatically").assertDoesNotExist()
        assertEquals(setOf("fr"), TranscriptionLanguages.saved(compose.activity.appPrefs()))
    }
}
