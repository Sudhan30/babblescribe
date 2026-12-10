package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The helper behind every "this text is not on screen" check: it reads every text the app shows, never the value a person typed or a test put in a field. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenMessagesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(address: String, message: String) {
        val field = mutableStateOf(address)
        compose.setContent { BabbleFlowTheme(false) { Column { OutlinedTextField(value = field.value, onValueChange = { field.value = it }, label = { Text("Address") }); Text(message) } } }
    }

    @Test fun `a number held only by an address field is not a message`() {
        show("http://127.0.0.1:35004/v1", "The service had a problem.")
        assertEquals("the old whole screen search finds the field", 1, compose.onAllNodesWithText("500", substring = true).fetchSemanticsNodes().size)
        assertEquals("the field label and the message, not the typed address", listOf("Address", "The service had a problem."), compose.messageTexts())
        assertFalse("the typed value is not read", compose.messageTexts().any { "500" in it })
        compose.assertNoMessageContains("500")
    }

    @Test fun `a number in a message is found even when a field holds it too`() {
        show("http://127.0.0.1:35004/v1", "The service had a problem (HTTP 500).")
        val failure = assertThrows(AssertionError::class.java) { compose.assertNoMessageContains("500") }
        assertTrue(failure.message, failure.message!!.contains("500") && failure.message!!.contains("HTTP 500"))
    }

    @Test fun `a message with a code and no field is found`() {
        show("", "500")
        assertThrows(AssertionError::class.java) { compose.assertNoMessageContains("500") }
        compose.assertNoMessageContains("501")
    }
}
