package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The prominent disclosure reads from resources in the phone's language, and its English text is exactly what the Play declaration was written against. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
class AccessibilityDisclosureLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `in Spanish the whole disclosure renders from resources and no English paragraph is left`() {
        compose.setContent { AccessibilityDisclosureDialog(compose.activity, onDismiss = {}) }
        val c = compose.activity
        compose.onNodeWithText("¿Activar el micrófono flotante?").assertExists()
        compose.onNodeWithText("Aceptar y abrir ajustes").assertExists()
        compose.onNodeWithText("No, gracias").assertExists()
        val paragraphs = AccessibilityDisclosure.paragraphs(c)
        assertEquals(7, paragraphs.size)
        paragraphs.forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("Turn on the floating mic?").assertDoesNotExist()
        compose.onNodeWithText("Privacy policy").assertDoesNotExist()
        assertNull(paragraphs.firstOrNull { it.startsWith("BabbleScribe uses") })
    }

    @Test @Config(qualifiers = "w412dp-h892dp-xhdpi") fun `in English the text is byte identical to the text the Play declaration was written against`() {
        val c = compose.activity
        assertEquals("Turn on the floating mic?", c.getString(AccessibilityDisclosure.TITLE))
        assertEquals("Agree and open settings", c.getString(AccessibilityDisclosure.AGREE))
        assertEquals("No thanks", c.getString(AccessibilityDisclosure.DECLINE))
        assertEquals(listOf(
            "BabbleScribe uses Android's Accessibility service only for the floating mic. It is not an accessibility tool for people with disabilities.",
            "It can see which app is in front, which text field is focused and whether your keyboard is showing, so the mic can appear over text fields.",
            "It reads the text of the focused field just before and just after each paste, to add a space before your dictated words when needed and to check they landed so Undo can be offered, and again if you tap Undo, before it removes exactly those words. It also reads it to replace it for a voice command.",
            "If you turn on voice commands, it also reads the field's text and sends it, with your spoken instruction, to your writing connection: your server or a cloud connection. If you have not chosen one, it goes to your paired server.",
            "It skips fields that apps mark as passwords.",
            "Apart from voice commands, what it sees on screen stays on your phone and is not saved. No data is used for ads or analytics.",
            "If you decline, the voice keyboard works without Accessibility.",
        ), AccessibilityDisclosure.paragraphs(c))
        assertEquals("Keep the floating mic on?", c.getString(R.string.a11y_keep_title))
        assertEquals("Turn it off", c.getString(R.string.a11y_keep_off))
        assertEquals("Floating mic turned off. The voice keyboard still works.", c.getString(R.string.a11y_keep_off_notice))
        assertEquals("Privacy policy", c.getString(R.string.settings_more_policy_title))
        assertEquals(5, AccessibilityDisclosure.VERSION)
    }
}
