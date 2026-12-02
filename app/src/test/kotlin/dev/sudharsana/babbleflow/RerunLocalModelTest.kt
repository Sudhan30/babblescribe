package dev.sudharsana.babbleflow

import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RerunLocalModelTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val base = "sherpa-onnx-whisper-base"
    private val small = "sherpa-onnx-whisper-small"

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString("model_name", base).commit()
        listOf(base, small).forEach { archive ->
            val model = MODEL_CATALOG.first { it.archive == archive }
            val dir = ModelDownloader.modelDir(app, model).apply { mkdirs() }
            val prefix = archive.substringAfterLast('-')
            File(dir, "$prefix-tokens.txt").writeText("a 0")
            File(dir, "$prefix-encoder.int8.onnx").writeText("fixture")
            File(dir, "$prefix-decoder.int8.onnx").writeText("fixture")
        }
    }

    @Test fun explicitModelTakesPrecedenceAndBlankStepKeepsTheSavedModel() {
        assertEquals(small, SpeechFlows.phoneModelFor(app, FlowStep(PHONE_TARGET, addedAt = 0, model = small)).archive)
        assertEquals(base, SpeechFlows.phoneModelFor(app, FlowStep(PHONE_TARGET, addedAt = 0)).archive)
        assertEquals(base, app.appPrefs().getString("model_name", ""))
    }

    @Test fun unavailableExplicitModelCannotSilentlyUseTheSavedModel() {
        ModelDownloader.modelDir(app, MODEL_CATALOG.first { it.archive == small }).deleteRecursively()
        assertEquals(Problems.MODEL_MISSING, assertThrows(ModelUnavailable::class.java) {
            SpeechFlows.phoneModelFor(app, FlowStep(PHONE_TARGET, addedAt = 0, model = small))
        }.message)
    }

    @Test fun oneRunCaptureCarriesTheChosenArchiveAllTheWayToThePhoneEngine() {
        app.appPrefs().edit().putString("model_name", "missing-default").commit()
        val before = SpeechFlows.load(app).json().toString()
        val result = runCatching { StudioRoute.capture(app, RouteOverride(SpeechChoice(PHONE_TARGET, small, null), PolishChoice.Off)) }
        if (LocalTranscriber.nativeEngineAvailable) {
            assertEquals(small, result.getOrThrow().model)
            assertEquals(small, result.getOrThrow().steps.single().step.model)
        } else {
            assertEquals("On-phone speech engine is unavailable in this build", result.exceptionOrNull()?.message)
        }
        assertEquals("missing-default", app.appPrefs().getString("model_name", ""))
        assertEquals(before, SpeechFlows.load(app).json().toString())
    }
}
