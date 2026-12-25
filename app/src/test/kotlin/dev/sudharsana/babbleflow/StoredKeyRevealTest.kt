package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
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
import java.io.File

/**
 * A key or server token read back from storage stays masked with no show control, in both editors, until the field was emptied, or replaced by Paste key, a sign in or a pairing code.
 * A value that was revealed is masked again when the app goes to the background.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StoredKeyRevealTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val storedKey = "gsk_storedstoredstoredstored1234"
    private val otherKey = "gsk_pastedpastedpastedpasted5678"
    private val storedToken = "stored-server-token-value"
    private val show get() = app.getString(R.string.secret_show)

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
        PairedForgets.resetForTest()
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
    private fun showButtons() = compose.onAllNodesWithContentDescription(show)
    private fun masked(label: String, value: String) {
        val shown = text(label)
        assertEquals(value.length, shown.length)
        assertTrue("every character is a mask", shown.toSet().size == 1 && shown.first() !in value)
    }
    private fun background() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }
    /** What a screen reader is given for the field. */
    private fun spoken(label: String): AccessibilityNodeInfo {
        val node = field(label).fetchSemanticsNode()
        return (node.root as ViewRootForTest).view.accessibilityNodeProvider!!.createAccessibilityNodeInfo(node.id)!!
    }

    @Test fun `a stored API key has no show control, and editing it does not bring one back`() {
        editStored()
        showButtons().assertCountEquals(0)
        masked("API key", storedKey)
        field("API key").performTextInput("x")
        showButtons().assertCountEquals(0)
        masked("API key", storedKey + "x")
        field("API key").performTextReplacement(storedKey.dropLast(1))
        showButtons().assertCountEquals(0)
    }

    @Test fun `once a stored API key field was emptied, what is typed can be shown`() {
        editStored()
        field("API key").performTextClearance()
        field("API key").performTextInput("typed-key")
        compose.onNodeWithContentDescription(show).performScrollTo().performClick()
        assertEquals("typed-key", text("API key"))
    }

    @Test fun `Paste key replaces a stored key whole, so the pasted one can be shown`() {
        editStored()
        // The paste button appears once the field is being edited.
        field("API key").performTextInput("x")
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("k", otherKey))
        compose.onNodeWithText("Paste key").performScrollTo().performClick()
        compose.onNodeWithContentDescription(show).performScrollTo().performClick()
        assertEquals(otherKey, text("API key"))
    }

    @Test fun `the screen reader gets no character of a stored API key`() {
        editStored()
        val info = spoken("API key")
        assertTrue(info.isPassword)
        val heard = listOfNotNull(info.text, info.contentDescription, info.hintText).joinToString()
        assertFalse("no part of the key is spoken: $heard", heard.contains("stored"))
        assertTrue("the field keeps its label", field("API key").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "API key" })
    }

    @Test fun `a revealed API key is masked again after the app was in the background`() {
        editStored()
        field("API key").performTextClearance()
        field("API key").performTextInput("typed-key")
        compose.onNodeWithContentDescription(show).performScrollTo().performClick()
        assertEquals("typed-key", text("API key"))
        background()
        masked("API key", "typed-key")
    }

    @Test fun `a stored pairing token has no show control, and editing it does not bring one back`() {
        serverScreen()
        showButtons().assertCountEquals(0)
        masked("Pairing token", storedToken)
        field("Pairing token").performTextInput("x")
        showButtons().assertCountEquals(0)
        val info = spoken("Pairing token")
        assertTrue(info.isPassword)
        assertFalse(info.text?.toString().orEmpty().contains("stored"))
    }

    @Test fun `once the token field was emptied, what is typed can be shown, and is masked again after the background`() {
        serverScreen()
        field("Pairing token").performTextClearance()
        field("Pairing token").performTextInput("typed-token")
        compose.onNodeWithContentDescription(show).performScrollTo().performClick()
        assertEquals("typed-token", text("Pairing token"))
        background()
        masked("Pairing token", "typed-token")
    }

    @Test fun `a pairing code that carries the stored token keeps it hidden`() {
        serverScreen()
        compose.onNodeWithText("Paste setup code").performScrollTo().performClick()
        compose.onNodeWithText("Paste complete setup JSON").performTextInput("""{"base_url":"https://gpu.example.com","api_key":"$storedToken"}""")
        compose.onNodeWithText("Import code").performClick()
        showButtons().assertCountEquals(0)
        masked("Pairing token", storedToken)
    }

    @Test fun `the forget dialog speaks of waiting server copies only when there are some`() {
        serverScreen()
        compose.onNodeWithText("Forget this server").performScrollTo().performClick()
        compose.onAllNodesWithText("still waiting to be deleted", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Keep server").performClick()
        File(app.noBackupFilesDir, "voice-deletions/waiting").mkdirs()
        compose.onNodeWithText("Forget this server").performScrollTo().performClick()
        compose.onNodeWithText("still waiting to be deleted", substring = true).assertExists()
        File(app.noBackupFilesDir, "voice-deletions").deleteRecursively()
    }

    @Test fun `a pairing code replaces the stored token whole, so the new one can be shown`() {
        serverScreen()
        compose.onNodeWithText("Paste setup code").performScrollTo().performClick()
        compose.onNodeWithText("Paste complete setup JSON").performTextInput("""{"base_url":"https://gpu.example.com","api_key":"code-token"}""")
        compose.onNodeWithText("Import code").performClick()
        compose.onNodeWithContentDescription(show).performScrollTo().performClick()
        assertEquals("code-token", text("Pairing token"))
    }
}
