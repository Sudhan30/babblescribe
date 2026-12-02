package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.test.resetMain
import java.util.UUID
import javax.crypto.KeyGenerator

/** A foreground BabbleScribe must not steal a result the voice keyboard is about to insert. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceKeyboardAppGuardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private var done: ((CapturedAudio) -> Unit)? = null
    private val capture = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { done = onComplete }
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        // A test class that failed its own teardown can leave Dispatchers.Main on a test dispatcher nothing advances. The controller
        // launches on Main.immediate, so the take would never reach READY. These tests need the real (Robolectric) main looper.
        Dispatchers.resetMain()
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity, "guard-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    @After fun cleanup() { VoiceKeyboardPresence.ownedSession = null }

    /** How long the fake speech takes. A real take finishes on an IO thread at a time the test cannot know, and under load that is after the first idle. */
    private var speechMs = 0L

    /**
     * The take finishes on an IO thread and then resumes on Main. Robolectric's main looper is paused: it runs a posted task only when the test thread
     * idles it, and Compose's `waitUntil` alone does not, so a take that finishes after the first idle was never delivered and the wait timed out.
     * Idle the looper on every poll.
     */
    private fun waitFor(condition: () -> Boolean) = compose.waitUntilIdling(WAIT_MILLIS, condition)

    private fun readyTake(): StudioViewModel {
        val route = StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true))
        val vm = StudioViewModel(compose.activity, repo, { capture }, StudioSpeechProcessor { _, _ -> if (speechMs > 0) kotlinx.coroutines.delay(speechMs); StudioText("Hello there") }, { route }, { true })
        vm.start(copyOnReady = true)
        done!!(CapturedAudio(TestPcm.speech1s()))
        return vm
    }

    @Test fun `a foreground app leaves an owned keyboard result for the keyboard to insert`() {
        val vm = readyTake()
        VoiceKeyboardPresence.ownedSession = vm.state.value.sessionId
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        waitFor { vm.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        assertTrue(vm.state.value.copyPending)
        assertEquals("Hello there", vm.consumeClipboardText())
        vm.cancel()
    }

    @Test fun `a foreground app still copies a take nobody owns`() {
        val vm = readyTake()
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        waitFor { vm.state.value.phase == StudioPhase.READY && !vm.state.value.copyPending }
        assertTrue(vm.state.value.message.startsWith("Copied"))
        vm.cancel()
    }

    // A take can finish before, during or after the app first composes. All three must end the same way.

    @Test fun `a take that is already ready when the app composes is still copied`() {
        val vm = readyTake()
        Thread.sleep(300); shadowOf(Looper.getMainLooper()).idle()
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        waitFor { vm.state.value.phase == StudioPhase.READY && !vm.state.value.copyPending }
        assertTrue(vm.state.value.message.startsWith("Copied"))
        vm.cancel()
    }

    @Test fun `a take that finishes long after the first idle is still copied`() {
        speechMs = 700
        val vm = readyTake()
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        waitFor { vm.state.value.phase == StudioPhase.READY && !vm.state.value.copyPending }
        assertTrue(vm.state.value.message.startsWith("Copied"))
        vm.cancel()
    }

    @Test fun `a take that finishes between two idles is still copied`() {
        speechMs = 120
        val vm = readyTake()
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        repeat(3) { Thread.sleep(80); compose.waitForIdle() }
        waitFor { vm.state.value.phase == StudioPhase.READY && !vm.state.value.copyPending }
        assertTrue(vm.state.value.message.startsWith("Copied"))
        vm.cancel()
    }

    @Test fun `an owned take that finishes long after the first idle is left for the keyboard`() {
        speechMs = 700
        val vm = readyTake()
        VoiceKeyboardPresence.ownedSession = vm.state.value.sessionId
        compose.setContent { BabbleFlowApp(compose.activity, "home", repo, vm) }
        waitFor { vm.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        assertTrue(vm.state.value.copyPending)
        assertEquals("Hello there", vm.consumeClipboardText())
        vm.cancel()
    }
}
