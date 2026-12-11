package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PlainKeyFormTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val realRun = GuidedKeyChecks.run

    @Before fun reset() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(c, false)
        OpenRouterSignIn.dismissNotice()
        BrowserPanel.endSession(c)
    }

    @After fun restore() {
        GuidedKeyChecks.run = realRun
        PhoneOnly.set(c, false)
        OpenRouterSignIn.dismissNotice()
        BrowserPanel.endSession(c)
    }

    @Test fun `only the listed controls exist and expert fields are absent`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText("Groq").assertIsDisplayed()
        compose.onNodeWithText(PresetNotes.text(c, groq)).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.paste_key)).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsDisplayed()

        // Expert editor controls must not appear on the plain key form.
        for (absent in listOf(
            c.getString(R.string.prv_name),
            c.getString(R.string.prv_base_url),
            c.getString(R.string.prv_test_connection),
            c.getString(R.string.prv_sample_model),
            c.getString(R.string.prv_advanced),
            c.getString(R.string.prv_editor_learn),
        )) {
            compose.onNodeWithText(absent).assertDoesNotExist()
        }
    }

    @Test fun `new service uses unique preset name and preset address`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        Connections.save(c, Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, groq.baseUrl), "gsk_old")
        var continued: Connection? = null
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { conn, _, _ -> continued = conn }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).performTextInput("gsk_new_123")
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).performClick()
        assertEquals("Groq 2", continued?.name)
        assertEquals(groq.baseUrl, continued?.baseUrl)
    }

    @Test fun `saved service keeps its stored name and address`() {
        val deepgram = CONNECTION_PRESETS.first { it.title == "Deepgram" }
        val regional = Connection("dg1", "Deepgram EU", ConnectionKind.DEEPGRAM, "https://api.eu.deepgram.com/v1")
        Connections.save(c, regional, "dg_old")
        var continuedSaved: Connection? = null
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = regional, preset = deepgram, onContinue = { conn, _, _ -> continuedSaved = conn }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).performTextInput("dg_new_123")
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).performClick()
        assertEquals("Deepgram EU", continuedSaved?.name)
        assertEquals("https://api.eu.deepgram.com/v1", continuedSaved?.baseUrl)
    }

    @Test fun `key check goes to the service's own host and nowhere else`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        val askedUrls = mutableListOf<String>()
        GuidedKeyChecks.run = { conn, _ -> askedUrls += conn.baseUrl; KeyCheckResult.Works }
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("k", "gsk_valid_shape_12345"))
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.paste_key)).performClick()
        compose.waitUntilIdling { askedUrls.isNotEmpty() }
        assertEquals(listOf(groq.baseUrl), askedUrls)
        compose.onNodeWithText(c.getString(R.string.key_check_works)).assertIsDisplayed()
    }

    @Test fun `key is not in saved state and after recreation the field is empty with paste_key_again`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).performTextInput("gsk_secret_999")
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsEnabled()

        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(c.getString(R.string.paste_key_again)).assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsNotEnabled()
    }

    @Test fun `a revealed key is hidden again when the activity stops`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).performTextInput("gsk_secret_999")
        compose.onNodeWithContentDescription("Show").performClick()
        compose.onNodeWithContentDescription("Hide").assertIsDisplayed()

        compose.runOnUiThread {
            val reg = c.lifecycle as LifecycleRegistry
            reg.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            reg.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Show").assertIsDisplayed()
    }

    @Test fun `clipboard is cleared after confirm only when it still holds the pasted item`() {
        val prefs = c.appPrefs()
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("k", "gsk_pasted_12345"))
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.Works }
        var confirmed = false
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = { confirmed = true }, onClose = {})
            }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.paste_key)).performClick()
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).performClick()
        compose.onNodeWithText(c.getString(R.string.speech_use_confirm)).performClick()
        compose.waitUntilIdling { confirmed }
        assertFalse(clipboard.hasPrimaryClip() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "gsk_pasted_12345")
    }

    @Test fun `wrong shape key is not sent without Check anyway and On this phone only sends nothing`() {
        val openRouter = CONNECTION_PRESETS.first { it.title == "OpenRouter" }
        var checks = 0
        GuidedKeyChecks.run = { _, _ -> checks++; KeyCheckResult.Works }
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("k", "gsk_wrong_for_or"))
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = openRouter, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.paste_key)).performClick()
        assertEquals(0, checks)
        compose.onNodeWithText(c.getString(R.string.paste_key_check_anyway)).assertIsDisplayed()

        PhoneOnly.set(c, true)
        compose.onNodeWithText(c.getString(R.string.paste_key_check_anyway)).performClick()
        assertEquals(0, checks)
        compose.onNodeWithText(c.getString(R.string.key_check_phone_only)).assertIsDisplayed()
    }

    @Test fun `Continue is enabled by a key even on a rejected check`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        GuidedKeyChecks.run = { _, _ -> KeyCheckResult.Rejected(ConnectionNote.KEY_NOT_ACCEPTED) }
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("k", "gsk_rejected_12345"))
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsNotEnabled()
        compose.onNodeWithText(c.getString(R.string.paste_key)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.key_check_rejected)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsEnabled()
    }

    @Test fun `Continue is enabled immediately for a service with no key check`() {
        val sarvam = CONNECTION_PRESETS.first { it.title == "Sarvam" }
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = sarvam, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsNotEnabled()
        compose.onNodeWithText(c.getString(R.string.prv_api_key)).performTextInput("srv_123")
        compose.onNodeWithText(c.getString(R.string.l10n_su_g_continue)).assertIsEnabled()
    }

    @Test fun `key check shows headline only and a thrown check shows Could not check the key`() {
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        GuidedKeyChecks.run = { _, _ -> throw IllegalStateException("secret internal boom") }
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("k", "gsk_throw_12345"))
        compose.setContent {
            BabbleFlowTheme(false) {
                PlainKeyForm(c, existing = null, preset = groq, onContinue = { _, _, _ -> }, close = {})
            }
        }
        compose.onNodeWithText(c.getString(R.string.paste_key)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.key_check_could_not)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(c.getString(R.string.key_check_could_not)).assertIsDisplayed()
        compose.onNodeWithText("secret internal boom", substring = true).assertDoesNotExist()
    }
}
