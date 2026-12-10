package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/**
 * What the connection editor shows for a save, a test and a key check (ADR 0018): the phone's language, no raw HTTP code, and no word of an
 * exception or an answer. No request leaves the machine: the editor's key checker is replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectionEditorMessagesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val marker = "ZEBRAMARKER"
    private val goodKey = "gsk_abcdefghijklmnopqrstuvwxyz1234"
    private var saved = 0

    @Before fun setUp() {
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(app, false)
        saved = 0
    }

    @After fun tearDown() {
        FakeAndroidKeyStore.remove()
        GuidedKeyChecks.run = { connection, key -> KeyCheck.checkKey(connection, key) }
        PhoneOnly.set(app, false)
    }

    private fun show(save: (Connection, Boolean) -> Unit = { _, _ -> saved++ }) =
        compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, null, groq, save, {}) } }

    private fun typeKey(text: String) { compose.onNodeWithText(app.getString(R.string.prv_api_key)).performTextInput(text) }
    private fun tap(label: Int) { compose.onNodeWithText(app.getString(label)).performScrollTo().performClick() }
    private fun shown(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun markerOnScreen() = compose.onAllNodesWithText(marker, substring = true).fetchSemanticsNodes().size

    @Test fun `under Spanish a save with a bad key says so in Spanish, not English`() {
        show()
        typeKey("clave con espacio")
        tap(R.string.prv_save_connection)
        val spanish = app.getString(R.string.cm_key_characters)
        shown(spanish)
        assertEquals("La clave tiene caracteres que una clave nunca tiene. Vuelve a pegarla.", spanish)
        compose.onAllNodesWithText("The key has characters", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Invalid API key", substring = true).assertCountEquals(0)
        assertEquals("nothing was saved", 0, saved)
        assertTrue(Connections.all(app).isEmpty())
    }

    @Test fun `under Spanish a save with no key says what to enter, in Spanish`() {
        show()
        tap(R.string.prv_save_connection)
        shown(app.getString(R.string.cm_key_needed))
        compose.onAllNodesWithText("Enter an API key", substring = true).assertCountEquals(0)
    }

    @Test fun `under Spanish a duplicate name is named in Spanish with the user's own name`() {
        Connections.save(app, Connection("other", "Groq", ConnectionKind.OPENAI_COMPATIBLE, groq.baseUrl, preset = "Groq"), goodKey)
        show()
        compose.onNodeWithText(app.getString(R.string.prv_name)).performTextReplacement("Groq")
        typeKey(goodKey)
        tap(R.string.prv_save_connection)
        shown(app.getString(R.string.cm_name_taken, "Groq"))
        compose.onAllNodesWithText("You already have", substring = true).assertCountEquals(0)
    }

    @Test fun `a key check the service rejected shows the Spanish headline with no service words`() {
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.Rejected(ConnectionNote.KEY_NOT_ACCEPTED) }
        show()
        typeKey(goodKey)
        tap(R.string.prv_test_connection)
        shown(app.getString(R.string.cm_key_not_accepted, "Groq"))
    }

    @Test fun `a key check that found the service busy says so in Spanish`() {
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.CouldNotCheck(ConnectionNote.BUSY, FailureKind.RATE_LIMITED) }
        show()
        typeKey(goodKey)
        tap(R.string.prv_test_connection)
        shown(app.getString(R.string.cm_busy))
        compose.onAllNodesWithText("The service is busy", substring = true).assertCountEquals(0)
    }

    // Nothing from an exception reaches the screen, whatever the screen's language.

    @Test @Config(qualifiers = "w412dp-h892dp-xhdpi") fun `the words of an exception thrown while testing never reach the status line`() {
        GuidedKeyChecks.run = { _, _ -> throw IllegalStateException("$marker HTTP 500 stack words") }
        show()
        typeKey(goodKey)
        tap(R.string.prv_test_connection)
        shown(app.getString(R.string.prv_could_not_connect))
        assertEquals(0, markerOnScreen())
        compose.onAllNodesWithText("500", substring = true).assertCountEquals(0)
    }

    @Test @Config(qualifiers = "w412dp-h892dp-xhdpi") fun `the words of an exception thrown while saving never reach the status line`() {
        show(save = { _, _ -> throw RuntimeException("$marker could not write /data/secret/path") })
        typeKey(goodKey)
        tap(R.string.prv_save_connection)
        shown(app.getString(R.string.prv_check_connection))
        assertEquals(0, markerOnScreen())
        compose.onAllNodesWithText("/data", substring = true).assertCountEquals(0)
    }

    @Test @Config(qualifiers = "w412dp-h892dp-xhdpi") fun `an IO failure while testing says the service could not be reached, with none of its words`() {
        GuidedKeyChecks.run = { _, _ -> throw java.io.IOException("$marker connection reset by 10.1.2.3") }
        show()
        typeKey(goodKey)
        tap(R.string.prv_test_connection)
        shown(app.getString(R.string.cm_cannot_reach))
        assertEquals(0, markerOnScreen())
        compose.onAllNodesWithText("10.1.2.3", substring = true).assertCountEquals(0)
    }
}
