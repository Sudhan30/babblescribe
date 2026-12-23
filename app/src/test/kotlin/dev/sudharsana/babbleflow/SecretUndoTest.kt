package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Robolectric types the letter z for Ctrl+Z, so the field takes it as typing and never reaches its undo. A real keyboard gives no character for a
 * shortcut; this makes Robolectric do the same.
 */
@Implements(KeyEvent::class)
class NoTypedCharacter : org.robolectric.shadows.ShadowInputEvent() {
    @Implementation fun getUnicodeChar(): Int = 0
    @Implementation fun getUnicodeChar(metaState: Int): Int = 0
}

/** Nothing brings a replaced key or token back into its field: not undo or redo, and not the same text arriving another way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi", shadows = [NoTypedCharacter::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SecretUndoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val storedKey = "gsk_storedstoredstoredstored1234"
    private val otherKey = "gsk_pastedpastedpastedpasted5678"
    private val storedToken = "stored-server-token-value"
    private val elsewhere = "https://other.invalid/v1"

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        BrowserPanel.resetForTest()
        BrowserPanel.findBrowser = { null }
        GuidedKeyInbox.clear()
        PhoneOnly.set(app, false)
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.Works }
    }

    @After fun restore() {
        FakeAndroidKeyStore.remove()
        GuidedKeyChecks.run = { connection, key -> KeyCheck.checkKey(connection, key) }
        BrowserPanel.endSession(app)
        BrowserPanel.resetForTest()
    }

    private fun editStored() {
        Connections.save(app, Connection("conn-groq", "Groq", ConnectionKind.OPENAI_COMPATIBLE, groq.baseUrl, false, false, "Groq"), storedKey)
        val existing = Connections.get(app, "conn-groq")!!
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, existing, null, { _, _ -> }, {}) } }
    }

    private fun serverScreen() {
        Connections.pairServer(app, "My GPU server", "https://gpu.example.com", storedToken, false, "whisper-large-v3", "auto")
        compose.setContent { BabbleFlowTheme(false) { ServerScreen(app, 0) {} } }
    }

    private fun field(label: String) = compose.onNodeWithText(label)
    private fun text(label: String) = field(label).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun noShowButton() = compose.onAllNodesWithContentDescription(app.getString(R.string.secret_show)).assertCountEquals(0)
    private fun revealed(label: String): String {
        compose.onNodeWithContentDescription(app.getString(R.string.secret_show)).performScrollTo().performClick()
        return text(label)
    }
    private fun shortcut(label: String, key: Key, modifier: Key = Key.CtrlLeft, shift: Boolean = false) {
        field(label).performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        field(label).performKeyInput {
            keyDown(modifier)
            if (shift) keyDown(Key.ShiftLeft)
            pressKey(key)
            if (shift) keyUp(Key.ShiftLeft)
            keyUp(modifier)
        }
        compose.waitForIdle()
    }
    /** The field holds [expected] after each shortcut: looking only at the end would let a redo hide what an undo brought back. */
    private fun everyShortcut(label: String, expected: String) {
        shortcut(label, Key.Z)
        assertEquals("after undo", expected, text(label))
        shortcut(label, Key.Z, shift = true)
        assertEquals("after redo with Shift", expected, text(label))
        shortcut(label, Key.Y)
        assertEquals("after redo with Y", expected, text(label))
        shortcut(label, Key.Z, modifier = Key.MetaLeft)
        assertEquals("after undo with Meta", expected, text(label))
    }
    private fun paste(value: String) {
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("k", value))
        compose.onNodeWithText("Paste key").performScrollTo().performClick()
        compose.waitForIdle()
    }
    private fun pairingCode(token: String) {
        compose.onNodeWithText("Paste setup code").performScrollTo().performClick()
        compose.onNodeWithText("Paste complete setup JSON").performTextInput("""{"base_url":"https://gpu.example.com","api_key":"$token"}""")
        compose.onNodeWithText("Import code").performClick()
        compose.waitForIdle()
    }

    // The control: without it, the tests below would pass even if no shortcut reached a field at all.

    @Test fun `undo works in a field that is not secret, on the connection editor`() {
        editStored()
        field("Name").performTextReplacement("Another name")
        shortcut("Name", Key.Z)
        assertEquals("Groq", text("Name"))
    }

    @Test fun `undo works in a field that is not secret, on the server screen`() {
        serverScreen()
        field("Server address").performTextReplacement(elsewhere)
        shortcut("Server address", Key.Z)
        assertEquals("https://gpu.example.com", text("Server address"))
    }

    // The connection editor

    @Test fun `undo does not bring a cleared API key back`() {
        editStored()
        field("API key").performTextClearance()
        everyShortcut("API key", "")
    }

    @Test fun `undo does not bring the API key back after the address changed`() {
        editStored()
        field("Base URL").performTextReplacement(elsewhere)
        everyShortcut("API key", "")
    }

    @Test fun `undo does not bring the API key back after Paste key`() {
        editStored()
        field("API key").performTextInput("x")
        paste(otherKey)
        assertEquals(otherKey, revealed("API key"))
        everyShortcut("API key", otherKey)
    }

    @Test fun `the stored API key arriving in the field again has no show control`() {
        editStored()
        field("API key").performTextClearance()
        field("API key").performTextReplacement(storedKey)
        noShowButton()
        field("API key").performTextReplacement("${storedKey}x")
        noShowButton()
    }

    // The server screen

    @Test fun `undo does not bring a cleared token back`() {
        serverScreen()
        field("Pairing token").performTextClearance()
        everyShortcut("Pairing token", "")
    }

    @Test fun `undo does not bring the token back after the address changed`() {
        serverScreen()
        field("Server address").performTextReplacement(elsewhere)
        everyShortcut("Pairing token", "")
    }

    @Test fun `undo does not bring the token back after a pairing code`() {
        serverScreen()
        pairingCode("code-token")
        assertEquals("code-token", revealed("Pairing token"))
        everyShortcut("Pairing token", "code-token")
    }

    private fun storedTokenBackAtAnotherAddress() {
        serverScreen()
        field("Server address").performTextReplacement(elsewhere)
        field("Pairing token").performTextReplacement(storedToken)
        noShowButton()
    }

    private fun assertDropped() {
        assertEquals("", text("Pairing token"))
        compose.onNodeWithText(app.getString(R.string.server_token_cleared_note)).assertExists()
        assertEquals("https://gpu.example.com", Connections.get(app, PAIRED_SERVER_ID)!!.baseUrl)
    }

    @Test fun `the stored token is not saved for another address`() {
        storedTokenBackAtAnotherAddress()
        compose.onNodeWithText("Save and use my GPU server").performScrollTo().performClick()
        compose.waitForIdle()
        assertDropped()
    }

    @Test fun `the stored token is not tested against another address`() {
        storedTokenBackAtAnotherAddress()
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertDropped()
    }

    @Test fun `a token is a stored one once it is saved, so it has no show control`() {
        serverScreen()
        field("Pairing token").performTextClearance()
        field("Pairing token").performTextInput("new-token-value")
        compose.onNodeWithContentDescription(app.getString(R.string.secret_show)).assertExists()
        compose.onNodeWithText("Save and use my GPU server").performScrollTo().performClick()
        compose.waitForIdle()
        noShowButton()
        // And the new one is what stays tied to its address.
        field("Server address").performTextReplacement(elsewhere)
        field("Pairing token").performTextReplacement("new-token-value")
        noShowButton()
    }
}
