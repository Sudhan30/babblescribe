package dev.sudharsana.babbleflow

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * S8 part 4 (ADR-0017 section 5): when a service refuses a model, the user sees one sentence naming the service and one tap
 * ("Use <name>" or "Choose a model"). Nothing switches silently without that tap, and the floating mic and keyboard hand the
 * step id over in memory without changing any setting themselves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class RefusedModelActionTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Before fun setup() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        OpenRefusedStep.take()
    }

    @After fun tearDown() {
        OpenRefusedStep.take()
    }

    private fun saveOpenRouter(id: String = "or") =
        ProviderProfile(id, "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-large-v3", allowNoKey = true)
            .also { c.saveConnection(it, "") }

    private fun saveOpenAi(id: String = "oa") =
        ProviderProfile(id, "OpenAI", "speech", "openai", "https://api.openai.com/v1", "gpt-transcribe", allowNoKey = true)
            .also { c.saveConnection(it, "") }

    @Test fun `the one tap offers the first bundled model that is not the refused one and updates only that step`() {
        saveOpenRouter("or")
        saveOpenAi("oa")
        val s1 = FlowStep("or", addedAt = 1, id = "step-1", model = "openai/whisper-large-v3", language = "ta")
        val s2 = FlowStep("oa", addedAt = 2, id = "step-2", model = "gpt-transcribe", language = "en")
        SpeechFlows.save(c, SpeechFlow(2, listOf(s1, s2)))

        val action = refusedModelAction(c, "step-1", Task.SPEECH)!!
        assertEquals("openai/whisper-large-v3-turbo", action.nextModel)
        assertEquals("OpenRouter did not accept the model BabbleScribe asked for.", action.notice(c))
        assertEquals("Use ${friendlyModelName("openai/whisper-large-v3-turbo")}", action.buttonLabel(c))

        // Nothing changes before the tap.
        assertEquals("openai/whisper-large-v3", SpeechFlows.load(c).steps[0].model)

        action.applyNext(c)
        val after = SpeechFlows.load(c).steps
        assertEquals("openai/whisper-large-v3-turbo", after[0].model)
        assertEquals("ta", after[0].language)
        assertEquals("gpt-transcribe", after[1].model)
    }

    @Test fun `a preset with one default offers that default to a step on another model, and Choose a model when on the only model or when the default is already held`() {
        saveOpenAi("oa")
        val older = FlowStep("oa", addedAt = 1, id = "oa-old", model = "whisper-1", language = "auto")
        val only = FlowStep("oa", addedAt = 2, id = "oa-only", model = "gpt-transcribe", language = "auto")
        SpeechFlows.save(c, SpeechFlow(2, listOf(older)))
        val offerDefault = refusedModelAction(c, "oa-old", Task.SPEECH)!!
        assertEquals("gpt-transcribe", offerDefault.nextModel)
        assertEquals("Use ${friendlyModelName("gpt-transcribe")}", offerDefault.buttonLabel(c))

        SpeechFlows.save(c, SpeechFlow(2, listOf(older, only)))
        assertNull("the default is already in the flow, so the flow would refuse it", refusedModelAction(c, "oa-old", Task.SPEECH)!!.nextModel)
        val offerPicker = refusedModelAction(c, "oa-only", Task.SPEECH)!!
        assertNull(offerPicker.nextModel)
        assertEquals("Choose a model", offerPicker.buttonLabel(c))
    }

    @Test fun `Recorder ERROR phase shows one sentence without generic setup text and updates the step only on tap`() {
        saveOpenRouter("or")
        val step = FlowStep("or", addedAt = 1, id = "step-speech", model = "openai/whisper-large-v3", language = "auto")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step)))

        val state = StudioState(
            phase = StudioPhase.ERROR,
            retry = true,
            message = Problems.speech(FailureKind.BAD_REQUEST),
            failure = StudioFailure(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, modelHint = true, stepId = "step-speech"),
        )
        compose.setContent {
            BabbleFlowTheme(false) {
                RecorderControl(state, microphone = true, onStart = {}, onStop = {}, onPauseResume = {}, onDiscard = {}, onCancel = {}, onRetry = {})
            }
        }
        compose.onNodeWithText("OpenRouter did not accept the model BabbleScribe asked for.").assertExists()
        compose.onAllNodesWithText(Problems.speech(FailureKind.BAD_REQUEST)).assertCountEquals(0)
        // Nothing switched silently.
        assertEquals("openai/whisper-large-v3", SpeechFlows.load(c).steps.single().model)

        compose.onNodeWithTag("refused-model-action").performClick()
        compose.waitForIdle()
        assertEquals("openai/whisper-large-v3-turbo", SpeechFlows.load(c).steps.single().model)
        compose.onNodeWithTag("refused-model-action").assertDoesNotExist()
    }

    @Test fun `Recorder READY phase with a refused polishing step shows one sentence and updates the step only on tap`() {
        saveOpenRouter("or")
        val step = FlowStep("or", addedAt = 1, id = "polish-1", model = "meta-llama/llama-3.3-70b-instruct")
        PolishFlows.save(c, PolishFlow(1, true, listOf(step)))

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "s8-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val audio = TestPcm.speech1s()
        val mic = object : StudioAudioSource {
            var complete: ((CapturedAudio) -> Unit)? = null
            override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete }
            override fun stop() { complete?.invoke(CapturedAudio(audio)) }
            override fun cancel() {}
        }
        val route = StudioRoute(
            false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true),
            automaticCleanup = DictationCleanupRoute(profile = Connections.all(c).first().asProfile(Task.POLISH, step.model), stepId = step.id),
        )
        val controller = StudioController(
            c, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("Hello world", language = "en") }, { route }, { true },
            DictationCleaner { doc, _, _, _, _ ->
                DictationCleanupResult(doc.preview(true), "raw_fallback", PolishNotices.MODEL_REFUSED, refusedStepId = step.id)
            },
        )
        val vm = StudioViewModel(controller, true)
        compose.setContent { BabbleFlowTheme(false) { StudioScreen(c, c.appPrefs(), repo, vm, microphone = true, requestMic = {}) {} } }
        controller.start(); dispatcher.scheduler.runCurrent(); controller.stop()
        compose.waitUntilIdling { dispatcher.scheduler.runCurrent(); controller.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()

        compose.onNodeWithTag("refused-polish-notice").assertExists()
        compose.onNodeWithText("OpenRouter did not accept the model BabbleScribe asked for.").assertExists()
        compose.onAllNodesWithText(c.getString(R.string.tdy_polish_model_refused)).assertCountEquals(0)
        assertEquals("meta-llama/llama-3.3-70b-instruct", PolishFlows.load(c).steps.single().model)

        compose.onNodeWithTag("refused-polish-action").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("openai/gpt-oss-120b", PolishFlows.load(c).steps.single().model)
        compose.onNodeWithTag("refused-polish-action").assertDoesNotExist()
        assertTrue(isModelRefusedWarning(PolishNotices.MODEL_REFUSED))
        assertTrue(isModelRefusedWarning(PolishNotices.named("Cleanup", PolishNotices.MODEL_REFUSED)))
        assertTrue(!isModelRefusedWarning(PolishNotices.SERVICE_SETUP))
        controller.close()
    }

    @Test fun `RefusedModelDialog saves nothing on Cancel and updates on confirm`() {
        saveOpenRouter("or")
        val step = FlowStep("or", addedAt = 1, id = "step-dlg", model = "openai/whisper-large-v3", language = "auto")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step)))
        val action = refusedModelAction(c, "step-dlg", Task.SPEECH)!!
        var dismissed = false
        var updated = false
        compose.setContent {
            BabbleFlowTheme(false) { RefusedModelDialog(c, action, onDismiss = { dismissed = true }, onUpdated = { updated = true }) }
        }
        compose.onNodeWithText("OpenRouter did not accept the model BabbleScribe asked for.").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertTrue(dismissed)
        assertEquals(false, updated)
        assertEquals("openai/whisper-large-v3", SpeechFlows.load(c).steps.single().model)
    }

    @Test fun `RefusedModelDialog shows its error and does not report an update when the switch is refused`() {
        saveOpenRouter("or")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, id = "step-gone", model = "openai/whisper-large-v3", language = "auto"))))
        val action = refusedModelAction(c, "step-gone", Task.SPEECH)!!
        // The step is removed before the tap, so the flow refuses the change.
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"))))
        var updated = false
        compose.setContent {
            BabbleFlowTheme(false) { RefusedModelDialog(c, action, onDismiss = {}, onUpdated = { updated = true }) }
        }
        compose.onNodeWithText(action.buttonLabel(c)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(c.getString(R.string.flowscr_err_save_step)).assertExists()
        assertEquals(false, updated)
    }

    @Test fun `floating mic OverlayErrors uses model_refused_notice and opens STUDIO with in-memory handoff`() {
        val state = StudioState(
            phase = StudioPhase.ERROR,
            retry = true,
            failure = StudioFailure(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, modelHint = true, stepId = "step-ov"),
        )
        val err = OverlayErrors.classify(state, ErrorFacts(audioKept = true), "OpenRouter") { c.getString(it) }
        assertEquals("OpenRouter did not accept the model BabbleScribe asked for.", err.sentence)
        assertEquals(Routes.STUDIO, err.settingsScreen)
        assertEquals("step-ov", err.refusedStepId)
    }

    @Test fun `voice keyboard shows model_refused_notice, sets in-memory handoff on open, and changes no setting`() = runTest(dispatcher) {
        saveOpenRouter("or")
        val step = FlowStep("or", addedAt = 1, id = "step-kb", model = "openai/whisper-large-v3", language = "auto")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step)))

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "kb-s8-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val mic = object : StudioAudioSource {
            var complete: ((CapturedAudio) -> Unit)? = null
            override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete }
            override fun stop() { complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
            override fun cancel() {}
        }
        val controller = StudioController(
            c, repo, { mic },
            StudioSpeechProcessor { _, _ -> throw SpeechFailed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, Problems.speech(FailureKind.BAD_REQUEST), modelHint = true, stepId = "step-kb") },
            { StudioRoute(false, "whisper-large-v3", "OpenRouter", ServerConfig("https://openrouter.ai/api/v1", allowNoKey = true)) },
            { true },
        )
        val opened = mutableListOf<String>()
        val host = object : KeyboardHost {
            override fun commit(text: String) = true
            override fun textBeforeCursor(): CharSequence? = ""
            override fun panelVisible() = true
            override fun switchBack() = true
            override fun openMicPermission() {}
            override fun openApp(screen: String) { opened += screen }
            override fun refusedNotice(stepId: String): String? = refusedModelAction(c, stepId, Task.SPEECH)?.notice(c)
            override fun postResultNotification(state: StudioState, kept: Boolean) {}
            override fun micGranted() = true
            override fun keyguardLocked() = false
            override fun autoReturn() = false
            override fun undoInsert(inserted: String) = UndoOutcome.DELETED
            override fun pillWords(): PillWords = object : PillWords {
                override fun text(id: Int, vararg args: Any) = c.getString(id, *args)
                override fun stored(key: String) = key
                override fun flow(notice: FlowNotice) = ""
            }
        }
        var now = 0L
        val session = VoiceKeyboardSession(controller, host, CoroutineScope(SupervisorJob() + dispatcher), { now })
        session.begin()
        session.onStartInput(android.view.inputmethod.EditorInfo(), false)
        dispatcher.scheduler.runCurrent()

        now = 0; session.micDown(); dispatcher.scheduler.runCurrent()
        now = 800; session.micUp(); dispatcher.scheduler.runCurrent()
        compose.waitUntilIdling { dispatcher.scheduler.runCurrent(); controller.state.value.phase == StudioPhase.ERROR }
        dispatcher.scheduler.runCurrent()

        assertEquals("OpenRouter did not accept the model BabbleScribe asked for.", session.ui.value.literal)
        assertEquals("openai/whisper-large-v3", SpeechFlows.load(c).steps.single().model)

        session.openApp(Routes.STUDIO)
        assertEquals(listOf(Routes.STUDIO), opened)
        val req = OpenRefusedStep.take()
        assertNotNull(req)
        assertEquals("step-kb", req!!.stepId)
        assertEquals(Task.SPEECH, req.task)
        controller.close()
    }

    private fun assertTrue(b: Boolean) = org.junit.Assert.assertTrue(b)
}

/** A refused model switch must never throw: the flow refuses a model it already holds, and the offer must not name one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RefusedModelSwitchFailureTest {
    private val c: android.content.Context get() = androidx.test.core.app.ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        c.saveConnection(ProviderProfile("or", "OpenRouter", "both", "openai", "https://openrouter.ai/api/v1", "openai/whisper-large-v3", allowNoKey = true), "")
    }

    @After fun tearDown() { FakeAndroidKeyStore.remove() }

    @Test fun `speech offer skips a model the flow already holds for that connection and language, even switched off`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(
            FlowStep("or", addedAt = 1, id = "a", model = "openai/whisper-large-v3", language = "auto"),
            FlowStep("or", addedAt = 2, id = "b", enabled = false, model = "openai/whisper-large-v3-turbo", language = "auto"),
        )))
        val action = refusedModelAction(c, "a", Task.SPEECH)!!
        assertNull("the only other bundled model is held", action.nextModel)
        assertEquals("Choose a model", action.buttonLabel(c))
    }

    @Test fun `speech offer still names a model held only in another language`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(
            FlowStep("or", addedAt = 1, id = "a", model = "openai/whisper-large-v3", language = "auto"),
            FlowStep("or", addedAt = 2, id = "b", model = "openai/whisper-large-v3-turbo", language = "ta"),
        )))
        assertEquals("openai/whisper-large-v3-turbo", refusedModelAction(c, "a", Task.SPEECH)!!.nextModel)
    }

    @Test fun `speech applyNext returns false and changes nothing when the step is gone`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("or", addedAt = 1, id = "a", model = "openai/whisper-large-v3", language = "auto"))))
        val action = refusedModelAction(c, "a", Task.SPEECH)!!
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"))))
        assertEquals(false, action.applyNext(c))
        assertEquals(false, action.apply(c, "x", "auto"))
    }

    @Test fun `speech apply returns false when the chosen model is already held`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(
            FlowStep("or", addedAt = 1, id = "a", model = "openai/whisper-large-v3", language = "auto"),
            FlowStep("or", addedAt = 2, id = "b", enabled = false, model = "other", language = "auto"),
        )))
        val action = refusedModelAction(c, "a", Task.SPEECH)!!
        assertEquals(false, action.apply(c, "other", "auto"))
        assertEquals("openai/whisper-large-v3", SpeechFlows.load(c).steps.first { it.id == "a" }.model)
    }

    @Test fun `polish offer skips a held model and apply returns false for a held or missing step`() {
        PolishFlows.save(c, PolishFlow(steps = listOf(
            FlowStep("or", addedAt = 1, id = "pa", model = "bad"),
            FlowStep("or", addedAt = 2, id = "pb", enabled = false, model = "held"),
        )))
        val action = refusedModelAction(c, "pa", Task.POLISH)!!
        assertEquals(false, action.apply(c, "held", null))
        assertEquals("bad", PolishFlows.load(c).steps.first { it.id == "pa" }.model)
        PolishFlows.save(c, PolishFlow(steps = listOf(FlowStep("or", addedAt = 2, id = "pb", model = "held"))))
        assertEquals(false, action.apply(c, "new", null))
    }
}
