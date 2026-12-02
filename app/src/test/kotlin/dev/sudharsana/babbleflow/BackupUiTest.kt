package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    @Before fun reset() {compose.activity.appPrefs().edit().clear().commit()}
    @Test fun settingsShowsBackupWithoutAnyGoogleAccountSection() {
        compose.setContent {BabbleFlowApp(compose.activity,"more")}
        compose.onNodeWithText("Backup & restore").performScrollTo().performClick()
        compose.onNodeWithText("Take your words with you.").assertIsDisplayed()
        compose.onNodeWithText("Create encrypted backup").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE==0)
            val view=compose.activity.window.decorView
            val bmp=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888);view.draw(Canvas(bmp))
            val dir=File("../artifacts/screenshots").apply {mkdirs()}
            File(dir,"13-backup.png").outputStream().use {bmp.compress(Bitmap.CompressFormat.PNG,100,it)};bmp.recycle()
        }
        compose.onNodeWithText("Create encrypted backup").performScrollTo().performClick()
        compose.onNodeWithText("Save your recovery key").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Save your recovery key").assertDoesNotExist()
    }
}
