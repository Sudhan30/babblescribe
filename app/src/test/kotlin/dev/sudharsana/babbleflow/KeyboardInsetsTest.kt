package dev.sudharsana.babbleflow

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The screen must not shake when the keyboard opens. The keyboard is handled by ONE source, the window
 * insets, applied once. Heights derived from view listeners, or insets applied twice, make the window jump.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeyboardInsetsTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val app get() = compose.activity
    private val density get() = app.resources.displayMetrics.density
    private val voiceField = VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previousVoice: Any? = null
    @After fun restore() { voiceField.set(null, previousVoice) }

    private fun insets(root: View, navigationDp: Int, keyboardDp: Int) = compose.runOnIdle {
        val builder = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (navigationDp * density).toInt()))
            .setVisible(WindowInsetsCompat.Type.navigationBars(), true)
        if (keyboardDp > 0) builder.setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (keyboardDp * density).toInt()))
            .setVisible(WindowInsetsCompat.Type.ime(), true)
        ViewCompat.dispatchApplyWindowInsets(root, builder.build())
    }.also { compose.waitForIdle() }

    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun scroller() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        .fetchSemanticsNodes().maxByOrNull { it.boundsInRoot.height }!!.boundsInRoot

    @Test fun `the connection editor is padded by the keyboard once and its top bar stays put`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                ConnectionEditor(app, null, offeredPresets.first(), { _, _ -> }, {})
            }
        }
        compose.waitForIdle()
        val root = compose.onNode(isDialog()).fetchSemanticsNode().root as View
        insets(root, 24, 0)
        val bar = compose.onNodeWithContentDescription("Back to connections").fetchSemanticsNode().boundsInRoot
        val before = scroller()
        assertEquals("with only the navigation bar, content ends above it", root.height - 24 * density, before.bottom, 1f)
        insets(root, 24, 280)
        // The navigation bar sits inside the keyboard area. Padding by both would leave a 24 dp gap.
        assertEquals("content must end exactly at the keyboard", root.height - 280 * density, scroller().bottom, 1f)
        assertEquals("the top bar must not move when the keyboard opens", bar, compose.onNodeWithContentDescription("Back to connections").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun `a dialog stays inside the window above the keyboard and outside taps still dismiss it`() {
        var dismissed = 0
        compose.setContent {
            BabbleFlowTheme(false) {
                AdaptiveAlertDialog(
                    onDismissRequest = { dismissed++ }, title = { Text("Name this thing") },
                    text = { Text("Body text", Modifier.testTag("body")) },
                    confirmButton = { TextButton({}) { Text("Save", Modifier.testTag("save")) } },
                )
            }
        }
        compose.waitForIdle()
        val root = compose.onNode(isDialog()).fetchSemanticsNode().root as View
        insets(root, 24, 0)
        val top = bounds("save").top
        insets(root, 24, 300)
        assertTrue("the action must stay above the keyboard", bounds("save").bottom <= root.height - 300 * density)
        compose.onNodeWithTag("save", useUnmergedTree = true).assertIsDisplayed()
        insets(root, 24, 0)
        assertEquals("closing the keyboard returns the dialog to the same place", top, bounds("save").top, 1f)
        compose.onNodeWithTag("body", useUnmergedTree = true).performTouchInput { click() }
        assertEquals("a tap inside the card must not dismiss", 0, dismissed)
        compose.onNode(isDialog()).performTouchInput { click(Offset(2f, 2f)) }
        assertEquals("a tap outside the card dismisses", 1, dismissed)
    }

    @Test fun `the main screen is not padded by the bottom bar again when the keyboard opens`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesHistoryCipher { key }
        app.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "kb-${UUID.randomUUID()}.db"), cipher))
        previousVoice = voiceField.get(null)
        voiceField.set(null, VoiceRecordingStore(File(app.cacheDir, "kb-${UUID.randomUUID()}"), cipher))
        compose.setContent { BabbleFlowApp(app, Routes.SETTINGS, history) }
        compose.waitForIdle()
        val root = app.window.decorView
        insets(root, 24, 0)
        insets(root, 24, 300)
        assertEquals("page content must end at the keyboard, not above it by the bottom bar height",
            root.height - 300 * density, scroller().bottom, 1f)
    }
}
