package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The floating mic line must be honest even when the voice keyboard has finished setup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupContentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val ready = SetupProgress(true, true, true, accessibility = false, model = true, modelName = "Whisper Base")
    private val off = "The floating mic is off, so it will not appear in other apps. The voice keyboard still works. Turn on Accessibility to get the floating mic too."

    @Test fun `keyboard on and service off says the floating mic is off and offers the button`() {
        var opened = 0
        compose.setContent { BabbleFlowTheme(false) { SetupContent(ready.copy(voiceKeyboard = true), onAccessibility = { opened++ }) } }
        compose.onNodeWithText("Everything is set.").assertIsDisplayed()
        compose.onNodeWithText(off).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open Accessibility settings").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test fun `service on shows connected and no button`() {
        compose.setContent { BabbleFlowTheme(false) { SetupContent(ready.copy(accessibility = true, voiceKeyboard = true)) } }
        compose.onNodeWithText("Connected. The floating mic can appear in other apps.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(off).assertDoesNotExist()
        compose.onNodeWithText("Open Accessibility settings").assertDoesNotExist()
    }

    @Test fun `both off keeps the plain off line`() {
        compose.setContent { BabbleFlowTheme(false) { SetupContent(ready) } }
        compose.onNodeWithText("Off. Lets the floating mic appear and insert text in other apps.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(off).assertDoesNotExist()
    }
}
