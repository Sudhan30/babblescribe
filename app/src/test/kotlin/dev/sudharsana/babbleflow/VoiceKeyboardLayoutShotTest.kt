package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Layout regressions of the voice keyboard: landscape and 1.3 font scale keep the mic, status and keys reachable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceKeyboardLayoutShotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val listening = PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true)

    private fun show(dark: Boolean, ui: PanelUi) = compose.setContent {
        BabbleFlowTheme(dark) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.BottomCenter) {
                VoiceKeyboardPanel(ui, PanelActions(), SpeechPreview("en", true))
            }
        }
    }

    private fun shoot(name: String) {
        val file = File("../artifacts/screenshots/keyboard-$name.png")
        compose.runOnIdle {
            val view = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.path, file.length() > 5_000)
    }

    private fun reachable() {
        compose.onNodeWithTag("voice-keyboard").assertIsDisplayed()
        for (tag in listOf("vk-mic", "vk-status")) compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
    }

    @Config(qualifiers = "w892dp-h412dp-land-xhdpi")
    @Test fun landscape() { show(false, listening); compose.waitForIdle(); reachable(); shoot("landscape-light") }

    @Config(qualifiers = "w892dp-h412dp-land-xhdpi")
    @Test fun landscapeDark() { show(true, listening); compose.waitForIdle(); reachable(); shoot("landscape-dark") }

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test fun largeFontScale() {
        RuntimeEnvironment.setFontScale(1.3f)
        show(false, listening); compose.waitForIdle(); reachable(); shoot("font13-light")
    }

    @Config(qualifiers = "w360dp-h640dp-xhdpi")
    @Test fun largeFontScaleDark() {
        RuntimeEnvironment.setFontScale(1.3f)
        show(true, listening); compose.waitForIdle(); reachable(); shoot("font13-dark")
    }
}
