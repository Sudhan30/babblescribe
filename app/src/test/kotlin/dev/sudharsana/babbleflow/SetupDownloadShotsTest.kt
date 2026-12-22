package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Pictures of the setup states while the speech model downloads, light and dark, under artifacts/screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupDownloadShotsTest {
    @get:Rule val armDevice = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var dark by mutableStateOf(false)
    private var screen by mutableStateOf<@Composable () -> Unit>({})

    private fun capture(name: String) {
        compose.waitForIdle()
        val file = File("../artifacts/screenshots", "$name.png")
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.length() > 5_000)
    }

    @Test fun rendersTheSetupDownloadStates() {
        val model = MODEL_CATALOG.first()
        val running = ModelPhase.Downloading(0.42f)
        val failed = ModelPhase.Failed(DownloadFailure.NETWORK, "x")
        val line: @Composable () -> Unit = { SetupDownloadStatus(running, {}, {}) }
        val shots: List<Pair<String, @Composable () -> Unit>> = listOf(
            "model-downloading" to { ModelStepContent(model, running, MODEL_CATALOG, model, {}, {}, {}, {}, {}, {}) },
            "mic-with-line" to { CompositionLocalProvider(LocalSetupDownload provides line) { MicStepContent(MicStep.ASK, {}, {}, {}, {}, {}) } },
            "practice-waiting" to { PracticeStepContent(StudioState(), true, false, "", {}, {}, {}, {}, {}, {}, download = running) },
            "practice-failed" to { PracticeStepContent(StudioState(), true, false, "", {}, {}, {}, {}, {}, {}, download = failed) },
            "other-apps" to { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}) },
            "home-downloading" to { HomeContent(HomeUiState(step = HomeStep.MODEL_DOWNLOADING)) },
            "home-stopped" to { HomeContent(HomeUiState(step = HomeStep.MODEL_STOPPED)) },
        )
        compose.setContent { BabbleFlowTheme(dark) { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { screen() } } }
        for ((name, content) in shots) for ((suffix, isDark) in listOf("light" to false, "dark" to true)) {
            compose.runOnIdle { dark = isDark; screen = content }
            capture("setup-no-wait-$name-$suffix")
        }
    }
}
