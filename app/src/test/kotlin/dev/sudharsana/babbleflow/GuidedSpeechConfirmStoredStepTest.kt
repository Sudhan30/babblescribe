package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The consent dialog for a Gemini connection must describe the step [SpeechFlows.useFirst] stores: a stored step of that connection wins over the
 * model and language the dialog was opened with, including its private session rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedSpeechConfirmStoredStepTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gemini = Connection("gem", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, preset = "Google Gemini")

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(c, false)
        Connections.save(c, gemini, "gemini-key")
    }

    @After fun teardown() {
        PhoneOnly.set(c, false)
        FakeAndroidKeyStore.remove()
    }

    private val skip get() = c.getString(R.string.speech_use_private_skip)
    private val use get() = c.getString(R.string.speech_use_private_use)

    private fun store(model: String, language: String, skipInPrivate: Boolean) {
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("gem", addedAt = 1, id = "g1", model = model, language = language, skipInPrivate = skipInPrivate))))
    }

    private fun show(model: String, language: String) {
        compose.setContent {
            BabbleFlowTheme(false) {
                GuidedSpeechConfirm(c, c.appPrefs(), gemini, "", writeConnection = false, isServer = false, confirmModel = model, confirmLanguage = language,
                    clipStamp = null, onConfirmed = {}, onDismiss = {})
            }
        }
    }

    @Test fun `a stored step on another model that allows private sessions shows the line that says they are sent`() {
        store("gemini-other-model", "auto", skipInPrivate = false)
        show(GeminiSpeechEngine.DEFAULT_MODEL, "auto")
        compose.onAllNodesWithText(use).assertCountEquals(1)
        compose.onAllNodesWithText(skip).assertCountEquals(0)
    }

    @Test fun `a stored step in another language that allows private sessions shows the line that says they are sent`() {
        store(GeminiSpeechEngine.DEFAULT_MODEL, "ta", skipInPrivate = false)
        show(GeminiSpeechEngine.DEFAULT_MODEL, "auto")
        compose.onAllNodesWithText(use).assertCountEquals(1)
        compose.onAllNodesWithText(skip).assertCountEquals(0)
    }

    @Test fun `with no stored step the dialog says private sessions are not sent, as a new step does`() {
        show(GeminiSpeechEngine.DEFAULT_MODEL, "auto")
        compose.onAllNodesWithText(skip).assertCountEquals(1)
        compose.onAllNodesWithText(use).assertCountEquals(0)
    }

    @Test fun `the dialog and useFirst agree on a stored step that sits out private sessions`() {
        store("gemini-other-model", "ta", skipInPrivate = true)
        assertEquals(true, SpeechFlows.confirmedStepFor(c, gemini, GeminiSpeechEngine.DEFAULT_MODEL, "auto").skipInPrivate)
        SpeechFlows.useFirst(c, "gem", model = GeminiSpeechEngine.DEFAULT_MODEL, language = "auto")
        assertEquals(true, SpeechFlows.load(c).steps.first().skipInPrivate)
    }
}
