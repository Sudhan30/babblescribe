package dev.sudharsana.babbleflow

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirstRunTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    @get:Rule val arm = ArmDeviceRule()

    @Before fun reset() {
        prefs.edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
    }

    private fun install(archive: String) {
        val model = MODEL_CATALOG.first { it.archive == archive }
        ModelDownloader.modelDir(c, model).apply {
            mkdirs()
            File(this, "a-tokens.txt").writeText("a 0"); File(this, "a-encoder.int8.onnx").writeText("e"); File(this, "a-decoder.int8.onnx").writeText("d")
        }
        assertTrue(ModelDownloader.isInstalled(c, model))
    }

    @Test fun `a fresh install needs the chooser`() {
        assertTrue(FirstRun.needed(c, prefs))
        assertNull(FirstRun.saved(prefs))
        // Table row 1: the card never says "Not chosen yet". The function reads the flow, which holds the phone with no model.
        val choice = SpeechFlows.choice(c)
        assertEquals(SpeechCard.PHONE, choice.card)
        assertEquals(SpeechStatus.NEEDS_MODEL, choice.status)
    }

    @Test fun `a cloud or server choice alone finishes nothing and leaves use_local alone`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        assertNull(FirstRun.saved(prefs))
        assertFalse(prefs.contains("use_local"))
        assertTrue(FirstRun.needed(c, prefs))
        FirstRun.choose(prefs, FirstRunChoice.SERVER)
        assertNull(FirstRun.saved(prefs))
        assertTrue(FirstRun.needed(c, prefs))
    }

    @Test fun `saving a connection finishes a pending cloud choice and leaves use_local alone`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        assertTrue(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD))
        assertEquals(FirstRunChoice.CLOUD, FirstRun.saved(prefs))
        assertFalse(prefs.contains("use_local"))
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
    }

    @Test fun `the marked card is derived from the flow, so neither the saved choice nor a mirror reset can flip it`() {
        assertEquals(SpeechCard.PHONE, SpeechFlows.choice(c).card)
        FirstRun.choose(prefs, FirstRunChoice.CLOUD); FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)
        assertEquals("the saved choice alone changes nothing (row 24)", SpeechCard.PHONE, SpeechFlows.choice(c).card)
        val cloud = Connection("cloudy", "Cloudy", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.com/v1", allowNoKey = true)
        Connections.save(c, cloud, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("cloudy", addedAt = 1, model = "m"), FlowStep(PHONE_TARGET, addedAt = 0))))
        assertEquals(SpeechCard.CLOUD, SpeechFlows.choice(c).card)
        prefs.edit().putBoolean("use_local", true).commit() // what mirrorSpeech does on the next flow save
        assertEquals(SpeechCard.CLOUD, SpeechFlows.choice(c).card)
        prefs.edit().putString(FirstRun.KEY, "phone").commit()
        assertEquals("the saved choice is never read", SpeechCard.CLOUD, SpeechFlows.choice(c).card)
    }

    @Test fun `activating a phone model clears a stale pending cloud choice`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        val model = FirstRun.suggestedModel(Locale.US)
        GuidedSetup.activate(c, prefs, model)
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
        assertFalse(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD))
        assertEquals(FirstRunChoice.PHONE, FirstRun.saved(prefs))
        // The early return path (already active) clears it too.
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        GuidedSetup.activate(c, prefs, model)
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
    }

    @Test fun `saving finishes only the choice that is pending`() {
        assertFalse(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)) // nothing pending
        FirstRun.choose(prefs, FirstRunChoice.SERVER)
        assertFalse(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)) // another route was chosen
        assertNull(FirstRun.saved(prefs))
        assertTrue(FirstRun.completeSaved(prefs, FirstRunChoice.SERVER))
        assertEquals(FirstRunChoice.SERVER, FirstRun.saved(prefs))
    }

    @Test fun `a later phone choice drops a pending cloud choice`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        FirstRun.choose(prefs, FirstRunChoice.PHONE, Locale.US)
        assertFalse(FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD))
        assertEquals(FirstRunChoice.PHONE, FirstRun.saved(prefs))
    }

    @Test fun `a stored choice means the chooser never returns`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        FirstRun.completeSaved(prefs, FirstRunChoice.CLOUD)
        assertFalse(FirstRun.needed(c, prefs))
        assertEquals(FirstRunChoice.CLOUD, FirstRun.saved(prefs))
        assertEquals("On my phone", speechChoiceTitle(c, SpeechFlows.choice(c))) // the title reads the real flow, which is still the phone
    }

    @Test fun `each choice opens its own screen`() {
        assertEquals(Routes.MODELS, FirstRun.choose(prefs, FirstRunChoice.PHONE))
        assertEquals(Routes.PROVIDERS, FirstRun.choose(prefs, FirstRunChoice.CLOUD))
        assertEquals(Routes.SERVER, FirstRun.choose(prefs, FirstRunChoice.SERVER))
    }

    @Test fun `existing installs with a downloaded and selected model skip the chooser`() {
        install("sherpa-onnx-whisper-base")
        prefs.edit().putString("model_name", "sherpa-onnx-whisper-base").commit()
        assertFalse(FirstRun.needed(c, prefs))
    }

    @Test fun `a model that finished installing with nothing selected still needs first run`() {
        install("sherpa-onnx-whisper-base")
        assertTrue(FirstRun.needed(c, prefs))
        prefs.edit().putString(FirstRun.KEY, "phone").commit()
        assertFalse(FirstRun.needed(c, prefs))
    }

    @Test fun `existing installs with a selected model skip the chooser`() {
        prefs.edit().putString("model_name", "sherpa-onnx-whisper-base").commit()
        assertFalse(FirstRun.needed(c, prefs))
    }

    @Test fun `existing installs with a paired server skip the chooser`() {
        prefs.edit().putString("server_url", "https://dictation.example.com").putBoolean("server_enabled", true).commit()
        assertFalse(FirstRun.needed(c, prefs))
    }

    @Test fun `existing installs with a speech profile skip the chooser`() {
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        c.saveConnection(speech, "")
        assertFalse(FirstRun.needed(c, prefs))
    }

    @Test fun `a text only profile does not count as a speech route`() {
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(text, "")
        assertTrue(FirstRun.needed(c, prefs))
    }

    @Test fun `english phones are offered parakeet and others get multilingual whisper`() {
        assertEquals("Parakeet 110M", FirstRun.suggestedModel(Locale.US).name)
        assertEquals("Parakeet 110M", FirstRun.suggestedModel(Locale("en", "IN")).name)
        assertEquals("Whisper Base (multilingual)", FirstRun.suggestedModel(Locale("ta", "IN")).name)
        assertEquals("Whisper Base (multilingual)", FirstRun.suggestedModel(Locale.GERMANY).name)
    }

    @Test fun `choosing the phone preselects the suggested model without downloading`() {
        FirstRun.choose(prefs, FirstRunChoice.PHONE, Locale.US)
        assertEquals("sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8", prefs.getString("model_name", ""))
        assertTrue(prefs.getBoolean("use_local", false))
        assertTrue(MODEL_CATALOG.none { ModelDownloader.isInstalled(c, it) })
        assertTrue(MODEL_CATALOG.none { ModelDownloader.isBusy(it) })
    }

    @Test fun `choosing the phone keeps a model the user already picked`() {
        prefs.edit().putString("model_name", "sherpa-onnx-moonshine-tiny-en-int8").commit()
        FirstRun.choose(prefs, FirstRunChoice.PHONE, Locale.US)
        assertEquals("sherpa-onnx-moonshine-tiny-en-int8", prefs.getString("model_name", ""))
    }

    @Test fun `cloud and server choices leave the routing preferences alone`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        FirstRun.choose(prefs, FirstRunChoice.SERVER)
        assertFalse(prefs.contains("model_name"))
        assertFalse(prefs.contains("use_local"))
    }

    @Test fun `the chooser route is known and sits under settings`() {
        assertTrue(Routes.isKnown(Routes.WELCOME))
        assertEquals(Routes.WELCOME, Routes.resolveInternal(Routes.WELCOME))
        assertEquals(Routes.SPEECH, Routes.resolve(Routes.WELCOME))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.WELCOME))
        assertFalse(Routes.WELCOME in Routes.withBottomBar)
    }
}
