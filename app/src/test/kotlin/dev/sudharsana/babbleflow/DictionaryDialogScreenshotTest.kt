package dev.sudharsana.babbleflow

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

/** Renders the two dictionary dialogs, light and dark, centred on the page colour, to ../artifacts/screenshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictionaryDialogScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shoot(dark: Boolean, name: String, content: @Composable () -> Unit) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val views = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 }
            val base = views.first()
            val bitmap = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            base.draw(canvas)
            views.filter { it !== base }.forEach { dialog ->
                canvas.save()
                canvas.drawColor(android.graphics.Color.argb(90, 0, 0, 0))
                canvas.translate((base.width - dialog.width) / 2f, (base.height - dialog.height) / 2f)
                dialog.draw(canvas)
                canvas.restore()
            }
            val out = File("../artifacts/screenshots").apply { mkdirs() }
            File(out, "$name-${if (dark) "dark" else "light"}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        assertTrue(File("../artifacts/screenshots/$name-${if (dark) "dark" else "light"}.png").length() > 5_000)
    }

    private fun add(dark: Boolean) = shoot(dark, "add-to-dictionary") { AddToDictionaryDialog("Kubernetes | koo ber net ees", {}, {}) }
    private fun editor(dark: Boolean) = shoot(dark, "dictionary-editor") {
        DictionaryEditorDialog(listOf("BabbleScribe | babble flow, bubble flow", "Sudharsana", "Kubernetes"), {}, {})
    }

    @Test fun addToDictionaryLight() = add(false)
    @Test fun addToDictionaryDark() = add(true)
    @Test fun dictionaryEditorLight() = editor(false)
    @Test fun dictionaryEditorDark() = editor(true)
}
