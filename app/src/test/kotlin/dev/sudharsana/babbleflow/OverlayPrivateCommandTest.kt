package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Mid take guard for the floating mic's voice command. When the take finishes the Private session switch is already spent (privateSession=false) and
 * only the take's own flag (takePrivate) is set. The command must still be refused for a cloud connection. A command that reads the switch instead
 * of the take would send the words to the cloud.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayPrivateCommandTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private val mic = StudioViewModelTest.FakeMic()
    private val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putBoolean("voice_commands_enabled", true)
            .putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        app.saveConnection(speech, ""); SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-private-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("BabbleScribe Command make it shorter") },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    @After fun cleanup() { service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test fun `a command after a private take is refused for a cloud connection although the switch is spent`() {
        // A cloud writing connection, as the floating mic would have captured it at the start of the take.
        val cls = Class.forName("dev.sudharsana.babbleflow.DictationOverlayService\$SessionProviders")
        val ctor = cls.declaredConstructors.first { it.parameterCount == 6 }.apply { isAccessible = true }
        field("sessionProviders").set(service, ctor.newInstance(CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, hosted.baseUrl, "m", allowNoKey = true), "", true, null, hosted, null))
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        info.text = "Secret words"; info.setTextSelection(0, 0); info.isFocused = true; info.isEditable = true
        field("recordingTarget").set(service, info); field("focusProvider").set(service, { info })

        controller.privateSession(true); controller.start(copyOnReady = true, fromOverlay = true)
        assertTrue(controller.state.value.privateSession && controller.state.value.takePrivate)
        mic.finish(CapturedAudio(TestPcm.speech1s()))
        ShadowToast.reset()
        // The take is processed on an IO thread and the refusal is posted to the paused main looper afterwards: idle it until the toast shows.
        awaitIdling("the refusal toast", seen = { "toast=${ShadowToast.getTextOfLatestToast()} phase=${controller.state.value.phase} message=${controller.state.value.message}" }) {
            ShadowToast.getTextOfLatestToast() == WritingChoices.CLOUD_COMMAND_REFUSED_PRIVATE
        }
        val state = controller.state.value
        assertFalse("the switch was spent by the take", state.privateSession); assertTrue("the take is still private", state.takePrivate)
        assertEquals(WritingChoices.CLOUD_COMMAND_REFUSED_PRIVATE, ShadowToast.getTextOfLatestToast())
    }
}
