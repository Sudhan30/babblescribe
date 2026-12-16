package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The first run chooser: what a new install sees, where each choice leads, and who never sees it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FirstRunUiTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun reset() {
        compose.activity.appPrefs().edit().clear().commit()
        File(compose.activity.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(compose.activity, it) }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val file = File("../artifacts/screenshots", "$name.png")
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.length() > 5_000)
    }

    private val prefs get() = compose.activity.appPrefs()
    /** Nothing that says "setup chose something" may exist: no choice flag, model, route or server. */
    private fun assertNoSetupState() {
        listOf(FirstRun.KEY, "model_name", "use_local", "selected_speech_profile", "server_url", "server_enabled").forEach { assertFalse(it, prefs.contains(it)) }
        assertTrue(FirstRun.needed(compose.activity, prefs))
    }
    private val headline = "How should BabbleScribe hear you?"

    private fun showsChooser() {
        compose.onNodeWithText(headline).assertIsDisplayed()
        compose.onNodeWithText("On my phone").assertIsDisplayed()
        compose.onNodeWithText("My cloud key").assertIsDisplayed()
        compose.onNodeWithText("My GPU server").assertIsDisplayed()
    }

    @Test fun freshInstallShowsTheChooserBeforeAnyPairingUiInLight() {
        prefs.edit().putString("appearance", "Light").commit()
        compose.setContent { BabbleFlowApp(compose.activity) }
        showsChooser()
        compose.onNodeWithText("Your audio stays on this phone.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Use your own OpenAI, Groq or similar key", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Pair a GPU server with a setup code. Your audio goes to that server.").assertIsDisplayed()
        // Three separate cards, one per route.
        listOf("phone", "cloud", "server").forEach { compose.onNodeWithTag("first-run-card-$it").assertIsDisplayed() }
        // No Home, no pairing prompt and no bottom bar until a choice is made.
        compose.onNodeWithText("Choose a speech model to begin.").assertDoesNotExist()
        listOf(
            "Ready to listen.", "Allow the microphone to begin.", "Choose a speech connection to begin.",
            "Download a speech model to dictate on this phone.",
        ).forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        compose.onAllNodesWithText("Notes", useUnmergedTree = true).assertCountEquals(0)
        capture("14-first-run-light")
    }

    @Test fun freshInstallShowsTheChooserInDark() {
        prefs.edit().putString("appearance", "Dark").commit()
        compose.setContent { BabbleFlowApp(compose.activity) }
        showsChooser()
        capture("14-first-run-dark")
    }

    @Test fun onMyPhoneOpensTheModelStepAndStoresNothingYet() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Get a speech model").assertIsDisplayed()
        compose.onNodeWithText("Download recommended model").assertIsDisplayed()
        assertNoSetupState()
        assertTrue(FirstRun.needed(compose.activity, prefs))
        assertTrue(MODEL_CATALOG.none { ModelDownloader.isBusy(it) })
    }

    @Test fun backFromTheModelStepReturnsToTheChooserWithNothingStored() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Get a speech model").assertIsDisplayed()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.onNodeWithText(headline).assertIsDisplayed()
        assertNoSetupState()
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Another service or server").performScrollTo().performClick()
        compose.onAllNodesWithText("Connections").assertCountEquals(1)
        assertEquals("cloud", prefs.getString(FirstRun.PENDING_KEY, null))
    }

    @Test fun myCloudKeyOpensProviders() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Another service or server").performScrollTo().performClick()
        compose.onAllNodesWithText("Connections").assertCountEquals(1)
        // Not finished until a connection is saved.
        assertFalse(prefs.contains(FirstRun.KEY))
        assertEquals("cloud", prefs.getString(FirstRun.PENDING_KEY, null))
        compose.onNodeWithText(headline).assertDoesNotExist()
    }

    @Test fun backingOutOfConnectionsWithoutSavingShowsTheChooserAgain() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Another service or server").performScrollTo().performClick()
        compose.onAllNodesWithText("Connections").assertCountEquals(1)
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.onNodeWithText(headline).assertIsDisplayed()
        assertFalse(prefs.contains(FirstRun.KEY))
        assertTrue(FirstRun.needed(compose.activity, prefs))
    }

    @Test fun myOwnServerOpensPairing() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("My GPU server").performClick()
        compose.onNodeWithText("Enter the address by hand").performClick()
        // The chooser is gone and the pairing screen is up.
        compose.onNodeWithTag("first-run-card-server").assertDoesNotExist()
        compose.onAllNodesWithText("My GPU server").onFirst().assertExists()
        assertFalse(prefs.contains(FirstRun.KEY))
        assertEquals("server", prefs.getString(FirstRun.PENDING_KEY, null))
        compose.onNodeWithText(headline).assertDoesNotExist()
    }

    @Test fun anExistingInstallWithADownloadedModelSkipsTheChooser() {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(compose.activity, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("encoder"); File(this, "base-decoder.int8.onnx").writeText("decoder")
        }
        prefs.edit().putString("model_name", model.archive).commit()
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText(headline).assertDoesNotExist()
        compose.onNodeWithText("Download recommended model").assertDoesNotExist()
        compose.onNodeWithText("Get a speech model").assertDoesNotExist()
    }

    @Test fun anExistingInstallWithAPairedServerSkipsTheChooser() {
        prefs.edit().putString("server_url", "https://dictation.example.com").putBoolean("server_enabled", true).commit()
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText(headline).assertDoesNotExist()
    }

    @Test fun anExistingInstallWithAConfiguredRouteSkipsTheChooser() {
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        compose.activity.saveConnection(speech, "")
        compose.activity.activateSpeech(speech)
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText(headline).assertDoesNotExist()
    }

    @Test fun aDeepStartSkipsTheChooserWithoutStoringAChoice() {
        compose.setContent { BabbleFlowApp(compose.activity, "setup") }
        compose.onNodeWithText(headline).assertDoesNotExist()
        assertFalse(prefs.contains(FirstRun.KEY))
    }

    @Test fun settingsReopensTheChooserAndAChoiceReplacesIt() {
        prefs.edit().putString(FirstRun.KEY, "phone").commit()
        compose.setContent { BabbleFlowApp(compose.activity, "speech") }
        compose.onNodeWithText("How should BabbleScribe hear you?").assertIsDisplayed()
        compose.onNodeWithText("On my phone", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("OpenRouter").assertIsDisplayed()
        compose.onNodeWithText("Another service or server").assertDoesNotExist()
        // Dismissing the guided list keeps the phone route on the Speech page.
        compose.onNodeWithTag("choice-sheet").performTouchInput { swipeDown() }
        compose.waitForIdle()
        compose.onNodeWithText("How should BabbleScribe hear you?").assertIsDisplayed()
        // The page reads the real flow, which is still the phone.
        compose.onNodeWithText("On my phone", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun phoneChoiceWithOtherProvidersAsksFirstAndNamesThem() {
        val c = compose.activity
        val g = ProviderProfile("g", "Groq", "speech", "transcription", "https://g.example.com", "m", allowNoKey = true)
        c.saveConnection(g, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("g", addedAt = 1, model = "m"), FlowStep(PHONE_TARGET, addedAt = 0))))
        var chose: FirstRunChoice? = null
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme { SpeechChoiceContent({ chose = it }) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Use only this phone?").assertIsDisplayed()
        compose.onNodeWithText("BabbleScribe will stop using Groq for speech. You can turn it back on in Advanced, Speech flow.").assertIsDisplayed()
        assertEquals(null, chose)
        assertEquals(listOf("g", PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("g", PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Use only this phone").performClick()
        assertEquals(FirstRunChoice.PHONE, chose)
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET, "g"), steps.map { it.target })
        assertTrue(steps[0].enabled)
        assertFalse(steps[1].enabled)
    }

    /** Each capability line may say only what PRIVACY.md says about its route; this pins the sentence behind each claim. */
    @Test fun everyCapabilityLineIsBackedByThePrivacyPolicy() {
        val policy = java.io.File("../PRIVACY.md").readText()
        // Phone: "If you pick an on-phone model, recognition runs locally and no audio is sent."
        assertTrue(policy.contains("recognition runs locally and no audio is sent"))
        // Cloud: the provider "handles the data you send it under its own terms and privacy policy", with OpenAI and Groq named as examples.
        assertTrue(policy.contains("under its own terms and privacy policy") && policy.contains("OpenAI, Groq"))
        // Server: "if you pick a cloud or self-hosted speech route, the recorded audio is sent to that endpoint".
        assertTrue(policy.contains("cloud or self-hosted speech route, the recorded audio is sent to that endpoint"))
        // And the lines make no claim beyond those sentences.
        val lines = listOf(R.string.first_run_phone_line, R.string.first_run_cloud_line, R.string.first_run_server_line).map { compose.activity.getString(it, 150) }
        lines.forEach { line -> listOf("never", "encrypted", "delete", "anonymous", "no one", "nobody").forEach { assertFalse("$line says $it", line.lowercase().contains(it)) } }
    }

    @Test fun aFreshInstallMarksNoCard() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        showsChooser()
        compose.onNode(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Selected, true)).assertDoesNotExist()
    }

    @Test fun aCloudKeyConfirmedAfterTheModelWasReadyKeepsTheCloudRoute() {
        FakeAndroidKeyStore.install()
        try {
            val model = FirstRun.suggestedModel(prefs = prefs)
            // An installed model: choosing the phone activates it on the model step.
            ModelDownloader.modelDir(compose.activity, model).apply {
                mkdirs()
                File(this, "base-tokens.txt").writeText("a 0")
                File(this, "base-encoder.int8.onnx").writeText("enc")
                File(this, "base-decoder.int8.onnx").writeText("dec")
            }
            assertTrue(ModelDownloader.isInstalled(compose.activity, model))
            compose.setContent { BabbleFlowApp(compose.activity) }
            compose.onNodeWithText("On my phone").performClick()
            compose.waitForIdle()
            compose.activity.onBackPressedDispatcher.onBackPressed()
            compose.waitForIdle()
            compose.onNodeWithText("My cloud key").performClick()
            compose.onNodeWithText("Groq").performScrollTo().performClick()
            compose.onNodeWithText("API key").performTextInput("gsk_new_1")
            compose.onNodeWithText("Continue").performScrollTo().performClick()
            compose.onNodeWithText("Use for dictation").performClick()
            compose.waitForIdle()
            assertEquals(SpeechCard.CLOUD, SpeechFlows.choice(compose.activity).card)
            assertFalse(FirstRun.saved(prefs) == FirstRunChoice.PHONE)
        } finally { FakeAndroidKeyStore.remove() }
    }
}
