package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The empty Notes and empty Insights screens record in place, like Home: one name ("Record a thought"), one callback
 * (BabbleFlowApp's quick take gate, then lock). The person stays on the screen and sees the take in the bottom bar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EmptyStatesRecordInPlaceTest {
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

    private val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").putString("appearance", "Light").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "empty-rec-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        c.appPrefs().edit().putBoolean("use_local", false).commit()
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ ->
            if (holdTranscription) gate.await()
            StudioText("Hello world.", language = "en")
        }, { route }, { true })
    }

    private fun grantMic() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        compose.activity.saveConnection(profile, ""); compose.activity.activateSpeech(profile)
    }
    private fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun show(route: String) { compose.setContent { BabbleFlowApp(compose.activity, route, history, studio) } }
    private fun button(tag: String) = compose.onNodeWithTag(tag)
    private fun awaitButton(tag: String) = compose.waitUntilIdling { idle(); compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun saysRecordAThought(route: String, tag: String) {
        grantMic(); show(route); awaitButton(tag)
        button(tag).assertTextContains("Record a thought").assertHasClickAction()
        compose.onAllNodesWithText("Record something").assertCountEquals(0)
    }
    @Test fun notesSaysRecordAThoughtNotRecordSomething() = saysRecordAThought(Routes.HISTORY, "notes-empty-record")
    @Test fun insightsSaysRecordAThought() = saysRecordAThought(Routes.INSIGHTS, "insights-empty-record")

    private fun startsALockedTake(route: String, tag: String, title: String) {
        grantMic()
        run {
            show(route); awaitButton(tag)
            button(tag).performClick()
            compose.runOnIdle {
                assertEquals(title, StudioPhase.RECORDING, studio.state.value.phase)
                assertTrue("$title: locked, as a tap has no finger to hold", studio.state.value.locked)
                assertTrue("$title: a quick take, like the bottom mic", studio.state.value.quickCapture)
                assertEquals(title, 1, starts)
            }
            // Still on the same screen (its button is there, no Recorder), and the bar carries the take.
            compose.onAllNodesWithTag(tag).assertCountEquals(1)
            compose.onAllNodesWithTag("bar-waveform").assertCountEquals(1)
            compose.onAllNodesWithTag("new-recording-start").assertCountEquals(0)
            compose.runOnIdle { studio.cancel() }
        }
    }
    @Test fun notesButtonStartsALockedTakeAndTheScreenStays() = startsALockedTake(Routes.HISTORY, "notes-empty-record", "Notes")
    @Test fun insightsButtonStartsALockedTakeAndTheScreenStays() = startsALockedTake(Routes.INSIGHTS, "insights-empty-record", "Insights")

    private fun secondTapStartsNothing(route: String, tag: String, title: String) {
        grantMic()
        run {
            show(route); awaitButton(tag)
            button(tag).performClick()
            val session = studio.state.value.sessionId
            button(tag).performClick()
            val tap = button(tag).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action!!
            compose.runOnUiThread { tap(); tap() }
            compose.runOnIdle {
                assertEquals(title, 1, starts)
                assertEquals(title, session, studio.state.value.sessionId)
                assertEquals(title, StudioPhase.RECORDING, studio.state.value.phase)
            }
            compose.runOnIdle { studio.cancel() }
        }
    }
    @Test fun notesSecondTapWhileRecordingStartsNoSecondTake() = secondTapStartsNothing(Routes.HISTORY, "notes-empty-record", "Notes")
    @Test fun insightsSecondTapWhileRecordingStartsNoSecondTake() = secondTapStartsNothing(Routes.INSIGHTS, "insights-empty-record", "Insights")

    @Test fun aTapWhileTheTakeIsBeingTranscribedStartsNothing() {
        grantMic(); holdTranscription = true
        show(Routes.HISTORY); awaitButton("notes-empty-record")
        compose.runOnUiThread { studio.start(copyOnReady = true); studio.stop() }
        compose.waitUntilIdling { idle(); studio.state.value.phase == StudioPhase.PROCESSING }
        button("notes-empty-record").performClick()
        compose.runOnIdle { assertEquals(1, starts); assertEquals(StudioPhase.PROCESSING, studio.state.value.phase) }
        compose.runOnIdle { studio.cancel() }
        gate.complete(Unit)
        compose.waitUntilIdling { idle(); studio.state.value.phase == StudioPhase.IDLE }
    }

    private fun withoutMicrophone(route: String, tag: String, title: String) {
        // Home's own button is "Allow the microphone" in this state and never reaches the gate; the empty state goes through the same
        // gate as the bottom mic: it asks for the permission, says to tap again, and starts no take.
        compose.activity.saveConnection(profile, ""); compose.activity.activateSpeech(profile)
        run {
            show(route); awaitButton(tag)
            button(tag).performClick()
            compose.waitUntilIdling { idle(); compose.onAllNodesWithText(compose.activity.getString(R.string.l10n_fin_c_mic_tap_again), substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                assertEquals(title, 0, starts)
                assertEquals(title, StudioPhase.IDLE, studio.state.value.phase)
                // The same request Home's "Allow the microphone" makes: the gate asks the system for RECORD_AUDIO.
                assertEquals(title, Manifest.permission.RECORD_AUDIO,
                    shadowOf(compose.activity).lastRequestedPermission?.requestedPermissions?.singleOrNull())
            }
            compose.onAllNodesWithTag(tag).assertCountEquals(1)
        }
    }
    @Test fun notesWithoutTheMicrophoneAsksForItAndStartsNothing() = withoutMicrophone(Routes.HISTORY, "notes-empty-record", "Notes")
    @Test fun insightsWithoutTheMicrophoneAsksForItAndStartsNothing() = withoutMicrophone(Routes.INSIGHTS, "insights-empty-record", "Insights")
}
