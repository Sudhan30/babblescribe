package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class SpeechSettingsScreenTest {
    @get:Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val navigated = mutableListOf<String>()

    @org.junit.After fun removeKeyStore() { FakeAndroidKeyStore.remove() }

    @Before fun reset() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        File(c.filesDir, "models").deleteRecursively()
        PhoneOnly.set(c, false)
        navigated.clear()
    }

    private fun show(entries: List<TranscriptEntry> = emptyList()) {
        compose.setContent { BabbleFlowTheme(false) { SpeechSettingsScreen(c, c.appPrefs(), 0, entries) { navigated += it } } }
    }

    private fun installBase(): Model {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0")
            File(this, "base-encoder.int8.onnx").writeText("enc")
            File(this, "base-decoder.int8.onnx").writeText("dec")
        }
        c.appPrefs().edit().putString("model_name", model.archive).commit()
        return model
    }

    private fun speech(id: String, name: String, allowNoKey: Boolean = true) =
        ProviderProfile(id, name, "speech", "transcription", "https://$id.example.com/v1", "model-$id", allowNoKey = allowNoKey)

    private fun st(target: String, enabled: Boolean = true, held: Boolean = false) =
        FlowStep(target, enabled = enabled, held = held, addedAt = 1, model = if (target == PHONE_TARGET) "" else "model-$target")

    @Test fun `phone ready marks On my phone and opens Models`() {
        installBase()
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PHONE_TARGET))))
        show()
        compose.onNodeWithTag("first-run-card-phone").performScrollTo()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).assertIsSelected()
        compose.onNodeWithText("Models on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Whisper Base · on this phone").assertIsDisplayed()
        compose.onNodeWithText("Models on this phone").performClick()
        assertEquals(listOf(Routes.MODELS), navigated)
    }

    @Test fun `phone needs a model shows No model chosen yet`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PHONE_TARGET))))
        show()
        compose.onNodeWithText("Models on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No model chosen yet").assertIsDisplayed()
    }

    @Test fun `phone needs a download shows Download needed`() {
        val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        c.appPrefs().edit().putString("model_name", model.archive).commit()
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PHONE_TARGET))))
        show()
        compose.onNodeWithText("Whisper Base · Download needed").performScrollTo().assertIsDisplayed()
    }

    @Test fun `cloud with backup shows Ready and backup line`() {
        installBase()
        c.saveConnection(speech("or", "OpenRouter"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("or"), st(PHONE_TARGET))))
        show()
        compose.onNodeWithText("OpenRouter").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ready").assertIsDisplayed()
        compose.onNodeWithText("If OpenRouter cannot answer, this phone takes over.").assertIsDisplayed()
    }

    @Test fun `cloud alone offers Add this phone as a backup when a phone model is ready`() {
        installBase()
        c.saveConnection(speech("or", "OpenRouter"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("or"))))
        show()
        compose.onNodeWithText("Add this phone as a backup").performScrollTo().performClick()
        assertEquals(listOf("or", PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        compose.onNodeWithText("If OpenRouter cannot answer, this phone takes over.").performScrollTo().assertIsDisplayed()
    }

    @Test fun `server with backup shows Paired model and backup line`() {
        installBase()
        Connections.save(c, Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://gpu.example.com/v1", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, model = "whisper-large-v3"), st(PHONE_TARGET))))
        show()
        compose.onNodeWithText("Paired · Whisper large v3").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("If My GPU server cannot answer, this phone takes over.").assertIsDisplayed()
        compose.onNodeWithText("Paired · Whisper large v3").performClick()
        assertEquals(listOf(Routes.SERVER), navigated)
    }

    @Test fun `mixed state shows mixed row opening Speech flow`() {
        installBase()
        c.saveConnection(speech("or", "OpenRouter"), "")
        c.saveConnection(speech("groq", "Groq"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("or"), st("groq"), st(PHONE_TARGET))))
        show()
        compose.onNodeWithText("OpenRouter and 2 more").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Flow · OpenRouter, then Groq, then this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("OpenRouter and 2 more").performClick()
        assertEquals(listOf(Routes.FLOW), navigated)
    }

    @Test fun `nothing runs shows problem line under question`() {
        SpeechFlows.load(c)
        c.appPrefs().edit().putString(SpeechFlows.KEY, SpeechFlow(2, listOf(st("gone"))).json(2).toString()).commit()
        show()
        compose.onNodeWithText("Nothing can take a dictation right now. Choose one of these.").assertIsDisplayed()
    }

    @Test fun `held step shows Needs your OK row opening Speech flow`() {
        installBase()
        c.saveConnection(speech("or", "OpenRouter"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PHONE_TARGET), st("or", held = true))))
        show()
        compose.onNodeWithText("Needs your OK").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Waiting for your OK: OpenRouter").assertIsDisplayed()
        compose.onNodeWithText("Needs your OK").performClick()
        assertEquals(listOf(Routes.FLOW), navigated)
    }

    @Test fun `locked by On this phone only disables cloud and server cards with reason`() {
        installBase()
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PHONE_TARGET))))
        PhoneOnly.set(c, true)
        show()
        val reason = c.getString(R.string.po_stays)
        compose.onAllNodes(hasStateDescription(reason) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled)).assertCountEquals(2)
    }

    @Test fun `cloud off disables cloud card with reason`() {
        Connections.save(c, Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://gpu.example.com/v1", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st(PAIRED_SERVER_ID))))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        show()
        val reason = c.getString(R.string.speech_cloud_off_line)
        compose.onNode(hasStateDescription(reason)).assertIsNotEnabled()
    }

    @Test fun `tapping On my phone asks first when a service is on, switches it off without deleting, and opens Models when needed`() {
        c.saveConnection(speech("or", "OpenRouter"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("or"))))
        show()
        compose.onNodeWithText("On my phone").performScrollTo().performClick()
        compose.onNodeWithText("Use only this phone?").assertIsDisplayed()
        compose.onNodeWithText("BabbleScribe will stop using OpenRouter for speech. You can turn it back on in Advanced, Speech flow.").assertIsDisplayed()
        compose.onNodeWithText("Use only this phone").performClick()
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET, "or"), steps.map { it.target })
        assertTrue(steps[0].enabled)
        assertFalse(steps[1].enabled)
        assertEquals(listOf(Routes.MODELS), navigated)
    }

    @Test fun `failed phone choice shows error line and writes nothing`() {
        c.saveConnection(speech("or", "OpenRouter"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("or"))))
        val before = c.appPrefs().getString(SpeechFlows.KEY, null)
        val flaky = FlakyPrefsContext(c) { it == Prefs.FILE }
        compose.setContent { BabbleFlowTheme(false) { SpeechSettingsScreen(flaky, c.appPrefs(), 0) { navigated += it } } }
        compose.onNodeWithText("On my phone").performScrollTo().performClick()
        compose.onNodeWithText("Use only this phone").performClick()
        compose.onNodeWithText("Could not save the change on this phone. Try again.").performScrollTo().assertIsDisplayed()
        assertEquals(before, c.appPrefs().getString(SpeechFlows.KEY, null))
    }

    @Test fun `failed backup add shows Could not add it`() {
        installBase()
        c.saveConnection(speech("or", "OpenRouter"), "")
        val withGone = SpeechFlow(2, listOf(st("or"), st("gone", enabled = false)))
        c.appPrefs().edit().putString(SpeechFlows.KEY, withGone.json(2).toString()).commit()
        show()
        compose.onNodeWithText("Add this phone as a backup").performScrollTo().performClick()
        compose.onNodeWithText("Could not add it").performScrollTo().assertIsDisplayed()
    }

    @Test fun `Models screen shows Could not add it when usePhone throws`() {
        installBase()
        c.appPrefs().edit().remove("model_name").commit()
        c.saveConnection(speech("or", "OpenRouter"), "")
        val withGone = SpeechFlow(2, listOf(st("or"), st("gone", enabled = false)))
        c.appPrefs().edit().putString(SpeechFlows.KEY, withGone.json(2).toString()).commit()
        compose.setContent { BabbleFlowTheme(false) { ModelsScreenFor(c, c.appPrefs(), 0, null) {} } }
        compose.onNodeWithText("Use").performScrollTo().performClick()
        compose.onNodeWithText("Could not add it").performScrollTo().assertIsDisplayed()
    }

    @Test fun `in the mixed state the first service is not asked for a key it already has`() {
        FakeAndroidKeyStore.install()
        val groq = Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
        val openai = Connection("o1", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", preset = "OpenAI")
        Connections.save(c, groq, "gsk_1")
        Connections.save(c, openai, "sk-1")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("g1", addedAt = 1, model = "whisper-large-v3"), FlowStep("o1", addedAt = 1, model = "gpt-transcribe"))))
        show()
        compose.onNodeWithText("My cloud key").performScrollTo().performClick()
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("Use Groq for dictation?").assertIsDisplayed()
    }

    @Test fun `choosing On my phone from Settings stores the phone as the setup choice and suggests a model`() {
        FakeAndroidKeyStore.install()
        c.saveConnection(speech("groq", "Groq"), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(st("groq"))))
        c.appPrefs().edit().putString(FirstRun.KEY, "cloud").commit()
        show()
        compose.onNodeWithTag("first-run-card-phone").performScrollTo().performClick()
        compose.onNodeWithText(c.getString(R.string.first_run_phone_only_confirm)).performClick()
        compose.waitForIdle()
        assertEquals(FirstRunChoice.PHONE, FirstRun.saved(c.appPrefs()))
        assertTrue(c.appPrefs().getString("model_name", "").orEmpty().isNotBlank())
    }
}
