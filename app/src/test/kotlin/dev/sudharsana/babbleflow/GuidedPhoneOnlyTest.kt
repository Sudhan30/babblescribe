package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * S5: On this phone only makes zero network/sign-in/model-list calls on the guided path and refuses at the confirm on all three ways in
 * (new key, saved service, server). Phone and my server only refuses the cloud confirm.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedPhoneOnlyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        PhoneOnly.set(c, false)
    }

    @After fun teardown() {
        PhoneOnly.set(c, false)
        GuidedKeyChecks.run = { connection, key -> KeyCheck.checkKey(connection, key) }
        BrowserPanel.endSession(c)
        FakeAndroidKeyStore.remove()
    }

    @Test fun `On this phone only blocks key check and confirm on new cloud key`() {
        var checkCalls = 0
        GuidedKeyChecks.run = { _, _ -> checkCalls++; KeyCheckResult.Works }
        var closed = false
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = { closed = true })
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        PhoneOnly.set(c, true)
        compose.onNodeWithText("API key").performTextInput("gsk_test_12345")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.share_sheet_block_phone_only)).assertIsDisplayed()
        assertEquals(0, checkCalls)
        assertTrue(!closed)
        assertTrue(Connections.all(c).isEmpty())
    }

    @Test fun `On this phone only blocks confirm on saved service`() {
        val groq = Connection("groq-1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        Connections.save(c, groq, "gsk_saved_1")
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        PhoneOnly.set(c, true)
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.share_sheet_block_phone_only)).assertIsDisplayed()
        assertTrue(SpeechFlows.load(c).steps.none { it.target == "groq-1" })
    }

    @Test fun `On this phone only blocks confirm on guided server path`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedServerPath(c, prefs, onByHand = {}, onConfirmed = {}, onClose = {})
            }
        }
        val code = """{"version":1,"base_url":"https://gpu.example.org/v1","api_key":"tok-1","model":"whisper-large-v3","language":"auto"}"""
        compose.onNodeWithTag("guided-server-code-field").performTextInput(code)
        compose.onNodeWithText("Import code").performClick()
        PhoneOnly.set(c, true)
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.share_sheet_block_phone_only)).assertIsDisplayed()
        assertTrue(Connections.get(c, PAIRED_SERVER_ID) == null)
    }

    @Test fun `Phone and my server only blocks cloud confirm`() {
        SpeechFlows.setCloudAllowed(c, false)
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_test_12345")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.onNodeWithText(c.getString(R.string.speech_cloud_off_line)).assertIsDisplayed()
        assertTrue(Connections.all(c).isEmpty())
    }
}
