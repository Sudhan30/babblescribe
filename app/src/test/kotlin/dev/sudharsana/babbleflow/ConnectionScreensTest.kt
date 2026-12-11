package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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

/** The connection screens: row taps, the key note, the setup code error, the writing chooser and the style banners. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val label = "Custom OpenAI compatible · models.example"
    private val token = "pair_0123456789abcdef0123456789abcdef"

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun keyed(url: String = "https://models.example/v1") {
        // AndroidKeyStore is absent under Robolectric, so the connection is keyless; the editor test types its key.
        Connections.save(app, Connection("conn-a", "Custom OpenAI compatible", ConnectionKind.OPENAI_COMPATIBLE, url, false, true, null), "")
    }
    private fun pair() {
        Connections.pairServer(app, "My GPU", "https://gpu.example.com", "", false, "whisper-large-v3", "auto", allowNoKey = true)
    }

    // Connections

    @Test fun `tapping a connection row opens Edit, not Rename`() {
        keyed()
        compose.setContent { BabbleFlowTheme(false) { ProvidersScreen(app, app.appPrefs(), 0) {} } }
        compose.onNodeWithText("Custom OpenAI compatible").performClick()
        compose.onNodeWithText("Edit connection").assertIsDisplayed()
        compose.onAllNodesWithText("Rename connection").assertCountEquals(0)
    }

    @Test fun `changing the host clears the key field and says so, a path edit keeps the key and says nothing`() {
        keyed()
        val existing = Connections.get(app, "conn-a")
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, existing, null, { _, _ -> }, {}) } }
        val note = app.getString(R.string.connection_key_cleared_note)
        compose.onNodeWithText("API key").performTextInput("sk-typed-key")
        compose.onNodeWithText("Base URL").performTextReplacement("https://models.example/v2")
        compose.onAllNodesWithText(note).assertCountEquals(0)
        assertTrue(keyText().isNotEmpty())
        compose.onNodeWithText("Base URL").performTextReplacement("https://other.example/v1")
        compose.onNodeWithText(note).assertIsDisplayed()
        assertEquals("a new address never inherits the key", "", keyText())
    }
    private fun keyText() = compose.onNodeWithText("API key").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    // Paired server

    @Test fun `a bad setup code is reported inside the dialog, keeps the pasted text and never echoes it`() {
        val secret = "SECRET-KEY-VALUE-123"
        val pasted = """{"base_url":"https://gpu.example.com","api_key":"$secret""""
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onNodeWithText("Paste setup code").performScrollTo().performClick()
        compose.onNodeWithText("Paste complete setup JSON").performTextInput(pasted)
        compose.onNodeWithText("Import code").performClick()
        compose.onNodeWithText("Invalid setup code. Copy the whole code again.").assertIsDisplayed()
        assertEquals("the pasted text stays so it can be fixed", pasted.length, compose.onNodeWithText("Paste complete setup JSON").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text?.length)
        // Only the masked field holds it (its own text node); no message, label or error contains the key.
        assertEquals("no message shows the key", 0, compose.onAllNodes(hasText(secret, substring = true) and !hasSetTextAction()).fetchSemanticsNodes().size)
    }

    @Test fun `changing the server host clears the token and says so, a path edit keeps it`() {
        pair()
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        val note = app.getString(R.string.server_token_cleared_note)
        compose.onNodeWithText("Pairing token").performTextInput("typed-token-value")
        compose.onNodeWithText("Server address").performTextReplacement("https://gpu.example.com/v2")
        compose.onAllNodesWithText(note).assertCountEquals(0)
        assertTrue("same origin keeps the token", fieldText("Pairing token").isNotEmpty())
        compose.onNodeWithText("Server address").performTextReplacement("https://mistyped.example.com")
        compose.onNodeWithText(note).performScrollTo().assertIsDisplayed()
        assertEquals("a new origin never inherits the token, so Test connection has nothing to send", "", fieldText("Pairing token"))
    }
    private fun fieldText(label: String) = compose.onNodeWithText(label).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    @Test fun `a model chip keeps the language the user pinned`() {
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onNodeWithText("Language code").performTextReplacement("ta")
        compose.onNodeWithText("Turbo").performScrollTo().performClick()
        assertEquals("ta", compose.onNodeWithText("Language code").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }

    @Test fun `the main button says Save and use only when saving also offers the step`() {
        pair()
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onNodeWithText("Save and use my GPU server").performScrollTo().assertIsDisplayed()
    }

    @Test fun `a server already in the flow gets a plain Save button`() {
        pair()
        SpeechFlows.addToFlow(app, PAIRED_SERVER_ID, "whisper-large-v3")
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
        compose.onAllNodesWithText("Save and use my GPU server").assertCountEquals(0)
        compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed()
    }

    // Writing chooser

    @Test fun `Paired server is offered only when one is paired`() {
        keyed()
        compose.setContent { BabbleFlowTheme(false) { WritingConnectionChooser(app, "", "", {}, {}) } }
        compose.onNodeWithText("Choose later").assertIsDisplayed()
        compose.onAllNodesWithText("My GPU server, or choose later").assertCountEquals(0)
    }

    @Test fun `Paired server shows with its old wording when one is paired`() {
        pair()
        compose.setContent { BabbleFlowTheme(false) { WritingConnectionChooser(app, "", "", {}, {}) } }
        compose.onNodeWithText("My GPU server, or choose later").assertIsDisplayed()
    }

    @Test fun `dismissing the model step goes back to the connection list`() {
        keyed()
        var closed = false
        compose.setContent { BabbleFlowTheme(false) { WritingConnectionChooser(app, "", "", {}, { closed = true }) } }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText(label).assertIsDisplayed()
        assertFalse(closed)
    }

    // Polishing style banners

    @Test fun `a banner that needs the flow has a button that opens the Polishing flow`() {
        var opened = ""
        compose.setContent { BabbleFlowTheme(false) { PolishStyleContent("light", listOf("Light polish needs a polishing connection."), "", "", null, false, "", {}, {}, {}, {}, {}, onOpenFlow = { opened = Routes.POLISH_FLOW }) } }
        compose.onNodeWithTag("polish-status-action").performClick()
        assertEquals(Routes.POLISH_FLOW, opened)
    }

    @Test fun `no banner means no button, and the custom attention notice alone has none`() {
        compose.setContent { BabbleFlowTheme(false) { PolishStyleContent("light", listOf(PolishStyleCopy.customAttention(app)), "", "", null, false, "", {}, {}, {}, {}, {}, onOpenFlow = {}) } }
        compose.onAllNodesWithTag("polish-status-action").assertCountEquals(0)
    }

    @Test fun `a This phone model that never passed Polished warns that it runs as Light`() {
        val light = LocalPolishModels.ALL.firstOrNull { PolishStyles.POLISHED !in it.styles }
        org.junit.Assume.assumeNotNull(light)
        val flow = PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 1, id = "phone-polish")))
        val lines = PolishStyleCopy.statuses(app, flow, PolishStyles.POLISHED, PolishStyles.POLISHED, PolishStyle(PolishStyles.POLISHED), null, light)
        assertEquals(listOf(app.getString(R.string.polish_style_phone_light_only, light!!.displayName, PolishStyles.displayName(PolishStyles.POLISHED))), lines)
        val custom = PolishStyleCopy.statuses(app, flow, PolishStyles.CUSTOM, PolishStyles.CUSTOM, PolishStyle(PolishStyles.CUSTOM), null, light)
        assertEquals(listOf(app.getString(R.string.polish_style_phone_custom_light, light.displayName)), custom)
        assertEquals("Light is always fine", emptyList<String>(), PolishStyleCopy.statuses(app, flow, PolishStyles.LIGHT, PolishStyles.LIGHT, PolishStyle(PolishStyles.LIGHT), null, light))
    }
}
