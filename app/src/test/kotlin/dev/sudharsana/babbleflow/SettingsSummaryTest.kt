package dev.sudharsana.babbleflow

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import dev.sudharsana.babbleflow.ui.components.keyLines

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsSummaryTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        app.appPrefs().edit().clear().commit()
    }

    @Test fun serverModelIdsReadAsWords() {
        assertEquals("Whisper large v3", friendlyModelName("whisper-large-v3"))
        assertEquals("Example asr", friendlyModelName("example-asr"))
        assertEquals("Custom asr", friendlyModelName("custom_asr"))
    }

    @Test fun serverStatusNamesModelAndPolishing() {
        assertEquals(listOf("Whisper large v3", "Polishing on"), serverStatusSegments(app, true, false, "whisper-large-v3", true))
        assertEquals(listOf("Connected", "Whisper large v3", "Polishing off"), serverStatusSegments(app, true, true, "whisper-large-v3", false))
        assertEquals(emptyList<String>(), serverStatusSegments(app, false, false, "whisper-large-v3", true))
    }

    @Test fun modelLanguagesSummariseTheFactThatDecidesTheChoice() {
        val english = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base.en" }
        val multilingual = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        val limited = MODEL_CATALOG.first { it.archive == "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" }
        assertEquals("English only", modelLanguageSummary(app, english))
        assertEquals("${multilingual.languages.size} languages", modelLanguageSummary(app, multilingual))
        assertEquals("${limited.languages.size} languages", modelLanguageSummary(app, limited))
    }

    @Test fun modelSummaryAndFilterFollowTheChosenLanguages() {
        val english = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base.en" }
        val multilingual = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
        val limited = MODEL_CATALOG.first { it.archive == "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8" }
        val absent = TranscriptionLanguages.CODES.first { it !in limited.languages && it in multilingual.languages }
        val name = TranscriptionLanguages.displayName(absent)
        assertEquals("Covers your languages", modelLanguageSummary(app, multilingual, setOf("en", absent)))
        assertEquals("Missing $name", modelLanguageSummary(app, limited, setOf("en", absent)))
        assertEquals("Missing $name", modelLanguageSummary(app, english, setOf(absent)))
        assertEquals(listOf(absent), missingLanguages(limited, setOf("en", absent)))
        assertTrue(fitsLanguages(multilingual, setOf("en", absent)))
        assertFalse(fitsLanguages(limited, setOf(absent)))
        // Auto detect: only multilingual models fit.
        assertTrue(fitsLanguages(multilingual, emptySet()))
        assertFalse(fitsLanguages(english, emptySet()))
    }

    @Test fun recoveryKeysBreakAtGroupBoundaries() {
        val key = "BFLOW1-AAAAAAAA-BBBBBBBB-CCCCCCCC-DDDDDDDD-EEEEEEEE-FFFFFFFF-11111111-22222222-33333333"
        val lines = keyLines(key).lines()
        assertEquals(listOf("BFLOW1-AAAAAAAA-BBBBBBBB-", "CCCCCCCC-DDDDDDDD-EEEEEEEE-", "FFFFFFFF-11111111-22222222-", "33333333"), lines)
        assertEquals(key, keyLines(key).replace("\n", ""))
    }

    private fun serviceOn(on: Boolean) = android.provider.Settings.Secure.putString(app.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        if (on) "${app.packageName}/dev.sudharsana.babbleflow.DictationOverlayService" else "")

    @Test fun freshInstallSummaryPointsAtTheFirstThingToDo() {
        serviceOn(true)
        val summary = settingsSummary(app, app.appPrefs())
        assertEquals("No model chosen yet", summary.speechModels)
        assertEquals("Detect automatically", summary.languages)
        assertEquals("On this phone · Polishing off", summary.providers)
        assertEquals("0 of 3 steps done", summary.setup)
        assertEquals("Not paired · use a private setup code", summary.server)
        // The oss build has no Google Drive backup, so it must not promise one.
        assertEquals(
            if (flavorCloudBackup(app) != null) "Encrypted file or Google Drive · not backed up yet" else "Encrypted file on this phone or your own storage · not backed up yet",
            summary.backup,
        )
        assertEquals("On · appears while a keyboard is open", summary.floatingMic)
        assertEquals("85% size · 40% see-through · right side", summary.bubble)
    }

    @Test fun aCloudFirstSpeechStepNeverReadsAsAPairedServer() {
        val openai = Connection("openai", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", allowNoKey = true, preset = "OpenAI")
        Connections.save(app, openai, "")
        SpeechFlows.activate(app, openai, "gpt-4o-transcribe")
        // The legacy mirror now says "server enabled" with the provider's address and model: that is not a pairing.
        assertTrue(app.appPrefs().getBoolean("server_enabled", false))
        val summary = settingsSummary(app, app.appPrefs())
        assertEquals("Not paired · use a private setup code", summary.server)
        assertFalse(summary.server, summary.server.contains("Gpt", ignoreCase = true))
    }

    @Test fun aPairedServerReadsAsPairedWithItsOwnModel() {
        Connections.pairServer(app, "My GPU server", "https://gpu.example.org/v1", "", false, "whisper-large-v3", "auto", allowNoKey = true)
        assertEquals("Paired · Whisper large v3", settingsSummary(app, app.appPrefs()).server)
    }

    @Test fun theFloatingMicIsNeverOnWhileTheAndroidServiceIsOff() {
        serviceOn(false)
        val off = settingsSummary(app, app.appPrefs())
        assertEquals("Off · turn on in Android settings", off.floatingMic)
        assertTrue(off.typing, off.typing.endsWith("floating mic off"))
        serviceOn(true)
        val on = settingsSummary(app, app.appPrefs())
        assertEquals("On · appears while a keyboard is open", on.floatingMic)
        assertTrue(on.typing, on.typing.endsWith("floating mic on"))
    }

    @Test fun summaryFollowsThePersistedKeys() {
        serviceOn(true)
        app.appPrefs().edit().putBoolean("service_master_enabled", false).putBoolean("voice_commands_enabled", true)
            .putBoolean("use_post_processing", true).putBoolean(BubbleSize.ON_LEFT_KEY, true).commit()
        val summary = settingsSummary(app, app.appPrefs())
        assertEquals("Paused everywhere", summary.floatingMic)
        assertEquals("On · uses your writing connection, or your GPU server", summary.commands)
        assertEquals("On this phone · Polishing on", summary.providers)
        assertEquals("85% size · 40% see-through · left side", summary.bubble)
    }

    @Test fun modelLanguageSummaryForTheIndicAndTurboModels() {
        val ta = MODEL_CATALOG.single { it.archive == "sherpa-onnx-indicconformer-ta-int8" }
        val turbo = MODEL_CATALOG.single { it.archive == "sherpa-onnx-whisper-turbo" }
        assertEquals("Missing English", modelLanguageSummary(app, ta, setOf("ta", "en")))
        assertEquals("Covers your languages", modelLanguageSummary(app, ta, setOf("ta")))
        assertEquals("Tamil only", modelLanguageSummary(app, ta))
        assertEquals("Covers your languages", modelLanguageSummary(app, turbo, setOf("ta", "en", "es")))
    }
}
