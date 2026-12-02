package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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

/** The language toggle controls of the Dictation languages dialog (design language-toggle section 8). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PreferenceDialogsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val support by lazy { BilingualTestState(app) }
    private val opened = mutableListOf<String>()
    private var closed = 0

    @Before fun setUp() { support.setUp() }
    @After fun tearDown() { support.tearDown(); ModelFixtures.clear(app) }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun show() { compose.setContent { PreferencesDialog(app, app.appPrefs(), "languages", openModels = { opened += it }) { closed++ } } }
    private fun setLanguages(vararg codes: String) { app.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, codes.toSet()).commit() }

    // ---- the pure rules ----------------------------------------------------------------------------------------------------------

    @Test fun `the switch can be on only with exactly two known languages`() {
        assertFalse(PairDialogRules.canSwitch(emptySet())); assertFalse(PairDialogRules.canSwitch(setOf("en")))
        assertTrue(PairDialogRules.canSwitch(setOf("en", "ta"))); assertFalse(PairDialogRules.canSwitch(setOf("en", "ta", "es")))
        assertFalse(PairDialogRules.canSwitch(setOf("en", "zz")))
    }

    @Test fun `a third language is refused while the switch is on, and allowed while it is off`() {
        assertEquals(setOf("en", "ta") to true, PairDialogRules.tick(setOf("en", "ta"), true, "es", true))
        assertEquals(setOf("en", "ta", "es") to false, PairDialogRules.tick(setOf("en", "ta"), false, "es", true))
        assertEquals(setOf("en", "ta") to true, PairDialogRules.tick(setOf("en"), true, "ta", true))
    }

    @Test fun `unticking one of the two turns the switch off`() {
        assertEquals(setOf("ta") to false, PairDialogRules.tick(setOf("en", "ta"), true, "en", false))
        assertEquals(setOf("ta") to false, PairDialogRules.tick(setOf("en", "ta"), false, "en", false))
    }

    @Test fun `Language 1 is the stored choice when it is ticked, else the first in the usual order`() {
        assertEquals("ta", PairDialogRules.first(setOf("en", "ta"), "ta"))
        assertEquals(TranscriptionLanguages.ordered(setOf("en", "ta")).first(), PairDialogRules.first(setOf("en", "ta"), "es"))
        assertNull(PairDialogRules.first(emptySet(), null))
    }

    @Test fun `missing lists the pair languages with no installed model`() {
        assertEquals(listOf("en", "ta"), PairDialogRules.missing(app, "en", "ta"))
        ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        assertEquals(listOf("en"), PairDialogRules.missing(app, "en", "ta"))
    }

    // ---- the dialog ------------------------------------------------------------------------------------------------------------

    @Test fun `with the feature off the dialog has no toggle controls`() {
        BilingualFlags.feature = false
        setLanguages("en", "ta"); show()
        assertFalse(exists("pair-switch-row"))
    }

    @Test fun `the switch is disabled until exactly two languages are ticked`() {
        setLanguages("en"); show()
        compose.onNodeWithTag("pair-switch-row", useUnmergedTree = true).assertIsNotEnabled()
        compose.onNodeWithTag("lang-row-ta", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("pair-switch-row", useUnmergedTree = true).assertIsEnabled()
        compose.onNodeWithTag("lang-row-es", useUnmergedTree = true).performScrollTo().performClick()    // a third, while the switch is still off
        compose.onNodeWithTag("pair-switch-row", useUnmergedTree = true).assertIsNotEnabled()
    }

    @Test fun `turning it on and saving stores the pair with Language 1`() {
        setLanguages("en", "ta"); show()
        compose.onNodeWithTag("pair-switch-row", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("pair-first-ta", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        val pair = LanguagePair.current(app)!!
        assertEquals("ta", pair.first); assertEquals("en", pair.second)
        assertEquals(1, closed)
    }

    @Test fun `with the switch on a third language cannot be ticked and unticking one turns the switch off`() {
        setLanguages("en", "ta"); LanguagePair.setPair(app, "en", "ta"); show()
        compose.onNodeWithTag("lang-row-es", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        assertEquals("no third language was stored", setOf("en", "ta"), TranscriptionLanguages.saved(app.appPrefs()))
    }

    @Test fun `unticking one of the two and saving turns the pair off`() {
        setLanguages("en", "ta"); LanguagePair.setPair(app, "en", "ta"); show()
        compose.onNodeWithTag("lang-row-ta", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertNull(LanguagePair.current(app))
        assertFalse(app.appPrefs().getBoolean(LanguagePair.ON_KEY, true))
    }

    @Test fun `a link opens Models for the language with no model`() {
        setLanguages("en", "ta"); LanguagePair.setPair(app, "en", "ta"); ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        show()
        assertTrue(exists("pair-models-ta")); assertFalse(exists("pair-models-en"))
        compose.onNodeWithTag("pair-models-ta", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(listOf("ta"), opened)
    }

    @Test fun `with the feature off a stored switch does not block a third language`() {
        setLanguages("en", "ta"); app.appPrefs().edit().putBoolean(LanguagePair.ON_KEY, true).commit()
        BilingualFlags.feature = false; LanguagePair.refresh()
        show()
        compose.onNodeWithTag("lang-row-es", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        assertEquals(setOf("en", "ta", "es"), TranscriptionLanguages.saved(app.appPrefs()))
    }
}
