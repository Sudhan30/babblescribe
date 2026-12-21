package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

/**
 * The whole first run on the phone path, from a fresh install to one dictated take and Home, with a fake microphone and a fake model.
 *
 * The app keeps its navigation controller private, so the test cannot list routes. It proves the same thing from the screen: every step of the
 * wizard shows its own "Step N of M" header, so the run never left the wizard, and at every step no Settings screen and no bottom bar is shown.
 * Routing a step through any other screen (for example the polishing step through `polish-style`) removes the header and fails the test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FirstRunJourneyTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val spoken = "Hello world."

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.5f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun freshInstall() {
        val c = compose.activity
        c.appPrefs().edit().clear().putBoolean("asked_recording_notifications", true).commit()
        File(c.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        // The model the wizard offers is already on disk, so the step ends in "installed" with no network.
        val offered = FirstRun.suggestedModel(prefs = c.appPrefs())
        assertEquals(ModelArchitecture.NEMO_CTC, offered.architecture)
        ModelDownloader.modelDir(c, offered).apply { mkdirs(); File(this, "tokens.txt").writeText("a 0"); File(this, "model.int8.onnx").writeText("model") }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "journey-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val route = StudioRoute(true, offered.archive, "This phone")
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true })
    }

    private fun onStep(n: Int) {
        compose.waitUntilIdling { compose.onAllNodesWithText("Step $n of ", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertNoSettings()
    }

    /** No Settings screen, no declared tab and no bottom bar: the wizard owns the screen. */
    private fun assertNoSettings() {
        listOf("Advanced", "Settings", "Notes", "Insights").forEach {
            compose.onAllNodesWithText(it, useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test fun aNewInstallReachesATranscriptAndHomeWithoutSettings() {
        val c = compose.activity
        assertTrue(FirstRun.needed(c, c.appPrefs()))
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }

        // Chooser: the phone path.
        compose.onNodeWithText("How should BabbleScribe hear you?").assertIsDisplayed()
        assertNoSettings()
        compose.onNodeWithText("On my phone").performClick()

        // 1. Speech model: already installed, so Continue.
        onStep(2)
        compose.onNodeWithText("Get a speech model").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()

        // 2. Polishing: starts off with one switch; Continue keeps it off.
        onStep(3)
        compose.onNodeWithText("Polish my dictation").assertIsDisplayed()
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()

        // 3. Microphone: already allowed.
        onStep(4)
        compose.onNodeWithText("Microphone allowed.").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()

        // 4. Practice: one take with the fake microphone and the fake model.
        onStep(5)
        // The button is disabled until the step has checked, off the main thread, that the route is the phone. A click before that does nothing.
        compose.waitUntilIdling { compose.onAllNodes(hasText("Start recording") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Start recording").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Stop").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Stop").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(spoken).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Your words appear here").assertIsDisplayed()
        compose.onNodeWithText(spoken).assertIsDisplayed()
        assertNoSettings()
        compose.onNodeWithTag("setup-practice-next").assertTextEquals("Continue").performScrollTo().performClick()

        // 5. Floating mic: skipped, which ends setup.
        onStep(6)
        compose.onNodeWithText("Not now").performScrollTo().performClick()

        // The run ends on Home, with the phone route stored and the practice take not saved.
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Try your first dictation").assertDoesNotExist()
        assertEquals(FirstRunChoice.PHONE.key, c.appPrefs().getString(FirstRun.KEY, null))
        assertTrue(!FirstRun.needed(c, c.appPrefs()))
        assertEquals(0, kotlinx.coroutines.runBlocking { history.entries() }.size)
    }

    /** The model is still on its way: setup goes on at once, the tap count is the ceiling, and Home says what is happening. */
    @Test fun aNewInstallFinishesSetupWhileTheModelIsStillDownloading() {
        val c = compose.activity
        val offered = FirstRun.suggestedModel(prefs = c.appPrefs())
        ModelDownloader.modelDir(c, offered).deleteRecursively()
        val release = java.util.concurrent.CountDownLatch(1)
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    release.await(60, java.util.concurrent.TimeUnit.SECONDS)
                    return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                }
            }
            server.start()
            try {
                assertTrue(ModelDownloader.startDownload(c, offered, server.url("/m").toString(), offered.sha256, files = emptyList()))
                compose.setContent { BabbleFlowApp(c, "home", history, studio) }
                var taps = 0
                fun tap(text: String) { compose.onNodeWithText(text).performScrollTo().performClick(); taps++ }
                tap("On my phone")
                onStep(2); tap("Continue")
                onStep(3); compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick(); taps++
                onStep(4); tap("Continue")
                onStep(5); tap("Skip practice")
                onStep(6); tap("Not now")
                compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("The speech model is still downloading.").assertIsDisplayed()
                assertEquals("taps from the chooser to Home", 6, taps)
                assertTrue(ModelDownloader.isBusy(offered))
            } finally {
                ModelDownloader.cancel(offered, c)
                release.countDown()
                awaitTrue("the download ended") { !ModelDownloader.isBusy(offered) }
            }
        }
    }
}
