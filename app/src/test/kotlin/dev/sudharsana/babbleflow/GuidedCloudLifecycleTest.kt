package dev.sudharsana.babbleflow

import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ThreadPoolExecutor

/**
 * The guided cloud path at each of its three stages (service list, key form, confirm), for the rules of ADR-0016 section 3 and
 * simple-by-default.md that `GuidedCloudPathTest` leaves to one stage or none:
 *
 * * Back, at every stage, writes nothing (no connection, no flow step, no setup choice, the key slot as it was) and ends the browser panel session.
 *   Back closes the whole path: the app has no "one stage back" on this path (see the note on [backClosesThePathAtEveryStage]).
 * * A rebuilt activity keeps the stage and the service, and the key never reaches saved state.
 * * The browser panel session ends on leaving, on confirming and on Back.
 * * The path asks for no model list, and makes no request at all, until something is confirmed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedCloudLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()
    private val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
    private val oldChecks = GuidedKeyChecks.run

    /** The three stages, each with a line only that stage shows, so a test can tell where the path is. */
    private enum class Stage { LIST, KEY_FORM, CONFIRM }

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        BrowserPanel.resetForTest()
        BrowserPanel.findBrowser = { "com.example.browser" }
        // A real expiry job would keep running on a WorkManager thread after the test.
        BrowserPanel.scheduleExpiry = {}
        BrowserPanel.cancelExpiry = {}
        PhoneOnly.set(c, false)
    }

    @After fun teardown() {
        GuidedKeyChecks.run = oldChecks
        BrowserPanel.endSession(c)
        BrowserPanel.resetForTest()
        PhoneOnly.set(c, false)
        FakeAndroidKeyStore.remove()
    }

    private fun show(onClose: () -> Unit = {}, onConfirmed: () -> Unit = {}, selectedCloudId: String? = null) {
        compose.setContent {
            BabbleFlowTheme(false) { GuidedCloudPath(c, prefs, selectedCloudId, inFirstRun = false, onConfirmed = onConfirmed, onClose = onClose) }
        }
    }

    /** A saved Groq service with a key, marked as the service in use, so the path has a stored key to leave alone. */
    private fun saveMarkedGroq() {
        Connections.save(c, Connection("g1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq"), "gsk_old")
        SpeechFlows.useFirst(c, "g1", model = "whisper-large-v3", language = "auto")
    }

    /** Takes the path to [stage] on a new OpenAI service (not saved), typing [key] in the form. */
    private fun goTo(stage: Stage, key: String = "sk-typed-1") {
        if (stage == Stage.LIST) return
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput(key)
        if (stage == Stage.KEY_FORM) return
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
    }

    private fun anchor(stage: Stage) = when (stage) {
        Stage.LIST -> c.getString(R.string.settings_speech_choice_cloud)
        Stage.KEY_FORM -> "API key"
        Stage.CONFIRM -> "Use for dictation"
    }

    /** The system Back, or the swipe back gesture, which reaches the window through the same dispatcher. Sent to the window that shows [stage]. */
    private fun systemBack(stage: Stage) {
        val root = compose.onNodeWithText(anchor(stage)).fetchSemanticsNode().root as View
        compose.runOnUiThread { root.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun openBrowserSession() = compose.runOnUiThread { BrowserPanel.beginSession(c, groq, "editor-1", "com.example.browser") }

    /** Everything stored: every preference (connections, flows, the setup choice, the legacy mirror) and the key of the saved service. */
    private fun stored(): Pair<Map<String, Any?>, String> = prefs.all.toMap() to SecureKeyStorage.profileApiKey(c, "g1")

    /**
     * Back closes the whole path from every stage, as "Not now" does: the app has no "one stage back" on this path. ADR-0016 section 3 says "Not now, Back
     * and a swipe write nothing", and `GuidedSpeech.kt` closes the path from every stage (`endAndClose`). These tests pin what the app does.
     */
    private fun backWritesNothing(stage: Stage) {
        saveMarkedGroq()
        val before = stored()
        var closed = 0
        show(onClose = { closed++ }, selectedCloudId = "g1")
        goTo(stage)
        systemBack(stage)
        assertEquals("Back closes the path", 1, closed)
        assertEquals("nothing was stored", before, stored())
        assertEquals("gsk_old", SecureKeyStorage.profileApiKey(c, "g1"))
        assertEquals("no second connection", listOf("g1"), Connections.all(c).map { it.id })
        assertEquals("the flow still starts on the saved service", "g1", SpeechFlows.load(c).steps.first().target)
    }

    @Test fun `Back at the service list writes nothing and leaves the stored key as it was`() = backWritesNothing(Stage.LIST)
    @Test fun `Back at the key form writes nothing and leaves the stored key as it was`() = backWritesNothing(Stage.KEY_FORM)
    @Test fun `Back at the confirm writes nothing and leaves the stored key as it was`() = backWritesNothing(Stage.CONFIRM)

    private fun backEndsSession(stage: Stage) {
        show()
        goTo(stage)
        openBrowserSession()
        assertNotNull("the session is open before Back", BrowserPanel.session)
        systemBack(stage)
        assertNull("Back ends the session", BrowserPanel.session)
    }

    @Test fun `Back at the service list ends the browser panel session`() = backEndsSession(Stage.LIST)
    @Test fun `Back at the key form ends the browser panel session`() = backEndsSession(Stage.KEY_FORM)
    @Test fun `Back at the confirm ends the browser panel session`() = backEndsSession(Stage.CONFIRM)

    @Test fun `Not now at the confirm ends the browser panel session`() {
        show()
        goTo(Stage.CONFIRM)
        openBrowserSession()
        compose.onNodeWithText("Not now").performClick()
        assertNull(BrowserPanel.session)
    }

    @Test fun `confirming ends the browser panel session`() {
        var confirmed = false
        show(onConfirmed = { confirmed = true })
        goTo(Stage.CONFIRM)
        openBrowserSession()
        compose.onNodeWithText("Use for dictation").performClick()
        assertTrue(confirmed)
        assertNull(BrowserPanel.session)
    }

    @Test fun `leaving the path for another screen ends the browser panel session`() {
        val open = mutableStateOf(true)
        compose.setContent {
            BabbleFlowTheme(false) {
                if (open.value) GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
            }
        }
        goTo(Stage.KEY_FORM)
        openBrowserSession()
        compose.runOnIdle { open.value = false }
        compose.waitForIdle()
        assertNull(BrowserPanel.session)
    }

    /** Every value the path asked Compose to save, as one text. A key in any of them shows up in it. */
    private fun savedState(registry: SaveableStateRegistry): String = registry.performSave().entries.joinToString("\n") { (key, values) -> "$key=$values" }

    @Test fun `saved state holds the stage and the service and never the key`() {
        val registry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
        compose.setContent {
            BabbleFlowTheme(false) {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {})
                }
            }
        }
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("sk-secret-form")
        val atForm = savedState(registry)
        assertTrue("positive control: the stage is saved", atForm.contains("KEY_FORM"))
        assertTrue("positive control: the service is saved", atForm.contains("OpenAI"))
        assertFalse("the key typed in the form is not saved", atForm.contains("sk-secret-form"))
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
        val atConfirm = savedState(registry)
        assertTrue("positive control: the confirm stage is saved", atConfirm.contains("CONFIRM"))
        assertFalse("the key held for the confirm is not saved", atConfirm.contains("sk-secret-form"))
    }

    private fun emptyField() = compose.onNode(hasSetTextAction()).assert(SemanticsMatcher("holds no text") {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text.isNullOrEmpty()
    })

    @Test fun `a rebuilt activity at the service list keeps the list`() {
        val state = StateRestorationTester(compose)
        state.setContent {
            BabbleFlowTheme(false) { GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {}) }
        }
        compose.onNodeWithText("Groq").assertIsDisplayed()
        state.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Groq").assertIsDisplayed()
        compose.onAllNodesWithText("API key").assertCountEquals(0)
        compose.onAllNodesWithText("Use for dictation").assertCountEquals(0)
    }

    @Test fun `a rebuilt activity at the key form keeps the form and the service but not the key`() {
        val state = StateRestorationTester(compose)
        state.setContent {
            BabbleFlowTheme(false) { GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {}) }
        }
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_form_rot")
        state.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("API key").assertIsDisplayed()
        compose.onAllNodesWithText("Groq").assertCountEquals(1)
        emptyField()
        compose.onAllNodesWithText("gsk_form_rot", useUnmergedTree = true).assertCountEquals(0)
        assertTrue("nothing was stored by the rebuild", Connections.all(c).isEmpty())
    }

    @Test fun `a rebuilt activity at the confirm returns to the form of the same service and asks for the key again`() {
        val state = StateRestorationTester(compose)
        state.setContent {
            BabbleFlowTheme(false) { GuidedCloudPath(c, prefs, selectedCloudId = null, inFirstRun = false, onConfirmed = {}, onClose = {}) }
        }
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("sk-confirm-rot")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
        state.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(c.getString(R.string.paste_key_again)).assertIsDisplayed()
        compose.onAllNodesWithText("OpenAI").assertCountEquals(1)
        emptyField()
        compose.onAllNodesWithText("Use for dictation").assertCountEquals(0)
        compose.onAllNodesWithText("sk-confirm-rot", useUnmergedTree = true).assertCountEquals(0)
        assertTrue(Connections.all(c).isEmpty())
    }

    // The path makes no request until something is confirmed. Every request of the app's gated clients goes through the shared PhoneOnly dispatcher
    // (`privateHttpOnly`), whose executor has run one task for each call enqueued, so its task count is a request counter that needs no network.
    private fun requestsSoFar(): Long = (PhoneOnly.dispatcher.executorService as ThreadPoolExecutor).taskCount

    @Test fun `the request counter counts a model list request`() {
        val before = requestsSoFar()
        val profile = ProviderProfile("probe", "Probe", "speech", "transcription", "https://127.0.0.1:1/v1", "m")
        runCatching { runBlocking { discoverModelList(profile, "k") } }
        assertTrue("a model list request raised the count", requestsSoFar() > before)
    }

    @Test fun `no request is made at any stage before something is confirmed`() {
        var keyChecks = 0
        GuidedKeyChecks.run = { _, _ -> keyChecks++; KeyCheckResult.Works }
        val before = requestsSoFar()
        show()
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("sk-no-requests")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals("no key check", 0, keyChecks)
        assertEquals("no request of any kind", before, requestsSoFar())
    }

    @Test fun `no request is made on the saved service path either`() {
        saveMarkedGroq()
        Connections.save(c, Connection("o1", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", preset = "OpenAI"), "sk-saved")
        val before = requestsSoFar()
        show(selectedCloudId = "g1")
        compose.onNodeWithText("OpenAI").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(before, requestsSoFar())
    }
}
