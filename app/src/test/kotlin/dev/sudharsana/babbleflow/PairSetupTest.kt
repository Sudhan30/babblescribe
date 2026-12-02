package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextContains
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The optional "I dictate in two languages" setup row (design language-toggle section 8, D4 and D5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PairSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val support by lazy { BilingualTestState(app) }
    private val started = mutableListOf<String>()
    private val oldLocale = Locale.getDefault()

    private fun network(type: Int) {
        val cm = app.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        org.robolectric.Shadows.shadowOf(cm).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(android.net.NetworkInfo.DetailedState.CONNECTED, type, 0, true, android.net.NetworkInfo.State.CONNECTED),
        )
    }

    @Before fun setUp() {
        network(android.net.ConnectivityManager.TYPE_WIFI)
        support.setUp()
        ModelDownloader.queueStarter = { _, m -> started += m.archive; true }
    }
    @After fun tearDown() {
        ModelDownloader.queueStarter = { c, m -> ModelDownloader.download(c, m) }
        ModelDownloader.clearQueued(app); Locale.setDefault(oldLocale); support.tearDown(); ModelFixtures.clear(app)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    // ---- the pure rules ----------------------------------------------------------------------------------------------------------

    @Test fun `Language 1 defaults to the phone language when it is known, else English`() {
        assertEquals("es", PairSetup.defaultFirst(Locale("es"))); assertEquals("en", PairSetup.defaultFirst(Locale("en")))
        assertEquals("en", PairSetup.defaultFirst(Locale("xx")))
        assertEquals("en", PairSetup.defaultSecond("es")); assertNotEquals("en", PairSetup.defaultSecond("en"))
        assertTrue(PairSetup.valid("es", PairSetup.defaultSecond("es"))); assertTrue(PairSetup.valid("en", PairSetup.defaultSecond("en")))
    }

    @Test fun `the same language twice and unknown codes are refused, and refusing writes nothing`() {
        assertFalse(PairSetup.valid("en", "en")); assertFalse(PairSetup.valid("en", "zz")); assertFalse(PairSetup.valid("zz", "en"))
        assertNull(PairSetup.plan(app, "en", "en"))
        assertFalse(PairSetup.apply(app, "en", "en"))
        assertFalse(app.appPrefs().contains(LanguagePair.ON_KEY)); assertEquals(emptyList<String>(), started)
    }

    @Test fun `the combined size is the sum of the models still to download, each counted once`() {
        val plan = PairSetup.plan(app, "en", "ta")!!
        assertEquals(plan.models.sumOf { it.sizeMb * 1024L * 1024L }, plan.bytes)
        assertEquals(2, plan.models.size)
        // One model covering both languages is downloaded once.
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_06B).commit()
        val one = PairSetup.plan(app, "en", "es")!!
        assertEquals(1, one.models.size); assertEquals(ModelFixtures.PARAKEET_06B, one.models.single().archive)
        assertEquals(one.models.single().sizeMb * 1024L * 1024L, one.bytes)
        // An installed model is not counted.
        ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        assertEquals(listOf(PairSetup.plan(app, "en", "ta")!!.first!!.archive), PairSetup.plan(app, "en", "ta")!!.models.map { it.archive })
    }

    @Test fun `apply stores the pair in one go, downloads Language 1 and queues Language 2`() {
        assertTrue(PairSetup.apply(app, "en", "ta"))
        val pair = LanguagePair.current(app)!!
        assertEquals("en", pair.first); assertEquals("ta", pair.second)
        assertEquals(1, started.size)
        val queued = ModelDownloader.queued(app)!!
        assertEquals(started.single(), queued.first)
        assertEquals(PairSetup.plan(app, "en", "ta")!!.second!!.archive, queued.second)
    }

    @Test fun `with Language 1 installed only Language 2 downloads, and with both installed nothing does`() {
        ModelFixtures.install(app, PairSetup.plan(app, "en", "ta")!!.first!!.archive)
        assertTrue(PairSetup.apply(app, "en", "ta"))
        assertEquals(listOf(ModelFixtures.INDIC_TA), started); assertNull(ModelDownloader.queued(app))
        started.clear(); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        assertTrue(PairSetup.apply(app, "en", "ta"))
        assertEquals(emptyList<String>(), started)
        assertNotNull(LanguagePair.current(app))
    }

    @Test fun `with the feature off apply does nothing`() {
        BilingualFlags.feature = false
        assertFalse(PairSetup.apply(app, "en", "ta"))
        assertFalse(app.appPrefs().contains(LanguagePair.ON_KEY)); assertEquals(emptyList<String>(), started)
    }

    @Test fun `fits needs room for every model`() {
        val plan = PairSetup.plan(app, "en", "ta")!!
        assertTrue(PairSetup.fits(plan, Long.MAX_VALUE)); assertFalse(PairSetup.fits(plan, 1L))
    }

    // ---- the row ---------------------------------------------------------------------------------------------------------------

    @Test fun `the row is hidden with the feature off`() {
        BilingualFlags.feature = false
        compose.setContent { TwoLanguagesRow() }
        assertFalse(exists("pair-setup"))
    }

    @Test fun `on the chooser, the setup checklist and the model step the row is there, collapsed, and writes nothing`() {
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                SpeechChoiceContent({ })
            }
        }
        assertTrue(exists("pair-setup-row")); assertFalse(exists("pair-skip"))
        assertFalse(app.appPrefs().contains(LanguagePair.ON_KEY))
    }

    @Test fun `the setup checklist has the row`() {
        compose.setContent { SetupContent(SetupProgress(true, true, false, false, true, "m")) }
        assertTrue(exists("pair-setup-row"))
    }

    @Test fun `the model step has the row`() {
        val model = FirstRun.suggestedModel()
        compose.setContent { ModelStepContent(model, ModelPhase.Offer, MODEL_CATALOG, model, {}, {}, {}, {}, {}, {}) }
        assertTrue(exists("pair-setup-row"))
    }

    @Test fun `opening the row shows the pickers, the size and Skip, and Language 1 starts on the phone language`() {
        Locale.setDefault(Locale("es"))
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-first").assertTextContains(TranscriptionLanguages.displayName("es"), substring = true)
        compose.onNodeWithTag("pair-second").assertTextContains(TranscriptionLanguages.displayName("en"), substring = true)
        assertTrue(exists("pair-size")); assertTrue(exists("pair-skip")); assertTrue(exists("pair-download"))
        compose.onNodeWithTag("pair-download").assertIsEnabled()
    }

    @Test fun `the same language twice disables Download and says why`() {
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-second").performClick()
        compose.onNodeWithTag("pair-second-en").performScrollTo().performClick()     // Language 2 becomes English, the same as Language 1
        assertTrue(exists("pair-same"))
        compose.onNodeWithTag("pair-download").assertIsNotEnabled()
        assertFalse(exists("pair-size"))
    }

    @Test fun `the language picker is a searchable sheet and a search narrows the list (W-023)`() {
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-second").performClick()
        assertTrue("a search field is offered", exists("pair-second-search"))
        val all = TranscriptionLanguages.CODES.size
        compose.onNodeWithTag("pair-second-search").performTextInput("Spanish")
        compose.waitForIdle()
        val shown = TranscriptionLanguages.CODES.filter { exists("pair-second-$it") }
        assertTrue("fewer rows than the whole list: ${shown.size} of $all", shown.isNotEmpty() && shown.size < all / 4)
        assertTrue(shown.contains("es"))
        compose.onNodeWithTag("pair-second-es").performClick()
        compose.waitForIdle()
        assertFalse("picking closes the sheet", exists("pair-second-search"))
        compose.onNodeWithTag("pair-second").assertTextContains(TranscriptionLanguages.displayName("es"), substring = true)
    }

    @Test fun `a search with no match says so`() {
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-first").performClick()
        compose.onNodeWithTag("pair-first-search").performTextInput("qqqqzzzz")
        compose.waitForIdle()
        assertTrue(exists("pair-first-none"))
        assertEquals(emptyList<String>(), PairSetup.let { pairLanguageMatches("en", "qqqqzzzz") })
        assertTrue("the picked language leads a blank search", pairLanguageMatches("ta", "").first() == "ta")
    }

    @Test fun `the row reads out whether it is open, and its chevron turns (W-023)`() {
        compose.setContent { TwoLanguagesRow() }
        val state = { compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.StateDescription) }
        assertEquals(app.getString(R.string.state_collapsed), state())
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertEquals(app.getString(R.string.state_expanded), state())
    }

    @Test fun `Skip closes the row and nothing is stored or downloaded`() {
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-skip").performClick()
        assertFalse(exists("pair-skip"))
        assertFalse(app.appPrefs().contains(LanguagePair.ON_KEY)); assertNull(ModelDownloader.queued(app)); assertEquals(emptyList<String>(), started)
    }

    @Test fun `Download stores the pair and starts the first model, the second is queued`() {
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-second").performClick()
        compose.onNodeWithTag("pair-second-ta").performScrollTo().performClick()
        compose.onNodeWithTag("pair-download").performClick()
        compose.waitForIdle()
        val pair = LanguagePair.current(app)
        assertEquals("en", pair?.first); assertEquals("ta", pair?.second)
        assertEquals(1, started.size); assertNotNull(ModelDownloader.queued(app))
    }

    @Test fun `on mobile data Download asks first, naming the speech models, and stores nothing until confirmed`() {
        network(android.net.ConnectivityManager.TYPE_MOBILE)
        assertTrue(isMetered(app))
        compose.setContent { TwoLanguagesRow() }
        compose.onNodeWithTag("pair-setup-row", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("pair-second").performClick()
        compose.onNodeWithTag("pair-second-ta").performScrollTo().performClick()
        compose.onNodeWithTag("pair-download").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.speech_download_title)).assertExists()
        assertNull(LanguagePair.current(app)); assertEquals(emptyList<String>(), started)
        compose.onNodeWithText(app.getString(R.string.phone_dialog_download_mobile)).performClick()
        compose.waitForIdle()
        assertEquals("ta", LanguagePair.current(app)?.second); assertEquals(1, started.size)
    }

    // ---- review fixes ------------------------------------------------------------------------------------------------------------

    @Test fun `with a pair set the model step and the first choice use the model Language 1 needs, not the Whisper suggestion`() {
        val prefs = app.appPrefs()
        val es = Locale("es")
        assertEquals("no pair: today's suggestion", ModelFixtures.WHISPER_BASE, FirstRun.suggestedModel(es, prefs).archive)
        assertTrue(LanguagePair.setPair(app, "es", "en"))
        val expected = ModelForLanguage.pick("es", MODEL_CATALOG, "")!!
        assertEquals(expected.archive, FirstRun.suggestedModel(es, prefs).archive)
        assertNotEquals(ModelFixtures.WHISPER_BASE, expected.archive)
        FirstRun.choose(prefs, FirstRunChoice.PHONE, es)
        assertEquals(expected.archive, prefs.getString("model_name", ""))
        // The model Setup downloads for Language 1 is the one the step offers.
        assertEquals(expected.archive, PairSetup.plan(app, "es", "en")!!.first!!.archive)
    }

    @Test fun `with the feature off the suggestion ignores a stored pair`() {
        LanguagePair.setPair(app, "es", "en"); BilingualFlags.feature = false; LanguagePair.refresh()
        assertEquals(ModelFixtures.WHISPER_BASE, FirstRun.suggestedModel(Locale("es"), app.appPrefs()).archive)
    }

    @Test fun `the retired language codes Android still reports map to the app's codes`() {
        for ((old, now) in mapOf("iw" to "he", "in" to "id", "nb" to "no")) {
            if (now in TranscriptionLanguages.CODES) assertEquals(old, now, PairSetup.defaultFirst(Locale(old)))
        }
        assertTrue("he is known", "he" in TranscriptionLanguages.CODES)
    }

    @Test fun `the space check covers the first model's installed size on top of the second's need`() {
        val plan = PairSetup.plan(app, "en", "ta")!!
        val a = plan.models[0]; val b = plan.models[1]
        // The first needs its own room; the second needs its own room plus what the first keeps once installed.
        val need = maxOf(ModelDownloader.requiredBytes(a), ModelDownloader.installedBytes(a) + ModelDownloader.requiredBytes(b))
        assertTrue(PairSetup.fits(plan, need + 1))
        assertFalse(PairSetup.fits(plan, need))
        assertFalse("room for the second alone is not enough", PairSetup.fits(plan, ModelDownloader.requiredBytes(b) + 1))
        assertTrue(need > ModelDownloader.requiredBytes(b))
    }

    @Test fun `a pair served by one model downloads once and says so`() {
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_06B).commit()
        assertEquals(1, PairSetup.plan(app, "en", "es")!!.models.size)
    }
}
