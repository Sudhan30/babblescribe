package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Home's single call to action: start, resume, open, or finish setup. One recorder session behind all of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeRecordCtaTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val gate = CompletableDeferred<Unit>()
    private var starts = 0
    private var holdTranscription = false

    private inner class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { starts++; complete = onComplete; onLevel(.5f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "cta-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        c.appPrefs().edit().putBoolean("use_local", false).commit()
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ ->
            if (holdTranscription) gate.await()
            StudioText("Hello world.", language = "en")
        }, { route }, { true })
    }

    private val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
    /** Microphone allowed and a valid speech provider saved: the ready state. */
    private fun grantMic() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        compose.activity.saveConnection(profile, ""); compose.activity.activateSpeech(profile)
    }
    private fun grantMicOnly() = shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
    private fun showHome(appearance: String = "Light") {
        compose.activity.appPrefs().edit().putString("appearance", appearance).commit()
        compose.setContent { BabbleFlowApp(compose.activity, "home", history, studio) }
    }
    private fun cta() = compose.onNodeWithTag("home-cta")
    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/$name.png").length() > 5_000)
    }

    private fun assertOnlyCta(label: String) {
        cta().assertIsDisplayed().assertTextContains(label).assertHasClickAction()
        val density = compose.activity.resources.displayMetrics.density
        val box = cta().fetchSemanticsNode().boundsInRoot
        assertTrue("CTA is at least 48dp tall", box.height / density >= 47.9f)
        // Visible without scrolling on 360x780dp, above the 80dp bottom bar.
        assertTrue("CTA sits in the first screenful", box.bottom / density < 780f - 80f)
        compose.onAllNodesWithTag("home-cta").assertCountEquals(1)
    }

    @Test fun readyShowsRecordAThoughtAndStartsTheSharedRecorderOnce() {
        grantMic(); showHome()
        assertOnlyCta("Record a thought")
        capture("home-ready-light")
        cta().performClick()
        compose.runOnIdle {
            assertEquals(StudioPhase.RECORDING, studio.state.value.phase)
            assertTrue("locked, as a tap has no finger to hold", studio.state.value.locked)
            assertTrue("quick take, like the bottom mic", studio.state.value.quickCapture)
            assertEquals(1, starts)
        }
        assertOnlyCta("Open recorder")
        compose.onNodeWithText("Listening…").assertIsDisplayed()
        capture("home-recording-light")
        // A second tap lands on Resume (opens the Recorder); it never starts another capture.
        cta().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun twoTapsInOneFrameStartOnlyOneTake() {
        grantMic(); showHome()
        val tap = cta().fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
        compose.runOnUiThread { tap(); tap() }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(StudioPhase.RECORDING, studio.state.value.phase) }
    }

    @Test fun bottomMicAndHomeUseTheSameSession() {
        grantMic(); showHome()
        cta().performClick()
        val session = studio.state.value.sessionId
        compose.onNodeWithTag("quick-record-button").performTouchInput { down(center); up() }
        compose.runOnIdle { assertEquals("no second session", session, studio.state.value.sessionId); assertEquals(1, starts) }
    }

    @Test fun recordingResumesIntoTheRecorder() {
        grantMic(); showHome()
        compose.runOnUiThread { studio.start(copyOnReady = true) }
        assertOnlyCta("Open recorder")
        cta().performClick()
        compose.waitUntilIdling { idle(); compose.onAllNodesWithText("Stop and transcribe").fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithContentDescription("Stop and transcribe").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun processingOffersOpenRecordingNotStart() {
        grantMic(); holdTranscription = true; showHome()
        compose.runOnUiThread { studio.start(copyOnReady = true); studio.stop() }
        compose.waitUntilIdling { idle(); studio.state.value.phase == StudioPhase.PROCESSING }
        assertOnlyCta("Open recording")
        compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
        // Cancel first, so the parked transcription is cancelled where it waits and no IO work finishes after the test and its activity are gone.
        compose.runOnIdle { studio.cancel() }
        gate.complete(Unit)
        compose.waitUntilIdling { idle(); studio.state.value.phase == StudioPhase.IDLE }
    }

    @Test fun finishedTakeOffersOpenTranscript() {
        grantMic(); showHome()
        compose.runOnUiThread { studio.start(); studio.stop() }
        compose.waitUntilIdling { idle(); studio.state.value.phase == StudioPhase.READY }
        assertOnlyCta("Open transcript")
        compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
    }

    @Test fun missingModelKeepsTheModelSetupCta() {
        grantMicOnly(); compose.activity.appPrefs().edit().putBoolean("use_local", true).commit(); showHome()
        assertOnlyCta("Choose a speech model")
        compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
        capture("home-setup-incomplete-light")
    }

    @Test fun noSpeechConnectionKeepsTheChooseConnectionCta() {
        // Table row 22: a legacy setup that left an empty flow. Nothing can take a dictation, and the function does not tell "no server" from "no key",
        // so the one step is "Choose a speech connection" (the old "Pair a GPU server" step folded into it).
        grantMicOnly()
        SpeechFlows.load(compose.activity)
        compose.activity.appPrefs().edit().putString(SpeechFlows.KEY, SpeechFlow(2, emptyList()).json(2).toString()).commit()
        showHome("Dark")
        assertOnlyCta("Choose a speech connection")
        compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
        capture("home-setup-incomplete-dark")
    }

    @Test fun everySetupStepReplacesRecordWithItsOwnCta() {
        // A provider missing its key cannot be built here (no Android Keystore), so render the state directly.
        var current by androidx.compose.runtime.mutableStateOf(HomeStep.CHOOSE_MODEL)
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme { HomeContent(HomeUiState(step = current)) } }
        HomeStep.values().forEach { step ->
            compose.runOnUiThread { current = step }
            assertOnlyCta(compose.activity.getString(step.labelRes))
            compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
        }
    }

    @Test fun deniedMicrophoneKeepsTheAllowCtaAndNeverShowsRecord() {
        compose.activity.saveConnection(profile, ""); compose.activity.activateSpeech(profile)
        showHome()
        assertOnlyCta("Allow the microphone")
        compose.onAllNodesWithText("Record a thought").assertCountEquals(0)
        compose.runOnIdle { assertEquals(0, starts) }
    }

    @Test fun readyDarkRenders() {
        grantMic(); showHome("Dark")
        assertOnlyCta("Record a thought")
        capture("home-ready-dark")
        cta().performClick()
        assertOnlyCta("Open recorder")
        capture("home-recording-dark")
    }

    @Test fun theHeadingFollowsTheTake() {
        val c = org.robolectric.RuntimeEnvironment.getApplication()
        assertEquals("Ready to listen.", HomeUiState().headline(c))
        assertEquals("Listening…", HomeUiState(studio = StudioState(phase = StudioPhase.RECORDING)).headline(c))
        assertEquals("Paused.", HomeUiState(studio = StudioState(phase = StudioPhase.RECORDING, paused = true)).headline(c))
        assertEquals("Transcribing…", HomeUiState(studio = StudioState(phase = StudioPhase.PROCESSING)).headline(c))
        assertEquals("Ready to listen.", HomeUiState(studio = StudioState(phase = StudioPhase.READY)).headline(c))
        assertEquals("Choose a speech model to begin.", HomeUiState(step = HomeStep.CHOOSE_MODEL).headline(c))
    }

    @Test fun takeLabelsMapEveryPhase() {
        val c = org.robolectric.RuntimeEnvironment.getApplication()
        fun shown(id: Int?) = id?.let { c.getString(it) }
        assertEquals("Open recorder", shown(takeLabel(StudioState(phase = StudioPhase.RECORDING))))
        assertEquals("Resume recording", shown(takeLabel(StudioState(phase = StudioPhase.RECORDING, paused = true))))
        assertEquals("Open recording", shown(takeLabel(StudioState(phase = StudioPhase.PROCESSING))))
        assertEquals("Open transcript", shown(takeLabel(StudioState(phase = StudioPhase.READY))))
        assertEquals("Open recording", shown(takeLabel(StudioState(phase = StudioPhase.ERROR, retry = true))))
        assertNull(takeLabel(StudioState(phase = StudioPhase.IDLE), hasTake = false))
        assertTrue(HomeUiState().canRecord)
        assertFalse(HomeUiState(step = HomeStep.ALLOW_MICROPHONE).canRecord)
        assertFalse(HomeUiState(takeLabel = R.string.home_take_open_recorder).canRecord)
    }
}
