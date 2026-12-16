package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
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
 * S5: Guided server path tests covering code import -> confirm, HTTPS-only resource in Play, ON_STOP hiding revealed code,
 * rollback of remembered server record and token, already-paired server with no step using blank model, rotation on paired confirm,
 * and "Enter the address by hand" in Settings and first run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedServerPathTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()

    private val validCode = """{"version":1,"base_url":"https://gpu.example.org/v1","api_key":"tok-new","model":"whisper-large-v3","language":"auto"}"""

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
    }

    @After fun teardown() {
        FakeAndroidKeyStore.remove()
    }

    @Test fun `setup code pairs server first and Not now leaves state unchanged`() {
        var closed = false
        var confirmed = false
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedServerPath(c, prefs, onByHand = {}, onConfirmed = { confirmed = true }, onClose = { closed = true })
            }
        }
        compose.onNodeWithTag("guided-server-code-field").performTextInput(validCode)
        compose.onNodeWithText("Import code").performClick()
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
        compose.onNodeWithText("Not now").performClick()
        assertTrue(closed)
        assertFalse(confirmed)
        assertNull(Connections.get(c, PAIRED_SERVER_ID))
    }

    @Test fun `plain HTTP code shows server_code_https_only when Play forbids HTTP`() {
        if (!Distribution.allowPlainHttp) {
            compose.setContent {
                BabbleFlowTheme(false) {
                    GuidedServerPath(c, prefs, onByHand = {}, onConfirmed = {}, onClose = {})
                }
            }
            val httpCode = """{"version":1,"base_url":"http://gpu.example.org/v1","api_key":"tok-1","model":"whisper-large-v3","language":"auto"}"""
            compose.onNodeWithTag("guided-server-code-field").performTextInput(httpCode)
            compose.onNodeWithText("Import code").performClick()
            compose.onNodeWithText(c.getString(R.string.server_code_https_only)).assertIsDisplayed()
        }
    }

    private val oldServer = Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://old.example.org/v1", allowNoKey = false)
    private val newServer = Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://new.example.org/v1", allowNoKey = false)

    private var armedRefusal = false

    private fun showServerConfirm() {
        Connections.save(c, oldServer, "tok-old")
        val host = FlakyPrefsContext(c) { name -> name == Prefs.FILE && armedRefusal }
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedSpeechConfirm(
                    host, prefs, newServer, "tok-new", writeConnection = true, isServer = true, confirmModel = "whisper-large-v3", confirmLanguage = "auto",
                    clipStamp = null, onConfirmed = {}, onDismiss = {},
                )
            }
        }
    }

    @Test fun `failed confirm restores remembered server record and token together`() {
        showServerConfirm()
        FakeAndroidKeyStore.failGetKey = { Throwable().stackTrace.any { it.methodName == "useFirst" } }
        compose.onNodeWithText("Use for dictation").performClick()
        FakeAndroidKeyStore.failGetKey = null
        compose.onNodeWithText(c.getString(R.string.flowscr_err_add), substring = true).assertIsDisplayed()
        compose.onAllNodesWithText(c.getString(R.string.l10n_srv_check_details), substring = true).assertCountEquals(0)
        assertEquals("https://old.example.org/v1", Connections.get(c, PAIRED_SERVER_ID)?.baseUrl)
        assertEquals("tok-old", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
    }

    @Test fun `the old token survives when the Keystore fails at the key write and again during the undo`() {
        showServerConfirm()
        FakeAndroidKeyStore.failGetKey = {
            Throwable().stackTrace.any { it.className.endsWith("Connections") && (it.methodName == "save" || it.methodName.startsWith("discard")) }
        }
        compose.onNodeWithText("Use for dictation").performClick()
        FakeAndroidKeyStore.failGetKey = null
        compose.onNodeWithText(c.getString(R.string.flowscr_err_add), substring = true).assertIsDisplayed()
        assertEquals("https://old.example.org/v1", Connections.get(c, PAIRED_SERVER_ID)?.baseUrl)
        assertEquals("tok-old", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
    }

    @Test fun `a refused undo does not crash the tap and the person is told to check the connection`() {
        showServerConfirm()
        FakeAndroidKeyStore.failGetKey = { Throwable().stackTrace.any { it.methodName == "useFirst" }.also { if (it) armedRefusal = true } }
        compose.onNodeWithText("Use for dictation").performClick()
        FakeAndroidKeyStore.failGetKey = null
        compose.onNodeWithText(c.getString(R.string.l10n_srv_check_details), substring = true).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.flowscr_err_add), substring = true).assertIsDisplayed()
        // Nothing was restored after the refusal, and no old key sits beside the new address.
        assertNull(SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID).raw)
    }

    @Test fun `already paired server with no step goes straight to confirm with blank model and survives rotation`() {
        Connections.pairServer(c, "My GPU server", "https://gpu.example.org/v1", "tok-1", false, "whisper-large-v3", "auto")
        val state = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var confirmed = false
        state.setContent {
            BabbleFlowTheme(false) {
                GuidedServerPath(c, prefs, onByHand = {}, onConfirmed = { confirmed = true }, onClose = {})
            }
        }
        compose.onNodeWithText("Use My GPU server for dictation?").assertIsDisplayed()
        state.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Use My GPU server for dictation?").assertIsDisplayed()
        compose.onNodeWithText("Use for dictation").performClick()
        assertTrue(confirmed)
        val first = SpeechFlows.load(c).steps.first()
        assertEquals(PAIRED_SERVER_ID, first.target)
        assertEquals("", first.model)
    }

    @Test fun `Enter the address by hand in Settings writes nothing to FirstRun`() {
        prefs.edit().remove(FirstRun.PENDING_KEY).commit()
        var byHand = false
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedServerPath(c, prefs, onByHand = { byHand = true }, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Enter the address by hand").performClick()
        assertTrue(byHand)
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
    }

    @Test fun `Enter the address by hand in first run notes pending and saving lands on Step 2 of 4`() {
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent { BabbleFlowApp(c) }
        compose.onNodeWithText("My GPU server").performClick()
        compose.onNodeWithText("Enter the address by hand").performClick()
        assertEquals("server", prefs.getString(FirstRun.PENDING_KEY, null))
        compose.onNodeWithText("Server address").performTextInput("https://gpu.example.org/v1")
        compose.onNodeWithText("Pairing token").performTextInput("tok-hand")
        compose.onNodeWithText(c.getString(R.string.server_save_and_use)).performScrollTo().performClick()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `revealed code is hidden again when activity stops`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedServerPath(c, prefs, onByHand = {}, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithContentDescription("Show", substring = true).performClick()
        compose.onNodeWithContentDescription("Hide", substring = true).assertExists()
        // Move lifecycle to STOPPED via instrumentation/lifecycle registry?
        // In Robolectric, compose.activity.lifecycle is LifecycleRegistry; simulate ON_STOP via ActivityScenario or LifecycleRegistry:
        compose.runOnIdle {
            val reg = c.lifecycle as androidx.lifecycle.LifecycleRegistry
            reg.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            reg.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Show", substring = true).assertExists()
    }
}
