package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Deleting the model that serves a language of the pair says so first (design language-toggle section 8). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelsPairDeleteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val support by lazy { BilingualTestState(app) }
    private val indic get() = ModelFixtures.model(ModelFixtures.INDIC_TA)
    private val parakeet get() = ModelFixtures.model(ModelFixtures.PARAKEET_110M)

    @Before fun setUp() {
        support.setUp()
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M); ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        app.appPrefs().edit().putString("model_name", ModelFixtures.PARAKEET_110M).commit()
    }
    @After fun tearDown() { support.tearDown(); ModelFixtures.clear(app) }

    private fun noteShown() = compose.onAllNodesWithTag("pair-delete-note", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun open(model: Model) {
        compose.setContent { ModelsScreen(app, app.appPrefs(), 0) { } }
        compose.onNodeWithContentDescription("Delete ${model.name}").performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test fun `the models that serve a pair language are named`() {
        val installed = listOf(parakeet, indic)
        assertEquals(emptyList<String>(), pairLanguagesServedBy(app, indic, installed))      // no pair yet
        LanguagePair.setPair(app, "en", "ta")
        assertEquals(listOf("ta"), pairLanguagesServedBy(app, indic, installed))
        assertEquals(listOf("en"), pairLanguagesServedBy(app, parakeet, installed))
        assertEquals(emptyList<String>(), pairLanguagesServedBy(app, ModelFixtures.model(ModelFixtures.WHISPER_BASE), installed))
    }

    @Test fun `a model that is not the pick for a pair language is not named`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_06B)
        LanguagePair.setPair(app, "en", "es")
        val installed = MODEL_CATALOG.filter { ModelDownloader.isInstalled(app, it) }
        // English goes to the active Parakeet 110M, Spanish to the only installed model that lists it.
        assertEquals(listOf("en"), pairLanguagesServedBy(app, parakeet, installed))
        assertEquals(listOf("es"), pairLanguagesServedBy(app, ModelFixtures.model(ModelFixtures.PARAKEET_06B), installed))
    }

    @Test fun `with the pair on the delete dialog names the language`() {
        LanguagePair.setPair(app, "en", "ta")
        open(indic)
        assertTrue(noteShown())
    }

    @Test fun `with the feature off the delete dialog has no such line`() {
        LanguagePair.setPair(app, "en", "ta")
        BilingualFlags.feature = false; LanguagePair.refresh()
        open(indic)
        assertFalse(noteShown())
    }

    @Test fun `a model that serves no pair language gets no extra line`() {
        ModelFixtures.install(app, ModelFixtures.WHISPER_BASE)
        LanguagePair.setPair(app, "en", "ta")
        open(ModelFixtures.model(ModelFixtures.WHISPER_BASE))
        assertFalse(noteShown())
    }

    @Test fun `a language another installed model can still read is not named as lost`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_06B)
        LanguagePair.setPair(app, "en", "es")
        val installed = MODEL_CATALOG.filter { ModelDownloader.isInstalled(app, it) }
        // Deleting Parakeet 110M leaves English with Parakeet 0.6B; Spanish was never its language.
        assertEquals(emptyList<String>(), pairLanguagesLostWith(app, parakeet, installed))
        // Deleting 0.6B leaves Spanish with nothing.
        assertEquals(listOf("es"), pairLanguagesLostWith(app, ModelFixtures.model(ModelFixtures.PARAKEET_06B), installed))
    }

    @Test fun `the dialog has no note when another model covers the language`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_06B)
        LanguagePair.setPair(app, "en", "es")
        open(parakeet)
        assertFalse(noteShown())
    }
}
