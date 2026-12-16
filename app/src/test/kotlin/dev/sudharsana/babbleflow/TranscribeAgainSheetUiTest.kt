package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** ADR-006 V4: the sheet never sends before its last tap, and an outside connection's tap reads "Send to {Name}". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranscribeAgainSheetUiTest {
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val app get()=compose.activity
    private val record=VoiceRecording("rec-1",1_700_000_000_000,16000,frames=16000L*270,status="complete")
    private var ran:RouteOverride?=null
    private var dismissed=0

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val nas=ProviderProfile("nas","NAS","speech","transcription","https://nas.local/v1","whisper-large-v3",allowNoKey=true);app.saveConnection(nas)
        Connections.save(app,Connection("groq","Groq",ConnectionKind.OPENAI_COMPATIBLE,"https://api.groq.com/openai/v1",allowNoKey=true,preset="Groq"),"")
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3"))))
        ran=null;dismissed=0
    }
    private fun show() = compose.setContent {TranscribeAgainSheet(app,record,{dismissed++},{ran=it})}
    /** Send and the model confirm are armed after the double tap timeout (a double tap must not carry on to the next page's button). */
    private fun settle() { compose.mainClock.advanceTimeBy(400); compose.waitForIdle() }
    /** The sheet opens on Use current setup; picking a model starts on the other tab. */
    private fun chooseModel() { compose.onNodeWithText("Choose a model").performClick(); compose.waitForIdle() }
    private fun pickGroq() {
        chooseModel()
        compose.onNodeWithTag("rerun-speech").performScrollTo().performClick()
        compose.onAllNodesWithText("Groq",substring=true).onFirst().performScrollTo().performClick()
        settle()
        compose.onNodeWithText("Use this model").performClick()
        settle()
    }

    @Test fun `the add speech connection step comes back after Android closes the app`() {
        val restoration=androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        restoration.setContent {TranscribeAgainSheet(app,record,{dismissed++},{ran=it})}
        chooseModel()
        compose.onNodeWithTag("rerun-speech").performScrollTo().performClick()
        compose.onNodeWithText("Add speech connection").performScrollTo().performClick()
        compose.onNodeWithText("Add speech connection").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        compose.onNodeWithText("Add speech connection").assertExists()
        // Finish the add flow after the restore: the picked model must be the one that runs, not the saved flow (useCurrent is not saved).
        compose.onNodeWithText("Groq").performClick()
        compose.waitForIdle()
        settle()
        compose.onNodeWithText("Use this model").performClick()
        settle()
        compose.onNodeWithTag("rerun-speech").assertExists()
        compose.onNodeWithText("Send to Groq").assertExists().performClick()
        assertEquals("groq",ran!!.speech?.target)
    }
    @Test fun `a new sheet opens on the current setup, says what will run, and runs it after the arm delay`() {
        // Hold the composition clock so the arm delay cannot pass while the first assertions run.
        compose.mainClock.autoAdvance=false
        show()
        compose.onNodeWithTag("rerun-mode").assertExists()
        compose.onNodeWithText("Uses your saved speech settings for this run.").assertExists()
        compose.onNodeWithTag("rerun-speech").assertDoesNotExist()
        compose.onNodeWithTag("rerun-line").assertTextEquals(TranscribeAgainPlan.goesToServer(app))
        // The page can now send after one tap, so the arm delay is the only thing between a double tap on the note's button and this one.
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).assertIsNotEnabled()
        settle()
        compose.mainClock.autoAdvance=true
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).assertIsEnabled().performClick()
        assertNull(ran!!.speech); assertEquals(PolishChoice.AsNow, ran!!.polish); assertNull(ran!!.consentAt)
        assertEquals("the saved flow is not changed",listOf("nas"),SpeechFlows.load(app).steps.map {it.target})
    }
    @Test fun `Choose a model asks for a model and cannot accidentally run the saved setup`() {
        show()
        chooseModel()
        compose.onNodeWithTag("rerun-speech").assertExists()
        compose.onNodeWithTag("rerun-line").assertDoesNotExist()
        settle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).assertIsNotEnabled()
        assertNull(ran)
    }
    @Test fun `going back to the current setup after the model tab runs the saved flow again`() {
        show()
        chooseModel()
        compose.onNodeWithText("Use current setup").performClick()
        settle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).assertIsEnabled().performClick()
        assertNull(ran!!.speech)
    }
    @Test fun `a connection outside the flow shows the cloud line and the Send to button, and only that tap carries consent`() {
        show();pickGroq()
        val line=compose.onNodeWithTag("rerun-line").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") {it.text}
        assertTrue(line,line.startsWith("Sends 4 min 30 s of audio to Groq (api.groq.com). Their terms apply. May be charged."))
        assertTrue("the bundled price table has Groq, so an estimate follows: $line",line.contains("Estimate: about \$"))
        assertNull("nothing is sent before the tap",ran)
        settle()
        compose.onNodeWithText("Send to Groq").performClick()
        val override=ran!!
        assertEquals("groq",override.speech?.target);assertNotNull(override.consentAt);assertTrue(override.consentAt!!>0)
        assertEquals("the flow is not changed by the tap",listOf("nas"),SpeechFlows.load(app).steps.map {it.target})
    }
    @Test fun `a connection already in the flow needs no extra tap`() {
        SpeechFlows.save(app,SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3"),FlowStep("groq",addedAt=11,id="s-groq",model="whisper-large-v3"))))
        show();pickGroq()
        compose.onNodeWithText("Send to Groq").assertDoesNotExist()
        settle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).performClick()
        assertNull(ran!!.consentAt);assertEquals("groq",ran!!.speech?.target)
    }
    @Test fun `with Phone and my server only on the sheet refuses a cloud choice`() {
        SpeechFlows.save(app, SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3")))); assertTrue(SpeechFlows.setCloudAllowed(app, false))
        show();pickGroq()
        compose.onNodeWithText(RouteRefused.CLOUD_OFF).assertExists()
        compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction()).assertIsNotEnabled()
        assertNull(ran)
    }

    private fun install(archive: String) {
        val model = MODEL_CATALOG.first { it.archive == archive }
        val dir = ModelDownloader.modelDir(app, model).apply { mkdirs() }
        val prefix = if (archive.endsWith("-small")) "small" else "base"
        java.io.File(dir, "$prefix-tokens.txt").writeText("a 0")
        java.io.File(dir, "$prefix-encoder.int8.onnx").writeText("fixture")
        java.io.File(dir, "$prefix-decoder.int8.onnx").writeText("fixture")
    }

    @Test fun `every downloaded local model can be selected without changing the default`() {
        install("sherpa-onnx-whisper-base"); install("sherpa-onnx-whisper-small")
        app.appPrefs().edit().putString("model_name", "sherpa-onnx-whisper-base").commit()
        show(); chooseModel(); compose.onNodeWithTag("rerun-speech").performClick()
        compose.onNodeWithText("On this phone").performClick()
        compose.onNodeWithText(MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-small" }.name).performClick()
        settle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction()).performClick()
        assertEquals("sherpa-onnx-whisper-small", ran!!.speech!!.model)
        assertEquals(PHONE_TARGET, ran!!.speech!!.target)
        assertEquals("sherpa-onnx-whisper-base", app.appPrefs().getString("model_name", ""))
        assertEquals(listOf("nas"), SpeechFlows.load(app).steps.map { it.target })
    }

    @Test fun `a paired server also lets the user type a different model`() {
        Connections.pairServer(app, "GPU", "https://speech.example", "", false, "whisper", "auto", allowNoKey = true)
        show(); chooseModel(); compose.onNodeWithTag("rerun-speech").performClick()
        compose.onNodeWithText("GPU").performClick()
        compose.onNodeWithText("Model ID").performTextClearance()
        compose.onNodeWithText("Model ID").performTextInput("my-other-server-model")
        settle()
        compose.onNodeWithText("Use this model").performClick()
        settle()
        compose.onAllNodesWithText("Send to GPU").filterToOne(hasClickAction()).performClick()
        assertEquals(PAIRED_SERVER_ID, ran!!.speech!!.target)
        assertEquals("my-other-server-model", ran!!.speech!!.model)
    }

    @Test fun `a speech API can be added here without being added to the flow`() {
        show(); chooseModel(); compose.onNodeWithTag("rerun-speech").performClick()
        compose.onNodeWithText("Add speech connection").performClick()
        compose.onNodeWithText("New connection…").performClick()
        compose.onNodeWithText("Custom OpenAI compatible").performClick()
        compose.onNodeWithText("Name").performTextClearance(); compose.onNodeWithText("Name").performTextInput("Another API")
        compose.onNodeWithText("Base URL").performTextInput("https://speech.example/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextClearance(); compose.onNodeWithText("Model ID").performTextInput("any-supported-model-id")
        settle()
        compose.onNodeWithText("Use this model").performClick()
        settle()
        compose.onNodeWithText("Send to Another API").performClick()
        assertEquals("any-supported-model-id", ran!!.speech!!.model)
        assertTrue(Connections.get(app, ran!!.speech!!.target) != null)
        assertEquals(listOf("nas"), SpeechFlows.load(app).steps.map { it.target })
    }

    @Config(qualifiers = "w320dp-h360dp-xhdpi")
    @Test fun `model choices and the last consent button remain reachable at large text size`() {
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, 2f),
            ) {
                dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) {
                    TranscribeAgainSheet(app, record, {}, { ran = it })
                }
            }
        }
        compose.onNodeWithText("Use current setup").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("Choose a model").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("rerun-speech").performScrollTo().performClick()
        compose.onAllNodesWithText("Groq", substring = true).onFirst().performScrollTo().performClick()
        settle()
        compose.onNodeWithText("Use this model").assertIsDisplayed().performClick()
        val confirm = compose.onNodeWithText("Send to Groq")
        if (!confirm.isDisplayed()) confirm.performScrollTo()
        confirm.assertIsDisplayed().assertIsEnabled()
        val bounds = confirm.getUnclippedBoundsInRoot()
        assertTrue(bounds.top >= androidx.compose.ui.unit.Dp(0f) && bounds.bottom <= androidx.compose.ui.unit.Dp(360f))
        compose.runOnIdle {
            val view = android.view.inspector.WindowInspector.getGlobalWindowViews().last { it.isShown && it.width > 0 }
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val file = java.io.File("../artifacts/screenshots/transcribe-again/model-choice-large-text.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        settle(); confirm.performClick()
        assertEquals("groq", ran!!.speech!!.target)
    }


    // ---- the sheet's only send action is the main page's "Send to {Name}" button: no way of closing it, or of moving between pages, sends ----

    private fun back() {
        val root=compose.onNodeWithTag("transcribe-again-sheet").fetchSemanticsNode().root as android.view.View
        compose.runOnUiThread {root.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed()}
        compose.waitForIdle()
    }
    private fun scrim() {
        compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitForIdle()
    }
    private fun swipe() {
        compose.onNodeWithTag("transcribe-again-sheet").performTouchInput {swipeDown()}
        compose.waitUntilIdling {dismissed>0}
    }

    private fun dismissWith(how: String) {
        show();pickGroq()
        compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction()).assertIsEnabled()
        when(how) {"back"->back();"scrim"->scrim();else->swipe()}
        assertEquals("$how reaches onDismiss once",1,dismissed)
        assertNull("$how must not send",ran)
    }
    @Test fun `Back with a cloud choice ready only closes the sheet and never sends`() = dismissWith("back")
    @Test fun `a scrim tap with a cloud choice ready only closes the sheet and never sends`() = dismissWith("scrim")
    @Test fun `a swipe down with a cloud choice ready only closes the sheet and never sends`() = dismissWith("swipe")

    @Test fun `Back on a page goes up one page without closing or sending`() {
        show()
        chooseModel()
        compose.onNodeWithTag("rerun-speech").performClick()
        compose.onAllNodesWithText("Groq",substring=true).onFirst().performClick()
        compose.onNodeWithText("Use this model").assertExists()
        back();compose.onNodeWithText("Use this model").assertDoesNotExist()
        compose.onAllNodesWithText("Groq",substring=true).onFirst().assertExists()   // the connection list
        back();compose.onNodeWithTag("rerun-speech").assertExists()                  // the main page
        assertEquals("page Back never closes the sheet",0,dismissed)
        back();assertEquals(1,dismissed)
        assertNull(ran)
    }

    @Test fun `Use this model returns to the main page and sends nothing`() {
        show();pickGroq()
        compose.onNodeWithTag("rerun-speech").assertExists()
        assertNull(ran);assertEquals(0,dismissed)
    }

    private fun sendReachable() {
        show();pickGroq()
        settle()
        compose.onNodeWithText("Send to Groq").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals("groq",ran!!.speech?.target);assertNotNull(ran!!.consentAt)
    }
    @Config(qualifiers="w360dp-h640dp-xhdpi",fontScale=1.15f)
    @Test fun `Send to is reachable at font scale 1_15`() = sendReachable()
    @Config(qualifiers="w640dp-h320dp-xhdpi")
    @Test fun `Send to is reachable in a 640 by 320 window`() = sendReachable()
    @Config(qualifiers="w640dp-h320dp-xhdpi",fontScale=1.15f)
    @Test fun `Send to is reachable in a 640 by 320 window at font scale 1_15`() = sendReachable()

    // ---- security review fixes ----

    @Test fun `a double tap on Use this model cannot also tap Send to`() {
        show()
        chooseModel()
        compose.onNodeWithTag("rerun-speech").performClick()
        compose.onAllNodesWithText("Groq",substring=true).onFirst().performClick()
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(400)   // the model page has been up longer than the double tap timeout
        compose.waitForIdle()
        val tap = androidx.compose.ui.semantics.SemanticsActions.OnClick
        compose.onNodeWithText("Use this model").assertIsEnabled()
        compose.mainClock.autoAdvance=false
        compose.onNodeWithText("Use this model").performSemanticsAction(tap)
        // A few frames until the main page is up: far less than the double tap timeout.
        var frames=0
        while(compose.onAllNodesWithText("Send to Groq").fetchSemanticsNodes().isEmpty() && frames<10) {compose.mainClock.advanceTimeByFrame();frames++}
        assertTrue("the main page came up after $frames frames",frames<=6)
        // The main page is up and Send to Groq already has its place, but the second tap of a double tap must not reach it.
        val send = compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction())
        send.assertIsNotEnabled()
        runCatching { send.performSemanticsAction(tap) }
        compose.mainClock.advanceTimeBy(48)
        assertNull("a tap right after the page change must not send",ran)
        compose.mainClock.advanceTimeBy(400)
        send.assertIsEnabled().performSemanticsAction(tap)
        compose.mainClock.advanceTimeBy(48)
        assertEquals("groq",ran!!.speech?.target)
    }

    @Test fun `coming back from adding a speech API shows its Send label and sends nothing`() {
        show(); chooseModel(); compose.onNodeWithTag("rerun-speech").performClick()
        compose.onNodeWithText("Add speech connection").performClick()
        compose.onNodeWithText("New connection…").performClick()
        compose.onNodeWithText("Custom OpenAI compatible").performClick()
        compose.onNodeWithText("Name").performTextClearance(); compose.onNodeWithText("Name").performTextInput("Another API")
        compose.onNodeWithText("Base URL").performTextInput("https://speech.example/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.onNodeWithText("Model ID").performTextClearance(); compose.onNodeWithText("Model ID").performTextInput("any-supported-model-id")
        settle(); compose.onNodeWithText("Use this model").performClick(); settle()
        compose.onAllNodesWithText("Send to Another API").filterToOne(hasClickAction()).assertExists()
        compose.onNodeWithTag("rerun-line").assertExists()   // the cloud line is on screen with the button
        assertNull("returning from the editor sends nothing",ran); assertEquals(0,dismissed)
    }

    @Test fun `with Phone and my server only on every page shows the refusal and Send stays disabled`() {
        SpeechFlows.save(app, SpeechFlow(2,listOf(FlowStep("nas",addedAt=10,id="s-nas",model="whisper-large-v3")))); assertTrue(SpeechFlows.setCloudAllowed(app, false))
        show()
        chooseModel()
        compose.onNodeWithTag("rerun-speech").performClick()
        compose.onAllNodesWithText("Groq · off while Phone and my server only is on").assertCountEquals(1)
        compose.onNodeWithText("Groq · off while Phone and my server only is on").performClick()
        settle(); compose.onNodeWithText("Use this model").performClick(); settle()
        compose.onNodeWithText(RouteRefused.CLOUD_OFF).assertExists()
        compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction()).assertIsNotEnabled()
        compose.onNodeWithTag("rerun-polish").performClick()
        compose.onNodeWithText("Off").performClick()   // a page change and back to main
        compose.onNodeWithText(RouteRefused.CLOUD_OFF).assertExists()
        compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction()).performClick()
        assertNull(ran)
        compose.onAllNodesWithText("Send to Groq").filterToOne(hasClickAction()).assertIsNotEnabled()
    }
}
