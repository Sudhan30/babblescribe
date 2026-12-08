package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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

/** Renders the voice keyboard panel in each state, light and dark, to ../artifacts/screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceKeyboardScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val send = EnterAction(EnterAction.Kind.EDITOR_ACTION, android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
    private val states = linkedMapOf(
        "idle" to PanelUi(enter = send),
        "recording" to PanelUi(PanelMode.LISTENING, StatusId.HINT_TAP, mic = MicAction.STOP, timer = "0:42", level = .6f, showDiscard = true, enter = send),
        "transcribing" to PanelUi(PanelMode.WORKING, StatusId.TRANSCRIBING_PROGRESS, index = 3, total = 12, mic = MicAction.DISABLED, spinner = true, enter = send),
        "inserted" to PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, enter = send),
        "undo" to PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, undo = true, enter = send),
        "error" to PanelUi(PanelMode.RESULT, StatusId.LITERAL, literal = "Could not reach your speech connection", icon = PillKind.ERROR, openApp = "studio", enter = send),
        "error-kept" to PanelUi(PanelMode.RESULT, StatusId.LITERAL, literal = "Could not reach your speech connection", icon = PillKind.ERROR, openApp = "studio", audioKept = true, enter = send),
        "private" to PanelUi(privateBadge = true, enter = send),
        "password" to PanelUi(PanelMode.BLOCKED, StatusId.PASSWORD, mic = MicAction.DISABLED, enter = EnterAction(EnterAction.Kind.KEY_EVENT)),
    )

    private var current by mutableStateOf<Pair<Boolean, PanelUi>?>(null)
    private var mounted = false

    private fun shoot(name: String, dark: Boolean, ui: PanelUi) {
        // setContent may run once per test, so later shots swap the state instead.
        current = dark to ui
        if (!mounted) {
            mounted = true
            compose.setContent {
                val (isDark, panel) = current ?: return@setContent
                BabbleFlowTheme(isDark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.BottomCenter) {
                        VoiceKeyboardPanel(panel, PanelActions(), SpeechPreview("en", true))
                    }
                }
            }
        }
        compose.waitForIdle()
        val file = File("../artifacts/screenshots/keyboard-$name-${if (dark) "dark" else "light"}.png")
        compose.runOnIdle {
            val view: View = compose.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            file.parentFile?.mkdirs()
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(file.path, file.length() > 5_000)
    }

    @Test fun light() { states.forEach { (name, ui) -> shoot(name, false, ui) } }
    @Test fun dark() { states.forEach { (name, ui) -> shoot(name, true, ui) } }
}
