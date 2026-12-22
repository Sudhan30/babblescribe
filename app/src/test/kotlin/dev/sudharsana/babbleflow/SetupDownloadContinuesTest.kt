package dev.sudharsana.babbleflow

import android.content.Context
import android.content.res.Configuration
import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Setup goes on while the speech model downloads: every later step, Back, Cancel, failure, finish, restore, Home and the record button. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupDownloadContinuesTest {
    @get:Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val whisper = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    private val c: Context get() = compose.activity
    private val prefs get() = c.appPrefs()
    private val server = MockWebServer()
    /** Holds the answer back, so the download stays running until a test lets it end. */
    private val release = CountDownLatch(1)
    @Volatile private var answer = 200
    private var finished = 0

    @Before fun reset() {
        awaitTrue("no download left running") { MODEL_CATALOG.none { ModelDownloader.isBusy(it) } }
        awaitStartupStamp(c)
        prefs.edit().clear().commit()
        pendingPrefs().edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                release.await(60, TimeUnit.SECONDS)
                return if (answer == 200) MockResponse().setBody(Buffer().write(body)) else MockResponse().setResponseCode(answer)
            }
        }
        server.start()
    }

    @After fun stop() {
        ModelDownloader.cancel(whisper, c)
        release.countDown()
        awaitTrue("the download ended") { !ModelDownloader.isBusy(whisper) }
        server.shutdown()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
    }

    private fun pendingPrefs() = c.getSharedPreferences("model_downloads", Context.MODE_PRIVATE)

    /** Built once: a tar entry carries the time it was made, so a second build would not match the pinned digest. */
    private val body by lazy { archive() }

    private fun archive(): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(out)).use { tar ->
            for (name in listOf("base-tokens.txt", "base-encoder.int8.onnx", "base-decoder.int8.onnx")) {
                val bytes = "a 0".toByteArray()
                tar.putArchiveEntry(TarArchiveEntry("${whisper.archive}/$name").apply { size = bytes.size.toLong() })
                tar.write(bytes); tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    private fun start(): Boolean {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        return ModelDownloader.startDownload(c, whisper, server.url("/m").toString(), sha, files = emptyList())
    }

    private fun studio(route: () -> StudioRoute = { StudioRoute(true, whisper.archive, "This phone") }): StudioViewModel {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "setup-dl-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        return StudioViewModel(c, repo, { StudioViewModelTest.FakeMic() }, StudioSpeechProcessor { _, _ -> StudioText("x") }, route, { true })
    }

    private var free = Long.MAX_VALUE
    private fun setup() = ModelSetup(c, { free }) { start() }

    private fun show(tester: StateRestorationTester? = null) {
        val vm = studio()
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            BabbleFlowTheme(false) { FirstRunFlow(compose.activity, prefs, vm, StudioState(), { }, { finished++ }, setup()) }
        }
        if (tester != null) tester.setContent(content) else compose.setContent(content)
    }

    /** A dialog's button is in no scroll area, every other one is. */
    private fun tap(text: String) = compose.onNodeWithText(text).also { runCatching { it.performScrollTo() } }.performClick()
    private fun shows(text: String) = compose.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()
    private fun await(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(tag: String) = compose.waitUntilIdling { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun startFromTheModelStep() {
        tap("On my phone")
        tap("Choose a different model")
        tap("Whisper Base (multilingual)")
        tap("Download Whisper Base (multilingual)")
        if (isMetered(c)) tap(c.getString(R.string.phone_dialog_download_mobile))
        assertTrue(ModelDownloader.isBusy(whisper))
    }

    private fun toPolishing() {
        startFromTheModelStep()
        tap("Continue")
        compose.onNodeWithTag("setup-polish-continue").assertExists()
    }

    private fun polishingToMic() = compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()

    @Test fun continueIsOfferedAtOnceAndBackNeverCancels() {
        show()
        toPolishing()
        // The phone route is stored on Continue, so the model is used the moment it lands, wherever the person is by then.
        assertEquals(whisper.archive, prefs.getString("model_name", null))
        assertEquals("phone", prefs.getString(FirstRun.KEY, null))
        shows("Speech model: download")
        tap("Back")
        shows("Get a speech model")
        compose.onNodeWithText("Continue").performScrollTo().assertIsDisplayed()
        tap("Back")
        compose.onNodeWithText("How should BabbleScribe hear you?").assertExists()
        assertTrue(ModelDownloader.isBusy(whisper))
        tap("On my phone")
        shows("You can keep going.")
    }

    @Test fun theLineStaysOnEveryLaterStepAndPracticeWaits() {
        show()
        toPolishing()
        compose.onNodeWithTag("setup-download").assertExists()
        polishingToMic()
        compose.onNodeWithTag("setup-download").assertExists()
        tap("Skip practice") // the microphone is not allowed: on to the last step
        shows("Dictate in other apps")
        compose.onNodeWithTag("setup-download").assertExists()
        tap("Back")
        shows("You can try dictation when the speech model is ready.")
        compose.onNodeWithTag("setup-download-cancel").assertExists()
        compose.onNodeWithText("Start recording").assertDoesNotExist()
        compose.onNodeWithText("Skip practice").assertExists()
        compose.onNodeWithText("Finish later").assertDoesNotExist()
        release.countDown()
        await("Start recording")
        gone("setup-download")
        compose.onNodeWithText("Skip practice").assertExists()
        // The wait ending is announced: the line is a live region.
        compose.onNode(hasText("is installed and turned on.", substring = true) and hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))).assertExists()
        assertEquals(0, finished)
    }

    @Test fun skippingAWaitingPracticeReachesTheLastStepAndNotNowEndsOnHome() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        show()
        toPolishing()
        polishingToMic()
        tap("Continue")
        shows("You can try dictation when the speech model is ready.")
        tap("Skip practice")
        shows("Turn on floating mic")
        shows("Turn on voice keyboard")
        assertEquals(0, finished)
        tap("Not now")
        assertEquals(1, finished)
        assertTrue(ModelDownloader.isBusy(whisper))
    }

    @Test fun aDownloadThatFinishesOnALaterStepTakesTheLineAway() {
        show()
        toPolishing()
        polishingToMic()
        tap("Skip practice")
        release.countDown()
        gone("setup-download")
        assertTrue(ModelDownloader.isInstalled(c, whisper))
    }

    @Test fun cancelIsItsOwnActionAndLeavesOneRetry() {
        show()
        toPolishing()
        compose.onNodeWithTag("setup-download-cancel").performScrollTo().performClick()
        release.countDown()
        await("Download cancelled.")
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
    }

    @Test fun aFailureShowsOneRetryWhereverThePersonIs() {
        answer = 404
        show()
        toPolishing()
        release.countDown()
        await("The download stopped before it finished.")
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
        polishingToMic()
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
        tap("Skip practice")
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
        tap("Back") // practice
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
        compose.onNodeWithText("Skip practice").assertExists()
        val message = compose.onNodeWithText("The download stopped before it finished.", substring = true).fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithTag("setup-download-retry").fetchSemanticsNode().boundsInRoot
        assertTrue("room between the message and Retry: ${retry.top - message.bottom}", retry.top - message.bottom >= 8 * compose.activity.resources.displayMetrics.density)
        answer = 200
        awaitTrue("the failed run ended") { !ModelDownloader.isBusy(whisper) }
        tap("Retry download")
        if (isMetered(c)) tap(c.getString(R.string.phone_dialog_download_mobile))
        await("Start recording")
    }

    @Test fun rotationKeepsTheStepAndTheDownload() {
        val restore = StateRestorationTester(compose)
        show(restore)
        toPolishing()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("setup-polish-continue").assertExists()
        shows("Speech model: download")
        assertTrue(ModelDownloader.isBusy(whisper))
    }

    @Test fun afterProcessDeathAPendingDownloadReadsAsPausedWithOneRetry() {
        // What a new process knows: the pending entry, and no state at all.
        pendingPrefs().edit().putStringSet("pending", setOf(whisper.archive)).commit()
        assertEquals(ModelPhase.Paused, setup().phase(whisper))
        prefs.edit().putString("model_name", whisper.archive).putString(FirstRun.KEY, "phone").commit()
        assertEquals(true, phoneDownload(c)?.stopped)
        assertEquals(HomeStep.MODEL_STOPPED, home().step)
        compose.setContent {
            BabbleFlowTheme(false) {
                ModelStepContent(whisper, ModelPhase.Paused, MODEL_CATALOG, whisper, {}, {}, {}, {}, {}, {})
            }
        }
        shows("The speech model download is paused.")
        compose.onAllNodesWithText("Retry download").assertCountEquals(1)
        compose.onNodeWithText("Continue").assertExists()
    }

    private fun home() = homeState(c, prefs, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), microphone = true)

    @Test fun homeSaysTheModelIsDownloadingThenStoppedThenNothing() {
        GuidedSetup.activate(c, prefs, whisper)
        assertEquals(HomeStep.CHOOSE_MODEL, home().step)
        answer = 404
        start()
        assertEquals(HomeStep.MODEL_DOWNLOADING, home().step)
        assertEquals("The speech model is still downloading.", home().headline(c))
        release.countDown()
        awaitTrue("the failed run ended") { !ModelDownloader.isBusy(whisper) }
        assertEquals(HomeStep.MODEL_STOPPED, home().step)
        answer = 200
        start()
        awaitTrue("installed") { !ModelDownloader.isBusy(whisper) }
        assertEquals(null, home().step)
    }

    @Test fun recordingDuringTheDownloadExplainsInsteadOfSayingTheModelIsMissing() {
        GuidedSetup.activate(c, prefs, whisper)
        start()
        val vm = studio { StudioRoute.capture(c) }
        vm.start()
        val state = vm.state.value
        assertEquals(StudioPhase.ERROR, state.phase)
        assertEquals(c.getString(R.string.model_still_downloading), state.message)
        assertEquals(StudioFault.MODEL_MISSING, state.failure?.fault)
        assertEquals(c.getString(R.string.model_still_downloading), OverlayErrors.sentence(state, null) { c.getString(it) })
        // With nothing downloading it is the ordinary missing model again.
        ModelDownloader.cancel(whisper, c)
        release.countDown()
        awaitTrue("cancelled") { !ModelDownloader.isBusy(whisper) }
        val after = studio { StudioRoute.capture(c) }.also { it.start() }.state.value
        assertEquals(StudioFault.MODEL_MISSING, after.failure?.fault)
        assertFalse(after.message == c.getString(R.string.model_still_downloading))
    }

    @Test fun homeWhileTheModelIsOnItsWayNamesNoMissingModelAndOffersNoRecording() {
        GuidedSetup.activate(c, prefs, whisper)
        answer = 404
        start()
        var ui by androidx.compose.runtime.mutableStateOf(home())
        compose.setContent { BabbleFlowTheme(false) { HomeContent(ui) } }
        fun check() {
            compose.onNodeWithText(c.getString(R.string.home_chip_no_model)).assertDoesNotExist()
            compose.onNodeWithText(c.getString(R.string.home_recent_empty)).assertDoesNotExist()
            compose.onNodeWithText("Your notes appear here once you can dictate.").assertExists()
        }
        assertEquals(HomeStep.MODEL_DOWNLOADING, ui.step)
        check()
        release.countDown()
        awaitTrue("the failed run ended") { !ModelDownloader.isBusy(whisper) }
        compose.runOnIdle { ui = home() }
        assertEquals(HomeStep.MODEL_STOPPED, ui.step)
        check()
    }

    @Test fun retryFromHomeOpensModelsWhereTheReasonShows() {
        GuidedSetup.activate(c, prefs, whisper)
        answer = 404
        start()
        release.countDown()
        awaitTrue("the failed run ended") { !ModelDownloader.isBusy(whisper) }
        val opened = mutableListOf<String>()
        compose.setContent {
            BabbleFlowTheme(false) { HomeScreen(c, prefs, 0, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), {}, { opened += it }) }
        }
        tap("Retry")
        if (isMetered(c)) tap(c.getString(R.string.phone_dialog_download_mobile))
        compose.waitForIdle()
        assertEquals(listOf("models"), opened)
        // The real address is not reachable from a test: stop what Retry started.
        ModelDownloader.cancel(whisper, c)
    }

    @Test fun withTwoLanguagesATakeDuringTheDownloadIsRefusedBeforeItRecords() {
        assertTrue(LanguagePair.setPair(c, "es", "en"))
        GuidedSetup.activate(c, prefs, whisper)
        start()
        val vm = studio { StudioRoute.capture(c) }
        vm.start()
        val state = vm.state.value
        assertEquals(StudioPhase.ERROR, state.phase)
        assertEquals(c.getString(R.string.model_still_downloading), state.message)
        assertEquals(true, state.failure?.downloading)
    }

    @Test fun anotherModelDownloadingSaysNothingAboutTheChosenOne() {
        prefs.edit().putString("model_name", MODEL_CATALOG.first { it != whisper }.archive).commit()
        start()
        assertEquals(null, phoneDownload(c))
    }

    @Test fun theLastStepSaysTheKeyboardIsOn() {
        compose.setContent { BabbleFlowTheme(false) { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}, ImeStatus.ENABLED, {}) } }
        compose.onNodeWithText(c.getString(R.string.l10n_su_kbd_on)).assertExists()
    }

    private fun backToTheModelStepAndOnAgain(shown: String) {
        tap("Back")
        await(shown)
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithTag("setup-polish-continue").assertExists()
    }

    @Test fun aFailureAfterContinuingDoesNotTrapThePersonOnTheModelStep() {
        answer = 404
        show()
        toPolishing()
        release.countDown()
        await("The download stopped before it finished.")
        backToTheModelStepAndOnAgain("Get a speech model")
    }

    @Test fun aCancelAfterContinuingDoesNotTrapThePersonOnTheModelStep() {
        show()
        toPolishing()
        compose.onNodeWithTag("setup-download-cancel").performScrollTo().performClick()
        release.countDown()
        await("Download cancelled.")
        backToTheModelStepAndOnAgain("Download cancelled.")
    }

    @Test fun fullStorageAfterContinuingDoesNotTrapThePersonOnTheModelStep() {
        show()
        toPolishing()
        compose.onNodeWithTag("setup-download-cancel").performScrollTo().performClick()
        release.countDown()
        await("Download cancelled.")
        free = 0
        backToTheModelStepAndOnAgain("Check again")
    }

    @Test fun aFailureBeforeTheFirstContinueOffersNoContinue() {
        answer = 404
        show()
        startFromTheModelStep()
        release.countDown()
        await("The download stopped before it finished.")
        compose.onNodeWithText("Continue").assertDoesNotExist()
    }

    @Test fun thePausedModelStepDoesNotSayTheDownloadContinues() {
        compose.setContent { BabbleFlowTheme(false) { ModelStepContent(whisper, ModelPhase.Paused, MODEL_CATALOG, whisper, {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Continue").assertExists()
        compose.onNodeWithText("You can keep going.", substring = true).assertDoesNotExist()
    }

    @Test fun theLineReadsAsProgressAndTwoNamedButtonsToAScreenReader() {
        var cancelled = 0
        compose.setContent { BabbleFlowTheme(false) { SetupDownloadStatus(ModelPhase.Downloading(0.5f), {}, { cancelled++ }) } }
        compose.onNodeWithText("Speech model: downloading 50%").assertExists()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.5f, 0f..1f))).assertExists()
        compose.onNode(hasText("Cancel download") and hasClickAction()).assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f)).performClick()
        assertEquals(1, cancelled)
    }

    /** Every new line in all nine languages: present, its number filled in, and not left in English. */
    @Test fun theNewLinesExistInEveryLanguage() {
        val ids = listOf(
            R.string.setup_dl_starting, R.string.setup_dl_installing, R.string.setup_dl_paused, R.string.setup_dl_missing, R.string.setup_dl_wait,
            R.string.home_recent_empty_wait, R.string.model_still_downloading, R.string.home_head_downloading, R.string.home_head_download_stopped,
            R.string.home_step_see_download, R.string.setup_other_body, R.string.setup_kbd_line, R.string.setup_stage_other_apps,
        )
        for (tag in listOf("es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")) {
            val local = c.createConfigurationContext(Configuration(c.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
            ids.forEach { assertFalse("$tag ${c.resources.getResourceEntryName(it)}", local.getString(it) == c.getString(it)) }
            assertTrue(tag, local.getString(R.string.setup_dl_progress, 42).contains("42"))
        }
    }

    private var shown by androidx.compose.runtime.mutableStateOf<@androidx.compose.runtime.Composable () -> Unit>({})

    /** The new content at the narrowest screen and the largest text: nothing clipped, broken inside a word or pushed off the side. */
    private fun fits() {
        compose.setContent { BabbleFlowTheme(false) { shown() } }
        val failed = ModelPhase.Failed(DownloadFailure.NETWORK, "x")
        val screens: List<@androidx.compose.runtime.Composable () -> Unit> = listOf(
            { ModelStepContent(whisper, ModelPhase.Downloading(0.42f), MODEL_CATALOG, whisper, {}, {}, {}, {}, {}, {}) },
            { ModelStepContent(whisper, ModelPhase.Paused, MODEL_CATALOG, whisper, {}, {}, {}, {}, {}, {}) },
            { PracticeStepContent(StudioState(), true, false, "", {}, {}, {}, {}, {}, {}, download = ModelPhase.Downloading(0.42f)) },
            { PracticeStepContent(StudioState(), true, false, "", {}, {}, {}, {}, {}, {}, download = failed) },
            { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}, ImeStatus.OFF, {}) },
            { FloatingMicStepContent(true, false, false, {}, {}, {}, {}, {}, ImeStatus.CURRENT, {}) },
        )
        screens.forEachIndexed { i, screen ->
            compose.runOnIdle { shown = screen }
            compose.waitForIdle()
            assertEquals("screen $i", emptyList<LayoutFinding>(), LayoutFindings.collect(compose))
        }
        // Home's own chips are not part of this change, so only the new heading and button are held to the rule there.
        for (step in listOf(HomeStep.MODEL_DOWNLOADING, HomeStep.MODEL_STOPPED)) {
            compose.runOnIdle { shown = { HomeContent(HomeUiState(step = step)) } }
            compose.waitForIdle()
            val ours = setOf(c.getString(step.headlineRes), c.getString(step.labelRes), c.getString(R.string.home_recent_empty_wait))
            assertEquals("$step", emptyList<LayoutFinding>(), LayoutFindings.collect(compose).filter { it.text in ours })
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 2f) fun englishFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "es-w320dp-h640dp-xhdpi", fontScale = 2f) fun spanishFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "fr-w320dp-h640dp-xhdpi", fontScale = 2f) fun frenchFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "it-w320dp-h640dp-xhdpi", fontScale = 2f) fun italianFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "ja-w320dp-h640dp-xhdpi", fontScale = 2f) fun japaneseFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "pt-rBR-w320dp-h640dp-xhdpi", fontScale = 2f) fun portugueseFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "ru-w320dp-h640dp-xhdpi", fontScale = 2f) fun russianFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "tr-w320dp-h640dp-xhdpi", fontScale = 2f) fun turkishFitsAt320dpAndDoubleText() = fits()
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi", fontScale = 2f) fun chineseFitsAt320dpAndDoubleText() = fits()
}
