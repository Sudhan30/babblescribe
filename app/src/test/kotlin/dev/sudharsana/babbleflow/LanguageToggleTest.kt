package dev.sudharsana.babbleflow

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class LanguageToggleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(app) }
    private val pair = PairState("en", "ta", "en")

    @Before fun setUp() { support.setUp() }
    @After fun tearDown() { support.tearDown() }

    private fun ui(shown: String = "en", enabled: Boolean = true, markerTappable: Boolean = true, flipNotice: Boolean = false) =
        ToggleUi(pair, shown, enabled, markerTappable, flipNotice)

    private fun show(ui: ToggleUi, missing: Set<String> = emptySet(), picked: MutableList<String> = mutableListOf(), marked: MutableList<String> = mutableListOf()) {
        compose.setContent { LanguageToggle(ui, missing, onPick = { picked += it }, onMarker = { marked += it }) }
    }

    // ---- the composable --------------------------------------------------------------------------------------------------------

    @Test fun `the selected side is selected and the other is not`() {
        show(ui("ta"))
        compose.onNodeWithTag("lang-toggle-en").assertIsNotSelected()
        compose.onNodeWithTag("lang-toggle-ta").assertIsSelected()
    }

    @Test fun `each side shows the display name of its language, in order`() {
        show(ui("en"))
        compose.onNodeWithTag("lang-toggle-en", useUnmergedTree = true).assertExists()
        compose.onNode(hasText(TranscriptionLanguages.displayName("en"))).assertExists()
        compose.onNode(hasText(TranscriptionLanguages.displayName("ta"))).assertExists()
        assertTrue("no bare code is shown", compose.onAllNodesWithTextCount("en") == 0 && compose.onAllNodesWithTextCount("ta") == 0)
    }

    @Test fun `TalkBack hears I'm speaking and the language`() {
        show(ui("en"))
        compose.onNodeWithTag("lang-toggle-ta").assertContentDescriptionEquals("I'm speaking ${TranscriptionLanguages.displayName("ta")}")
        compose.onNodeWithTag("lang-toggle-en").assertContentDescriptionEquals("I'm speaking ${TranscriptionLanguages.displayName("en")}")
    }

    @Test fun `a tap picks that language`() {
        val picked = mutableListOf<String>()
        show(ui("en"), picked = picked)
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        assertEquals(listOf("ta"), picked)
    }

    @Test fun `a missing side shows not downloaded and tapping the marker opens the models route for that language`() {
        val marked = mutableListOf<String>(); val picked = mutableListOf<String>()
        show(ui("en"), missing = setOf("ta"), picked = picked, marked = marked)
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).assertTextEquals("not downloaded")
        compose.onNodeWithTag("lang-marker-en", useUnmergedTree = true).assertDoesNotExistCompat()
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).performClick()
        assertEquals(listOf("ta"), marked)
        assertEquals("the marker does not also pick the language", emptyList<String>(), picked)
        assertEquals("models?language=ta", Routes.models(marked.single()))
    }

    @Test fun `a marker cannot be tapped while recording`() {
        val marked = mutableListOf<String>()
        show(ui("en", markerTappable = false), missing = setOf("ta"), marked = marked)
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).performClick()
        assertEquals(emptyList<String>(), marked)
    }

    @Test fun `a disabled toggle takes no taps`() {
        val picked = mutableListOf<String>()
        show(ui("en", enabled = false), picked = picked)
        compose.onNodeWithTag("lang-toggle-ta").assertIsNotEnabled()
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        assertEquals(emptyList<String>(), picked)
    }

    @Test fun `an enabled toggle is enabled`() {
        show(ui("en"))
        compose.onNodeWithTag("lang-toggle-ta").assertIsEnabled()
    }

    // ---- the rules the recorder and the keyboard share -------------------------------------------------------------------------

    private fun state(phase: StudioPhase = StudioPhase.IDLE, pair: PairState? = this.pair, next: String? = null, take: String? = null, flip: Boolean = false, source: String = "studio") =
        StudioState(phase = phase, pair = pair, nextLanguage = next, takeLanguage = take, flipNoticeShown = flip, source = source)

    @Test fun `no toggle while the pair is not active`() {
        assertNull(LanguageToggleRules.toggle(state(pair = null), keyguardLocked = false))
        assertNull(LanguageToggleRules.shown(state(pair = null)))
    }

    @Test fun `idle shows the next language, else the last used`() {
        assertEquals("en", LanguageToggleRules.shown(state()))
        assertEquals("ta", LanguageToggleRules.shown(state(next = "ta")))
        assertEquals("ta", LanguageToggleRules.shown(state(pair = PairState("en", "ta", "ta"))))
        assertEquals("a next language outside the pair is ignored", "en", LanguageToggleRules.shown(state(next = "fr")))
    }

    @Test fun `recording shows the take language`() {
        assertEquals("ta", LanguageToggleRules.shown(state(StudioPhase.RECORDING, take = "ta", next = "en")))
        assertEquals("en", LanguageToggleRules.shown(state(StudioPhase.RECORDING, take = null)))
    }

    @Test fun `disabled while locked, while processing, during a meeting, and for a recording another surface owns`() {
        assertTrue(LanguageToggleRules.toggle(state(), keyguardLocked = false)!!.enabled)
        assertFalse(LanguageToggleRules.toggle(state(), keyguardLocked = true)!!.enabled)
        assertFalse(LanguageToggleRules.toggle(state(StudioPhase.PROCESSING), keyguardLocked = false)!!.enabled)
        assertFalse(LanguageToggleRules.toggle(state(source = "meeting"), keyguardLocked = false)!!.enabled)
        assertTrue(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "en"), keyguardLocked = false, own = true)!!.enabled)
        assertFalse(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "en"), keyguardLocked = false, own = false)!!.enabled)
        assertTrue(LanguageToggleRules.toggle(state(StudioPhase.READY), keyguardLocked = false)!!.enabled)
        assertTrue(LanguageToggleRules.toggle(state(StudioPhase.ERROR), keyguardLocked = false)!!.enabled)
    }

    @Test fun `the marker is tappable except during a recording, and the notice shows only during one`() {
        assertTrue(LanguageToggleRules.toggle(state(), keyguardLocked = false)!!.markerTappable)
        assertFalse(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "en"), keyguardLocked = false)!!.markerTappable)
        assertFalse(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "ta", flip = false), keyguardLocked = false)!!.flipNotice)
        assertTrue(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "ta", flip = true), keyguardLocked = false)!!.flipNotice)
        assertFalse("the next recording starts without a notice", LanguageToggleRules.toggle(state(StudioPhase.READY, flip = true), keyguardLocked = false)!!.flipNotice)
    }

    @Test fun `the marker is not tappable while locked or while processing`() {
        assertFalse(LanguageToggleRules.toggle(state(), keyguardLocked = true)!!.markerTappable)
        assertFalse(LanguageToggleRules.toggle(state(StudioPhase.PROCESSING), keyguardLocked = false)!!.markerTappable)
        assertTrue(LanguageToggleRules.toggle(state(StudioPhase.READY), keyguardLocked = false)!!.markerTappable)
    }

    @Test fun `a password field and a no microphone field disable the toggle and its marker, an incognito field does not`() {
        for (field in listOf(FieldPolicy(password = true), FieldPolicy(noMic = true))) {
            val t = LanguageToggleRules.toggle(state(), keyguardLocked = false, field = field)!!
            assertFalse(t.enabled); assertFalse(t.markerTappable)
        }
        val incognito = LanguageToggleRules.toggle(state(), keyguardLocked = false, field = FieldPolicy(incognito = true))!!
        assertTrue(incognito.enabled); assertTrue(incognito.markerTappable)
    }

    @Test fun `a flip during a hold shows the pending next language, only while recording and only when it differs`() {
        val hold = state(StudioPhase.RECORDING, take = "en", next = "ta")
        assertEquals("ta", LanguageToggleRules.toggle(hold, keyguardLocked = false)!!.next)
        assertNull(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "ta", next = "ta"), keyguardLocked = false)!!.next)
        assertNull(LanguageToggleRules.toggle(state(StudioPhase.IDLE, next = "ta"), keyguardLocked = false)!!.next)
        assertNull(LanguageToggleRules.toggle(state(StudioPhase.RECORDING, take = "en", next = "fr"), keyguardLocked = false)!!.next)
    }

    @Test fun `the pending next language is named under the toggle`() {
        show(ui("en").copy(next = "ta"))
        compose.onNodeWithTag("lang-next-hint").assertTextEquals("Next recording: ${TranscriptionLanguages.displayName("ta")}")
    }

    // ---- which side is marked --------------------------------------------------------------------------------------------------

    @Test fun `a language with no installed model is missing when Phone only is on, and installing it clears the marker`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        PhoneOnly.set(app, true)
        assertEquals(setOf("ta"), LanguageToggleRules.missing(app, pair))
        ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        assertEquals(emptySet<String>(), LanguageToggleRules.missing(app, pair))
    }

    // ---- the Models route and the intent that opens it -------------------------------------------------------------------------

    @Test fun `models route carries only a known language`() {
        assertEquals("models?language=ta", Routes.models("ta"))
        assertEquals("models", Routes.models(null))
        assertEquals("models", Routes.models("zz"))
        assertEquals("ta", Routes.modelsLanguage("models?language=ta"))
        assertNull(Routes.modelsLanguage("models?language=zz"))
        assertNull(Routes.modelsLanguage("models"))
        assertEquals("models", Routes.base("models?language={language}"))
        assertEquals("models?language=ta", Routes.resolve("models?language=ta"))
        assertEquals("an unknown language falls back to Home like any unknown screen", Routes.HOME, Routes.resolve("models?language=zz"))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents("models?language=ta"))
        assertEquals(Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.MODELS), Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), "models?language={language}"))
    }

    @Test fun `MainActivity accepts the language extra only with the models screen and only for a known code`() {
        val models = { language: String? -> Intent().putExtra("screen", Routes.MODELS).apply { if (language != null) putExtra("language", language) } }
        assertEquals("models?language=ta", requestedScreen("home", models("ta")))
        assertEquals("models", requestedScreen("home", models("zz")))
        assertEquals("models", requestedScreen("home", models("ta; drop")))
        assertEquals("models", requestedScreen("home", models(null)))
        assertEquals("a language extra on another screen is ignored", Routes.SETTINGS, requestedScreen("home", Intent().putExtra("screen", Routes.SETTINGS).putExtra("language", "ta")))
        assertEquals("home", requestedScreen("home", Intent().putExtra("language", "ta")))
    }

    @Test fun `the models language filter lists only models that list the language`() {
        val indic = ModelFixtures.model(ModelFixtures.INDIC_TA)
        val parakeetEn = ModelFixtures.model(ModelFixtures.PARAKEET_110M)
        assertTrue(languageFilterShows(indic, "ta")); assertFalse(languageFilterShows(parakeetEn, "ta"))
        assertTrue(languageFilterShows(parakeetEn, "en"))
    }

    // ---- the badge -------------------------------------------------------------------------------------------------------------

    @Test fun `the preview with no language is today's, and with a language follows the step language filter`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
        val cloud = ProviderProfile("cloud-a", "Cloud A", "speech", "transcription", "https://api.example-a.com/v1", "whisper-1", allowNoKey = true)
        val connection = app.saveConnection(cloud)
        SpeechFlows.save(app, SpeechFlow(2, listOf(
            FlowStep(connection.id, languages = setOf("ta"), addedAt = 5, id = "c", model = "whisper-1"),
            FlowStep(PHONE_TARGET, addedAt = 0, id = "p"),
        )))
        assertEquals("a Tamil take goes to the cloud step", false, SpeechPreview.read(app, "ta")!!.onPhone)
        assertEquals("an English take skips it", true, SpeechPreview.read(app, "en")!!.onPhone)
        assertEquals(SpeechPreview.read(app), SpeechPreview.read(app, null))
    }

    // ---- the keyboard panel ------------------------------------------------------------------------------------------------------

    @Test fun `the keyboard keeps the language chip while the pair is off`() {
        compose.setContent { VoiceKeyboardPanel(PanelUi(), PanelActions(), preview = SpeechPreview("en", true)) }
        compose.onNodeWithTag("vk-language").assertExists()
        assertEquals(0, compose.onAllNodesWithTag("language-toggle").fetchSemanticsNodes().size)
    }

    @Test fun `the keyboard shows the toggle instead of the chip while the pair is on, and a tap reaches the session`() {
        val picked = mutableListOf<String>()
        compose.setContent { VoiceKeyboardPanel(PanelUi(toggle = ui("en")), PanelActions(setLanguage = { picked += it }), preview = SpeechPreview("en", true)) }
        compose.onNodeWithTag("language-toggle").assertExists()
        assertEquals(0, compose.onAllNodesWithTag("vk-language").fetchSemanticsNodes().size)
        compose.onNodeWithTag("lang-toggle-ta").performClick()
        assertEquals(listOf("ta"), picked)
    }

    @Test fun `on the keyboard the marker opens Models when idle and does nothing during a recording`() {
        val opened = mutableListOf<String>()
        val recording = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            VoiceKeyboardPanel(PanelUi(toggle = ui("en", markerTappable = !recording.value)), PanelActions(openModels = { opened += it }), missingLanguages = setOf("ta"))
        }
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).performClick()
        assertEquals(listOf("ta"), opened)
        compose.runOnIdle { recording.value = true }
        compose.onNodeWithTag("lang-marker-ta", useUnmergedTree = true).performClick()
        assertEquals(listOf("ta"), opened)
    }

    @Test fun `the keyboard shows the first flip line during a recording`() {
        compose.setContent { VoiceKeyboardPanel(PanelUi(toggle = ui("ta", flipNotice = true)), PanelActions()) }
        compose.onNodeWithTag("lang-flip-notice").assertTextEquals("The whole recording will be read as ${TranscriptionLanguages.displayName("ta")}, including what you already said.")
    }

    @Test fun `the keyboard status names the language whose model is loading`() {
        compose.setContent { VoiceKeyboardPanel(PanelUi(mode = PanelMode.WORKING, status = StatusId.LOADING_LANGUAGE_MODEL, literal = "ta", spinner = true), PanelActions()) }
        compose.onNode(hasText("Loading the ${TranscriptionLanguages.displayName("ta")} model")).assertExists()
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(hasText(text, substring = false)).fetchSemanticsNodes().size

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertDoesNotExistCompat() {
        val nodes = try { fetchSemanticsNode(); true } catch (e: AssertionError) { false }
        assertFalse("node should not exist", nodes)
    }
}
