package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
class AppUiTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    @Before fun reset() {
        compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        File(compose.activity.filesDir,"models").deleteRecursively()
    }
    private fun capture(name:String) {
        compose.runOnIdle {
            val view=WindowInspector.getGlobalWindowViews().lastOrNull {it.isShown && it.width>0} ?: compose.activity.window.decorView
            val bitmap=Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val out=File("../artifacts/screenshots").apply {mkdirs()}
            File(out,"$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
            bitmap.recycle()
        }
    }
    @Test fun homeNavigatesToModelFiltersWithoutStartingDownloads() {
        compose.setContent {BabbleFlowApp(compose.activity)}
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
        capture("01-home")
        compose.onAllNodesWithText("Settings",useUnmergedTree=true).onLast().performClick()
        compose.onNodeWithText("Speech").performClick()
        compose.onNodeWithText("Models on this phone").performScrollTo().performClick()
        compose.onNodeWithText("Models that live on your phone: speech, speaker labels and polishing. No account, API key or server needed.").assertIsDisplayed()
        capture("02-models")
        compose.onNodeWithText("Fits my languages",useUnmergedTree=true).performClick()
        compose.onNodeWithText("Whisper Base (multilingual)").assertIsDisplayed()
        compose.onNodeWithText("Parakeet 110M").assertDoesNotExist()
        compose.onNodeWithText("Downloaded",useUnmergedTree=true).performClick()
        compose.onNodeWithText("No models match").assertIsDisplayed()
        assertTrue(MODEL_CATALOG.none {ModelDownloader.isBusy(it)})
    }
    @Test fun setupExplainsRestrictedSettingsAndOpensThisAppsInfo() {
        compose.setContent {BabbleFlowApp(compose.activity,"setup")}
        compose.onNodeWithText("Having trouble?").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open BabbleScribe App info").assertDoesNotExist()
        capture("03-setup")
        compose.onNodeWithText("Having trouble?").performClick()
        compose.onNodeWithText("Open BabbleScribe App info").performScrollTo().performClick()
        val intent=shadowOf(compose.activity).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,intent.action)
        assertEquals("package:${compose.activity.packageName}",intent.data.toString())
        compose.onNodeWithText("Open Accessibility settings").performScrollTo().performClick()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        compose.onNodeWithText("Agree and open settings").performClick()
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,shadowOf(compose.activity).nextStartedActivity.action)
    }
    @Test fun downloadedModelCanBeSelectedAndDeletedWithoutRemoteFallback() {
        val model=MODEL_CATALOG.first {it.archive=="sherpa-onnx-whisper-base"}
        ModelDownloader.modelDir(compose.activity,model).apply {mkdirs()
            File(this,"base-tokens.txt").writeText("a 0");File(this,"base-encoder.int8.onnx").writeText("encoder");File(this,"base-decoder.int8.onnx").writeText("decoder")
        }
        val prefs=compose.activity.appPrefs()
        prefs.edit().putBoolean("use_local",false).commit()
        compose.setContent {BabbleFlowApp(compose.activity,"speech")}
        compose.onNodeWithText("Models on this phone").performScrollTo().performClick()
        compose.onNodeWithText("Use").performScrollTo().performClick()
        compose.runOnIdle {assertTrue(prefs.getBoolean("use_local",false));assertEquals(model.archive,prefs.getString("model_name",""))}
        compose.onNodeWithContentDescription("Delete ${model.name}").performScrollTo().performClick()
        compose.onNodeWithText("Delete model").performClick()
        compose.runOnIdle {
            assertFalse(ModelDownloader.isInstalled(compose.activity,model))
            assertEquals("",prefs.getString("model_name",""));assertTrue(prefs.getBoolean("use_local",false))
        }
    }
    @Test fun deletingTheActiveSpeechModelMovesToAnotherInstalledOne() {
        val base=MODEL_CATALOG.first {it.archive=="sherpa-onnx-whisper-base"}
        val small=MODEL_CATALOG.first {it.archive=="sherpa-onnx-whisper-small"}
        fun install(model:Model,prefix:String) {ModelDownloader.modelDir(compose.activity,model).apply {mkdirs()
            File(this,"$prefix-tokens.txt").writeText("a 0");File(this,"$prefix-encoder.int8.onnx").writeText("encoder");File(this,"$prefix-decoder.int8.onnx").writeText("decoder")}}
        install(base,"base");install(small,"small")
        val prefs=compose.activity.appPrefs()
        prefs.edit().putBoolean("use_local",true).putString("model_name",base.archive).commit()
        // The phone step is switched off on purpose behind a cloud step: deleting a model must not turn it back on.
        compose.activity.saveConnection(ProviderProfile("alpha","Alpha","speech","transcription","https://alpha.example.com/v1","m",allowNoKey=true),"")
        SpeechFlows.save(compose.activity,SpeechFlow(steps=listOf(FlowStep("alpha",addedAt=1,model="m"),FlowStep(PHONE_TARGET,enabled=false,addedAt=0))))
        val flowBefore=SpeechFlows.load(compose.activity).steps
        compose.setContent {BabbleFlowApp(compose.activity,"speech")}
        compose.onNodeWithText("Models on this phone").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Delete ${base.name}").performScrollTo().performClick()
        compose.onNodeWithText("Delete model").performClick()
        compose.runOnIdle {
            assertFalse(ModelDownloader.isInstalled(compose.activity,base))
            assertEquals(small.archive,prefs.getString("model_name",""))
            assertEquals("the flow is left alone",flowBefore,SpeechFlows.load(compose.activity).steps)
            assertFalse("the phone step stays off",SpeechFlows.load(compose.activity).steps.single {it.isPhone}.enabled)
        }
    }
    @Test fun providerRoutingIsPrivateAndStartsWithTextCleanupOff() {
        compose.setContent {BabbleFlowApp(compose.activity,"providers")}
        compose.onNodeWithText("YOUR CONNECTIONS").assertIsDisplayed()
        capture("04-providers")
        compose.runOnIdle {
            assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE==0)
            assertEquals(listOf(PHONE_TARGET),SpeechFlows.load(compose.activity).steps.map {it.target})
            assertFalse(PolishFlows.load(compose.activity).enabled)
            assertTrue(Connections.all(compose.activity).isEmpty())
        }
    }
    @Test fun keylessCustomConnectionRequiresExplicitOptInAndChoicesSaveAtOnce() {
        compose.setContent {BabbleFlowApp(compose.activity,"providers")}
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("Custom OpenAI compatible").performScrollTo().performClick()
        compose.onNodeWithText("Base URL").performTextInput("https://models.example/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1,Connections.all(compose.activity).size)
            assertNull(WritingChoices.load(compose.activity))
            assertFalse(compose.activity.appPrefs().getBoolean("use_post_processing",false))
        }
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Advanced").performClick()
        compose.onNodeWithText("Polishing flow").performScrollTo().performClick()
        compose.onNodeWithText("Add a step").performClick()
        compose.onAllNodesWithText("Custom OpenAI compatible").onLast().performClick()
        compose.onNodeWithText("Model ID").performTextInput("local-model")
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Add to flow").performClick()
        compose.onNodeWithContentDescription("Back to advanced").performClick()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Polishing").performClick()
        compose.onNodeWithText("Polish my dictation").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("Advanced").performClick()
        compose.onNodeWithText("Writing").performScrollTo().performClick()
        compose.onNodeWithText("Writing connection").performScrollTo().performClick()
        compose.onNodeWithText("Custom OpenAI compatible · models.example").performClick()
        compose.onNodeWithText("Model ID").performTextInput("writer-model")
        compose.onNodeWithText("Use this model").performClick()
        compose.runOnIdle {
            val connection=Connections.all(compose.activity).single()
            assertEquals(WritingChoice(1,connection.id,"writer-model"),WritingChoices.load(compose.activity))
            assertEquals("writer-model",WritingChoices.profile(compose.activity)?.model)
            assertEquals(listOf(connection.id to "local-model"),PolishFlows.load(compose.activity).steps.map {it.target to it.model})
            assertTrue(compose.activity.appPrefs().getBoolean("use_post_processing",false))
        }
    }
    @Test fun pairingScreenKeepsPrivateFieldsSecureAndSettingsSupportDarkMode() {
        compose.setContent {BabbleFlowApp(compose.activity,"server")}
        compose.onNodeWithText("Paste setup code").assertIsDisplayed()
        capture("05-pairing")
        compose.runOnIdle {assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE==0)}
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onAllNodesWithText("Settings",useUnmergedTree=true).onLast().performClick()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Dark").performScrollTo().performClick()
        compose.onNodeWithText("Dark").assertIsSelected()
        capture("06-settings-dark")
        compose.onNodeWithText("Home",useUnmergedTree=true).performClick()
        capture("07-home-dark")
        compose.runOnIdle {assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE==0)}
    }
}
