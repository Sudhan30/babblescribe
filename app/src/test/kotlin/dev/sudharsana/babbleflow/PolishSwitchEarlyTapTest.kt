package dev.sudharsana.babbleflow

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.After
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A tap that turns polishing on while the phone is still being read is remembered and decided once, when the read ends. It never turns anything on without
 * the question that would have been asked, a second tap changes nothing, and leaving the page drops it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishSwitchEarlyTapTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gib = 1024L * 1024 * 1024
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val held = CountDownLatch(1)
    @Volatile private var readFails = false
    /** How long each read takes once [held] is open. */
    @Volatile private var slow = 0L
    private var page by mutableStateOf(true)

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        PhoneOnly.set(c, false)
        val test = Thread.currentThread()
        LocalPhoneModel.deviceProvider = {
            if (Thread.currentThread() !== test) { held.await(30, TimeUnit.SECONDS); Thread.sleep(slow) }
            check(!readFails) { "the phone cannot be read" }
            LocalPolishDevice(listOf("arm64-v8a"), 16L * gib, 50L * gib)
        }
        LocalPolishDownloads.resetForTest()
        File(c.filesDir, "models/polish").deleteRecursively()
    }
    @After fun teardown() {
        held.countDown()
        PhoneOnly.set(c, false)
        LocalPhoneModel.deviceProvider = { LocalPolishDevice(android.os.Build.SUPPORTED_ABIS.toList(), 0L, 0L) }
        LocalPolishDownloads.resetForTest()
        File(c.filesDir, "models/polish").deleteRecursively()
        FakeAndroidKeyStore.remove()
    }

    private fun seedReadyModel() {
        val dir = File(c.filesDir, "models/polish").apply { mkdirs() }
        val file = File(dir, e2b.fileName)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(e2b.bytes) }
        File(dir, "${e2b.id}.ok.json").writeText(
            """{"sha256":"${e2b.sha256}","bytes":${e2b.bytes},"mtime":${file.lastModified()},"verifiedAt":1,"appVersion":"${BuildConfig.VERSION_NAME}"}""",
        )
    }
    private fun groqForSpeech() {
        Connections.save(c, Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq"), "gsk_1")
        SpeechFlows.useFirst(c, "g1", model = "whisper-large-v3", language = "auto")
    }
    private fun missingPhoneStepUnderPhoneOnly() { PolishFlows.addPhone(c, e2b.id, enable = false); PhoneOnly.set(c, true) }

    private fun setupStage() {
        compose.setContent { BabbleFlowTheme(false) { if (page) SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        compose.waitForIdle()
    }
    private fun tapSwitch() { compose.onNode(isToggleable()).performScrollTo().performClick(); compose.waitForIdle() }
    private fun readEnds() { held.countDown(); compose.awaitBackgroundWorkDone() }
    private fun on() = PolishFlows.load(c).enabled
    private val downloadQuestion get() = c.getString(R.string.phone_dialog_body, e2b.displayName)
    private fun asked(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun laterLine() = compose.onAllNodesWithTag("setup-polish-later").fetchSemanticsNodes().isNotEmpty()
    private fun assertNothingHappened() {
        assertFalse("polishing stays off", on())
        assertFalse(asked(downloadQuestion)); assertFalse(asked("Use Groq for polishing?")); assertFalse(laterLine())
    }

    @Test fun `a missing model under On this phone only asks about the download once the phone is read`() {
        missingPhoneStepUnderPhoneOnly()
        setupStage(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertTrue(asked(downloadQuestion)); assertFalse(on())
    }

    @Test fun `with nothing set up the download question comes once the phone is read`() {
        setupStage(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertTrue(asked(downloadQuestion)); assertFalse(on()); assertFalse(laterLine())
    }

    @Test fun `a ready model turns polishing on once the phone is read`() {
        seedReadyModel()
        setupStage(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertTrue(on()); assertEquals(e2b.id, PolishFlows.load(c).steps.single().model)
    }

    @Test fun `the cloud question is still asked and nothing turns on before it`() {
        groqForSpeech()
        setupStage(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertTrue(asked("Use Groq for polishing?")); assertFalse(on()); assertTrue(PolishFlows.load(c).steps.isEmpty())
    }

    @Test fun `a read that fails still decides, so the switch is not stuck`() {
        readFails = true
        setupStage(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertTrue(laterLine()); assertFalse(on())
    }

    @Test fun `a second tap while the first waits is ignored, and the tap acts once`() {
        missingPhoneStepUnderPhoneOnly()
        setupStage(); tapSwitch(); tapSwitch()
        assertNothingHappened()
        readEnds()
        assertEquals(1, compose.onAllNodesWithText(downloadQuestion).fetchSemanticsNodes().size); assertFalse(on())
        compose.onNodeWithText(c.getString(R.string.phone_model_cancel)).performClick(); compose.awaitBackgroundWorkDone()
        assertFalse("no second question is waiting behind the first", asked(downloadQuestion)); assertFalse(on())
    }

    @Test fun `a page that is left drops the tap`() {
        seedReadyModel()
        setupStage(); tapSwitch()
        page = false; compose.waitForIdle()
        readEnds()
        assertFalse(on())
        page = true; compose.awaitBackgroundWorkDone()
        assertNothingHappened()
    }

    @Test fun `a page that is paused drops the tap, as one being left by navigation is`() {
        groqForSpeech()
        setupStage(); tapSwitch()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        readEnds()
        assertNothingHappened()
    }

    @Test fun `a cloud step that can run turns polishing on without waiting for the phone`() {
        Connections.save(c, Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq"), "gsk_1")
        PolishFlows.save(c, PolishFlow(1, false, listOf(FlowStep("g1", addedAt = 1, model = "llama"))))
        SpeechFlows.save(c, SpeechFlows.load(c).copy(cloudAllowed = true))
        setupStage(); tapSwitch()
        assertTrue(on())
    }

    /**
     * A running download gives a new progress value for every frame, with reads that take longer than a frame. Returns whether [done] came true
     * after one tap while the values kept coming.
     */
    private fun tapWhileDownloading(done: () -> Boolean): Boolean {
        slow = 60; held.countDown()
        LocalPolishDownloads.publish(e2b.id, DownloadState.Downloading(0f))
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStep(c, onContinue = {}, onBack = {}) } }
        // Held once and invoked directly, so the tap adds no frames of its own.
        val tap = compose.onNode(isToggleable()).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        var tick = 0
        fun frame() {
            LocalPolishDownloads.publish(e2b.id, DownloadState.Downloading(++tick / 10_000f))
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(15); shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeByFrame(); shadowOf(Looper.getMainLooper()).idle()
        }
        repeat(3) { frame() }
        compose.runOnUiThread { tap() }
        return (1..100).any { frame(); done() }
    }

    @Test fun `a tap while the step's model downloads is decided while the download runs`() {
        PolishFlows.addPhone(c, e2b.id, enable = false)
        assertTrue(tapWhileDownloading { on() })
    }

    @Test fun `a tap while another model than the step's downloads is decided while the download runs`() {
        PolishFlows.addPhone(c, LocalPolishModels.GEMMA_4_E4B.id, enable = false)
        assertTrue(tapWhileDownloading { on() })
    }

    @Test fun `a tap while a model downloads with no phone step yet is decided while the download runs`() {
        assertTrue(tapWhileDownloading { asked(downloadQuestion) })
        assertFalse(on())
    }

    @Test fun `a phone step whose model is downloading turns on without waiting for the phone`() {
        PolishFlows.addPhone(c, e2b.id, enable = false)
        LocalPolishDownloads.publish(e2b.id, DownloadState.Downloading(0.4f))
        setupStage(); tapSwitch()
        assertTrue(on())
    }

    @Test fun `Settings, Polishing waits for the phone too`() {
        missingPhoneStepUnderPhoneOnly()
        val visited = mutableListOf<String>()
        compose.setContent { BabbleFlowTheme(false) { PolishingSettingsScreen(c, c.appPrefs(), 0, navigate = { visited += it }) } }
        compose.waitForIdle()
        tapSwitch()
        assertFalse(on()); assertFalse(asked(downloadQuestion)); assertTrue(visited.isEmpty())
        readEnds()
        assertTrue(asked(downloadQuestion)); assertFalse(on()); assertTrue(visited.isEmpty())
    }
}
