package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** The Models screen follows the download engine while it stays open: no leaving and coming back to see progress. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelsScreenLiveProgressTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    private val server = MockWebServer()

    @After fun tearDown() {
        ModelDownloader.cancel(model)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ModelDownloader.isBusy(model) && System.nanoTime() < end) Thread.sleep(10)
        ModelDownloader.delete(compose.activity, model)
        server.shutdown()
    }

    private fun progressTexts(): List<String> = compose.onAllNodes(hasText("Downloading", substring = true))
        .fetchSemanticsNodes().flatMap { (it.config.getOrNull(SemanticsProperties.Text) ?: emptyList<androidx.compose.ui.text.AnnotatedString>()).map { t -> t.text } }

    @Test fun `visible progress text changes as the engine emits progress without leaving the screen`() {
        ModelDownloader.delete(compose.activity, model)
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(2 * 1024 * 1024))).throttleBody(32 * 1024, 150, TimeUnit.MILLISECONDS))
        server.start()
        compose.setContent { ModelsScreen(compose.activity, compose.activity.appPrefs(), 0, {}) }
        compose.onNodeWithText("All").performClick()
        ModelDownloader.startDownload(compose.activity, model, server.url("/m.tar.bz2").toString(), "0".repeat(64), files = emptyList())
        compose.waitUntilIdling { progressTexts().any { it.contains("%") } }
        val first = progressTexts().first { it.contains("%") }
        // The same composition, never recreated: the text has to move on its own.
        compose.waitUntilIdling { progressTexts().firstOrNull { it.contains("%") }.let { it != null && it != first } }
        assertTrue(progressTexts().isNotEmpty())
    }
}
