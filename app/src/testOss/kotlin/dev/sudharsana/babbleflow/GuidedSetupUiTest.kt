@file:Suppress("StateFlowValueCalledInComposition")

package dev.sudharsana.babbleflow

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The guided first run on screen: the walk through the steps, back-out, and a light and dark render of every step. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedSetupUiTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val whisper = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    private val prefs get() = compose.activity.appPrefs()

    @Before fun reset() {
        // A download thread another test left behind would keep a model "busy" and hide an install. Wait on that condition, not on a clock.
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        while (MODEL_CATALOG.any { ModelDownloader.isBusy(it) } && System.nanoTime() < until) Thread.sleep(5)
        // The application's startup threads write bookkeeping preferences and files at any moment; let them finish before clearing, so nothing lands after.
        awaitStartupStamp(compose.activity)
        prefs.edit().clear().commit()
        File(compose.activity.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(compose.activity, it) }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val file = File("../artifacts/screenshots", "$name.png")
        compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().lastOrNull { it.isShown && it.width > 0 } ?: compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.length() > 5_000)
    }

    private fun archive(): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(out)).use { tar ->
            for ((name, value) in mapOf("${whisper.archive}/base-tokens.txt" to "a 0", "${whisper.archive}/base-encoder.int8.onnx" to "e", "${whisper.archive}/base-decoder.int8.onnx" to "d")) {
                val bytes = value.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes); tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha(body: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

    private fun studio(): StudioViewModel {
        val c = compose.activity
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "guided-ui-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        return StudioViewModel(c, repo, { StudioViewModelTest.FakeMic() }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { StudioRoute(true, whisper.archive, "This phone") }, { true })
    }

    @Test fun theWalkDownloadsOnTapActivatesAndReachesTheMicrophoneStepWithoutAskingForIt() {
        val body = archive()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(body)))
            server.start()
            var starts = 0
            val setup = ModelSetup(compose.activity, { Long.MAX_VALUE }) { m ->
                starts++
                ModelDownloader.startDownload(compose.activity, m, server.url("/m").toString(), sha(body), files = emptyList())
            }
            val vm = studio()
            var finished = false
            compose.setContent {
                BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, vm.state.value, { }, { finished = true }, setup) }
            }
            compose.onNodeWithText("On my phone").performClick()
            compose.onNodeWithText("Get a speech model").assertIsDisplayed()
            assertEquals(0, starts) // arriving here downloaded nothing
            compose.onNodeWithText("Choose a different model").performClick()
            compose.onNodeWithText("Whisper Base (multilingual)").performClick()
            compose.onNodeWithText("Download Whisper Base (multilingual)").assertIsDisplayed()
            assertEquals(emptySet<String>(), prefs.all.keys) // picking changes nothing on disk
            compose.onNodeWithText("Download Whisper Base (multilingual)").performClick()
            // The emulated network is metered, so the question comes first and nothing starts until the confirm tap.
            if (isMetered(compose.activity)) {
                compose.onNodeWithText(compose.activity.getString(R.string.speech_download_title)).assertIsDisplayed()
                assertEquals(0, starts)
                compose.onNodeWithText(compose.activity.getString(R.string.phone_dialog_download_mobile)).performClick()
            }
            assertEquals(1, starts)
            compose.waitUntilIdling { compose.onAllNodesWithText("installed and turned on", substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("phone", prefs.getString(FirstRun.KEY, null))
            assertEquals(whisper.archive, prefs.getString("model_name", null))
            compose.onNodeWithText("Continue").performClick()
            compose.onNodeWithText("Polishing").assertIsDisplayed()
            compose.onNodeWithText("Continue").performScrollTo().performClick()
            compose.onNodeWithText("Allow the microphone").assertIsDisplayed()
            compose.onNodeWithText("Allow microphone").assertIsDisplayed() // waits for a tap
            compose.onNodeWithText("Skip practice").performClick()
            compose.onNodeWithText("Add the floating mic").assertIsDisplayed() // the last step comes before the end
            assertFalse(finished)
            compose.onNodeWithText("Not now").performClick()
            assertTrue(finished)
            assertEquals(1, starts)
        }
    }

    @Test fun backOutAtEachStepKeepsTheStoredStateConsistent() {
        val c = compose.activity
        val setup = ModelSetup(c, { Long.MAX_VALUE }) { error("no download may start without a tap") }
        val vm = studio()
        compose.setContent { BabbleFlowTheme(false) { FirstRunFlow(c, prefs, vm, vm.state.value, { }, { }, setup) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Back").performClick() // model step back to the chooser
        compose.onNodeWithText("How should BabbleScribe hear you?").assertIsDisplayed()
        assertEquals(emptySet<String>(), prefs.all.keys)
        assertTrue(FirstRun.needed(c, prefs))

        // With the model present, back out of the microphone step: the stored route stays the activated phone route.
        ModelDownloader.modelDir(c, whisper).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("e"); File(this, "base-decoder.int8.onnx").writeText("d")
        }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Choose a different model").performClick()
        compose.onNodeWithText("Whisper Base (multilingual)").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Polishing").assertIsDisplayed()
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Allow the microphone").assertIsDisplayed()
        compose.onNodeWithText("Back").performClick() // microphone back to the polishing step
        compose.onNodeWithText("Polishing").assertIsDisplayed()
        compose.onNodeWithText("Back").performScrollTo().performClick() // polishing back to the model step
        compose.onNodeWithText("Get a speech model").assertIsDisplayed()
        assertEquals("phone", prefs.getString(FirstRun.KEY, null))
        assertEquals(whisper.archive, prefs.getString("model_name", null))
        assertTrue(GuidedSetup.phoneOnly(c))
    }

    @Test fun lowStorageShowsTheProblemAndOffersNoDownloadButton() {
        val setup = ModelSetup(compose.activity, { 5L * 1024 * 1024 }) { error("blocked") }
        val vm = studio()
        compose.setContent { BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, vm.state.value, { }, { }, setup) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Not enough free space", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Download recommended model").assertDoesNotExist()
        compose.onNodeWithText("Check again").assertIsDisplayed()
    }

    @Test fun aNetworkFailureSaysTheDownloadContinuesWhereItStopped() {
        compose.setContent { BabbleFlowTheme(false) { modelStep(ModelPhase.Failed(DownloadFailure.NETWORK, "x"))() } }
        // The partial files are kept after a network failure and Retry resumes them (ModelDownloader keepPartial, ModelDownloadResumeTest), so the text must not say otherwise.
        compose.onNodeWithText(compose.activity.getString(R.string.l10n_su_g_fail_network)).assertIsDisplayed()
        compose.onNodeWithText("Nothing partial", substring = true).assertDoesNotExist()
        compose.onNodeWithText("continue where it left off", substring = true).assertIsDisplayed()
    }

    /** The failure line the setup screen shows for [message], the way the downloader writes it: text of the phone's language that ends in its own sentence mark. */
    private fun failureLine(message: String): String {
        val shown = DownloadMessages.text(compose.activity, DownloadState.Error(message))
        compose.setContent { BabbleFlowTheme(false) { modelStep(ModelPhase.Failed(DownloadFailure.OTHER, shown))() } }
        val node = compose.onNode(hasText(compose.activity.getString(R.string.l10n_su_g_fail_other, "").trim(), substring = true)).assertIsDisplayed()
        return node.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
    }

    @Test fun couldNotInstallIsFollowedByOneFullStop() {
        val line = failureLine(DownloadMessages.COULD_NOT_INSTALL)
        assertFalse(line, line.contains(".."))
        assertTrue(line, line.contains("Try again. Nothing partial was kept."))
    }

    @Test fun filesIncompleteIsFollowedByOneFullStop() {
        val line = failureLine(DownloadMessages.FILES_INCOMPLETE)
        assertFalse(line, line.contains(".."))
        assertTrue(line, line.contains("Try again. Nothing partial was kept."))
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun inJapaneseCouldNotInstallIsFollowedByOneFullStop() {
        val line = failureLine(DownloadMessages.COULD_NOT_INSTALL)
        assertFalse(line, line.contains("。。"))
        assertTrue(line, line.contains("お試しください。途中のデータ"))
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun inJapaneseFilesIncompleteIsFollowedByOneFullStop() {
        val line = failureLine(DownloadMessages.FILES_INCOMPLETE)
        assertFalse(line, line.contains("。。"))
        assertTrue(line, line.contains("お試しください。途中のデータ"))
    }

    // ---- Renders: one per step state, light and dark ----

    private var darkState by mutableStateOf(false)
    private var screen by mutableStateOf<@Composable () -> Unit>({})

    /** Renders [content] in light then dark inside one composition; a test may only call setContent once. */
    private fun shot(name: String, content: @Composable () -> Unit) {
        if (!rendering) {
            rendering = true
            compose.setContent {
                BabbleFlowTheme(darkState) {
                    // The app's Scaffold paints this; a bare render needs it for the dark theme.
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { screen() }
                }
            }
        }
        for ((suffix, dark) in listOf("light" to false, "dark" to true)) {
            compose.runOnIdle { darkState = dark; screen = content }
            capture("$name-$suffix")
        }
    }
    private var rendering = false

    private val recommended get() = FirstRun.suggestedModel()
    private fun modelStep(phase: ModelPhase) = @Composable {
        ModelStepContent(recommended, phase, MODEL_CATALOG, recommended, {}, {}, {}, {}, {}, {})
    }

    @Test fun rendersTheChoiceStep() {
        shot("15-guided-1-choice") { SpeechChoiceContent({}) }
    }

    @Test fun rendersTheModelStepStates() {
        shot("15-guided-2a-model-offer", modelStep(ModelPhase.Offer))
        shot("15-guided-2b-model-downloading", modelStep(ModelPhase.Downloading(0.42f)))
        shot("15-guided-2c-model-low-storage", modelStep(ModelPhase.LowStorage(300L * 1024 * 1024, 120L * 1024 * 1024)))
        shot("15-guided-2d-model-network-failure", modelStep(ModelPhase.Failed(DownloadFailure.NETWORK, "Incomplete download")))
        shot("15-guided-2e-model-checksum-failure", modelStep(ModelPhase.Failed(DownloadFailure.CHECKSUM, "integrity")))
        shot("15-guided-2f-model-ready", modelStep(ModelPhase.Ready))
    }

    @Test fun rendersTheMicrophoneStepStates() {
        for ((tag, step) in listOf("ask" to MicStep.ASK, "denied" to MicStep.RETRY, "blocked" to MicStep.SETTINGS, "granted" to MicStep.GRANTED)) {
            shot("15-guided-3-mic-$tag") { MicStepContent(step, {}, {}, {}, {}, {}) }
        }
        compose.onNodeWithText("Continue").assertIsDisplayed()
    }

    @Test fun rendersThePracticeStepStates() {
        val states = listOf(
            "idle" to StudioState(),
            "recording" to StudioState(phase = StudioPhase.RECORDING, level = 0.5f, durationMs = 3000, ephemeral = true),
            "result" to StudioState(phase = StudioPhase.READY, ephemeral = true, text = StudioText("Testing one two three")),
            "error" to StudioState(phase = StudioPhase.ERROR, ephemeral = true, message = "No speech was heard. Try again closer to the mic."),
        )
        for ((tag, state) in states) shot("15-guided-4-practice-$tag") { PracticeStepContent(state, true, false, "", {}, {}, {}, {}, {}, {}) }
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test fun practiceAsksForAShortSentenceAndShowsNoSentenceToRead() {
        compose.setContent { BabbleFlowTheme(false) { PracticeStepContent(StudioState(), true, false, "", {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText(compose.activity.getString(R.string.l10n_su_g_pr_body)).assertIsDisplayed()
        compose.onNodeWithText("Today I am trying", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Start recording").assertIsDisplayed()
    }

    @Test fun practiceStaysOffWhenTheFlowHasACloudStep() {
        compose.setContent { BabbleFlowTheme(false) { PracticeStepContent(StudioState(), false, false, "", {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Start recording").assertDoesNotExist()
        compose.onNodeWithText("Skip practice").assertIsDisplayed()
    }

    // ---- Audit fixes ----

    private fun installWhisper() {
        ModelDownloader.modelDir(compose.activity, whisper).apply {
            mkdirs()
            File(this, "base-tokens.txt").writeText("a 0"); File(this, "base-encoder.int8.onnx").writeText("e"); File(this, "base-decoder.int8.onnx").writeText("d")
        }
    }

    private fun controller(permission: () -> Boolean = { true }, processor: StudioSpeechProcessor = StudioSpeechProcessor { _, _ -> StudioText("Secret keyboard words") }): Pair<StudioController, StudioViewModelTest.FakeMic> {
        val c = compose.activity
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "guided-ctl-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val mic = StudioViewModelTest.FakeMic()
        return StudioController(c, repo, { mic }, processor, { StudioRoute(true, whisper.archive, "This phone") }, permission) to mic
    }

    private fun goToPractice(setup: ModelSetup, vm: StudioViewModel, restore: StateRestorationTester, finished: () -> Unit = {}) {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        restore.setContent {
            val state by vm.state.collectAsState()
            BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, state, { }, finished, setup) }
        }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Choose a different model").performClick()
        compose.onNodeWithText("Whisper Base (multilingual)").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Polishing").assertIsDisplayed() // the polishing step sits between the model and the microphone
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Try your first dictation").assertIsDisplayed()
    }

    /** The controller works on the main looper and a worker thread, neither of which the compose clock drives. */
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(condition())
    }

    private val audio = CapturedAudio(TestPcm.speech1s())

    @Test fun aForeignIncognitoKeyboardTakeSurvivesSkipBackDoneAndRotationAndIsNeverShown() {
        installWhisper()
        val (ctl, mic) = controller()
        ctl.start(copyOnReady = true, source = "keyboard", ephemeral = true)
        mic.finish(audio)
        await { ctl.state.value.phase == StudioPhase.READY }
        val foreignId = ctl.state.value.sessionId
        val vm = StudioViewModel(ctl, false)
        val setup = ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }
        val restore = StateRestorationTester(compose)
        var finished = 0
        goToPractice(setup, vm, restore) { finished++ }
        compose.onNodeWithText("Another recording is open in BabbleScribe", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Start recording").assertDoesNotExist()
        compose.onNodeWithText("Secret keyboard words").assertDoesNotExist()
        restore.emulateSavedInstanceStateRestore() // rotation
        compose.onNodeWithText("Secret keyboard words").assertDoesNotExist()
        fun intact() = ctl.state.value.let { it.sessionId == foreignId && it.phase == StudioPhase.READY && it.source == "keyboard" && it.ephemeral }
        assertTrue(intact())
        compose.onNodeWithText("Back").performClick() // back to the microphone step
        compose.onNodeWithText("Allow the microphone").assertIsDisplayed()
        assertTrue(intact())
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Skip practice").performClick() // Skip
        assertEquals(0, finished) // on to the floating mic step
        compose.onNodeWithText("Not now").performClick()
        assertEquals(1, finished)
        assertTrue(intact())
    }

    @Test fun aForeignFailedTakeIsLeftAlone() {
        installWhisper()
        val (ctl, mic) = controller(processor = { _, _ -> throw IllegalStateException("overlay failure") })
        ctl.start(source = "overlay")
        mic.finish(audio)
        await { ctl.state.value.phase == StudioPhase.ERROR }
        val id = ctl.state.value.sessionId
        val vm = StudioViewModel(ctl, false)
        val restore = StateRestorationTester(compose)
        goToPractice(ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }, vm, restore)
        compose.onNodeWithText("Skip practice").performClick()
        assertEquals(StudioPhase.ERROR, ctl.state.value.phase)
        assertEquals(id, ctl.state.value.sessionId)
    }

    @Test fun ourOwnPracticeTakeSurvivesRotationAndEndsOnSkip() {
        installWhisper()
        val (ctl, mic) = controller()
        val vm = StudioViewModel(ctl, false)
        val restore = StateRestorationTester(compose)
        goToPractice(ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }, vm, restore)
        compose.waitUntilIdling { runCatching { compose.onNodeWithText("Start recording").assertIsEnabled() }.isSuccess }
        compose.onNodeWithText("Start recording").performClick()
        assertTrue(mic.started)
        val id = ctl.state.value.sessionId
        assertEquals("studio", ctl.state.value.source)
        restore.emulateSavedInstanceStateRestore() // rotation
        compose.onNodeWithText("Stop").assertIsDisplayed()
        assertEquals(StudioPhase.RECORDING, ctl.state.value.phase)
        assertEquals(id, ctl.state.value.sessionId)
        compose.onNodeWithText("Skip practice").performClick()
        assertEquals(StudioPhase.IDLE, ctl.state.value.phase)
    }

    @Test fun aDownloadThatFinishedWhileTheChooserShowedStillActivatesWhenTheUserReturns() {
        val setup = ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }
        val vm = studio()
        compose.setContent { BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, vm.state.value, { }, { }, setup) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Choose a different model").performClick()
        compose.onNodeWithText("Whisper Base (multilingual)").performClick()
        compose.onNodeWithText("Back").performScrollTo().performClick()
        installWhisper() // the cancelled download completed anyway, while the chooser was on screen
        compose.onNodeWithText("On my phone").performClick() // the pick is remembered, so the model step opens on the installed model
        // Compose runs the activation effect before it reports idle, so there is nothing to poll for.
        compose.waitForIdle()
        assertEquals(whisper.archive, prefs.getString("model_name", null))
        assertEquals("phone", prefs.getString(FirstRun.KEY, null))
        compose.onNodeWithText("installed and turned on", substring = true).assertIsDisplayed()
    }

    @Test fun anEnglishOnlyRecommendationOffersTheMultilingualModelThroughOneButton() {
        val vm = studio()
        compose.setContent { BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, vm.state.value, { }, { }, ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no") }) } }
        compose.onNodeWithText("On my phone").performClick()
        compose.onNodeWithText("Speak another language?").assertIsDisplayed()
        compose.onNodeWithText("Choose a different model").performClick()
        compose.onNodeWithText("Suggested for many languages", substring = true).assertIsDisplayed()
        assertEquals(setOf<String>(), setOf<String>().also { assertFalse(prefs.contains("model_name")) })
    }

    @Test fun theBlockedMicrophoneStateOffersSettingsAndTryAgain() {
        compose.setContent { BabbleFlowTheme(false) { MicStepContent(MicStep.SETTINGS, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Open app settings").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("Android will not ask again", substring = true).assertDoesNotExist()
    }

    @Test fun aStartThatFailsAtOnceCanBeRetriedWithoutAForeignRecordingMessage() {
        installWhisper()
        var allowed = false
        val (ctl, mic) = controller(permission = { allowed })
        val vm = StudioViewModel(ctl, false)
        goToPractice(ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }, vm, StateRestorationTester(compose))
        compose.waitUntilIdling { runCatching { compose.onNodeWithText("Start recording").assertIsEnabled() }.isSuccess }
        compose.onNodeWithText("Start recording").performClick()
        assertEquals(StudioPhase.ERROR, ctl.state.value.phase)
        compose.onNodeWithText("Allow microphone access", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Another recording is open", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(StudioPhase.IDLE, ctl.state.value.phase) // the failed start was ours, so it was cleared
        compose.onNodeWithText("Another recording is open", substring = true).assertDoesNotExist()
        allowed = true
        compose.onNodeWithText("Start recording").performClick()
        assertTrue(mic.started)
        assertEquals(StudioPhase.RECORDING, ctl.state.value.phase)
    }

    @Test fun finishingTheActivityMidPracticeCancelsOurTakeButRotationDoesNot() {
        installWhisper()
        val (ctl, mic) = controller()
        val vm = StudioViewModel(ctl, false)
        val restore = StateRestorationTester(compose)
        goToPractice(ModelSetup(compose.activity, { Long.MAX_VALUE }) { error("no download") }, vm, restore)
        compose.waitUntilIdling { runCatching { compose.onNodeWithText("Start recording").assertIsEnabled() }.isSuccess }
        compose.onNodeWithText("Start recording").performClick()
        assertTrue(mic.started)
        restore.emulateSavedInstanceStateRestore() // composition disposed, activity not finishing
        assertEquals(StudioPhase.RECORDING, ctl.state.value.phase)
        compose.activity.finish() // swiped away: the composition goes with an activity that is finishing
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
        await { ctl.state.value.phase == StudioPhase.IDLE }
        assertEquals(StudioPhase.IDLE, ctl.state.value.phase)
    }
}
