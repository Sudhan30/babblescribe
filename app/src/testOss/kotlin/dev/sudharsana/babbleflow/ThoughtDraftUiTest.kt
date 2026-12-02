package dev.sudharsana.babbleflow

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThoughtDraftUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val source="um email Ravi ask if we can move our meeting to 11 and ask what works for him"
    private val output="Subject: Moving our meeting\n\nHello Ravi,\n\nCould we move our meeting to 11? Please let me know if that works for you."
    @Before fun setup() {compose.activity.appPrefs().edit().clear().commit()}
    private fun capture(name:String) {compose.runOnIdle {
        val view=WindowInspector.getGlobalWindowViews().lastOrNull {it.isShown && it.width>0} ?: compose.activity.window.decorView
        val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888);view.draw(Canvas(bitmap))
        val directory=File("../artifacts/screenshots").apply {mkdirs()}
        File(directory,name).outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
    }}
    @Test fun emailPreviewCanOpenComposerAndApplyWithoutReplacingOriginalRecognition() {
        MockWebServer().use {server->
            server.start()
            val c=compose.activity
            val profile=ProviderProfile(name="My writing model",role="text",protocol="chat",baseUrl=server.url("/v1").toString(),model="fixture",allowHttp=true,allowNoKey=true)
            c.saveConnection(profile,"");c.activateText(profile,false)
            server.enqueue(MockResponse().setBody(JSONObject().put("choices",JSONArray().put(JSONObject().put("finish_reason","stop").put("message",JSONObject().put("content",output)))).toString()))
            var applied=source
            compose.setContent {var text by remember {mutableStateOf(source)};dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme {ScreenColumn {
                TextTools(c,text,{text=it;applied=it},privateSession=false,originalText=source)
            }}}
            compose.onNodeWithText("SHAPE YOUR THOUGHTS").assertIsDisplayed()
            capture("14-writing-controls.png")
            compose.onNodeWithText("Create email draft").performScrollTo().performClick()
            compose.waitUntilIdling {compose.onAllNodesWithText("Review your email").fetchSemanticsNodes().isNotEmpty()}
            compose.onNodeWithTag("draft-preview").assertTextContains(output)
            compose.runOnIdle {assertEquals(source,applied)}
            capture("15-email-preview.png")
            compose.onNodeWithText("Open in email app").performClick()
            val intent=shadowOf(c).nextStartedActivity
            assertEquals(Intent.ACTION_SENDTO,intent.action);assertEquals("mailto",intent.data!!.scheme)
            assertEquals("Moving our meeting",intent.getStringExtra(Intent.EXTRA_SUBJECT))
            assertTrue(intent.getStringExtra(Intent.EXTRA_TEXT)!!.startsWith("Hello Ravi"))
            compose.onNodeWithText("Use draft").performClick()
            compose.runOnIdle {assertEquals(output,applied)}
            compose.onNodeWithText("Revert last applied draft").performScrollTo().performClick()
            compose.runOnIdle {assertEquals(source,applied)}
            assertEquals(1,server.requestCount)
        }
    }
}
