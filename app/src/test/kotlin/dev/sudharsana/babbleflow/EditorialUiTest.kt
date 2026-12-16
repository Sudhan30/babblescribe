package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class EditorialUiTest {
    @get:org.junit.Rule val arm = ArmDeviceRule()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun reset() { compose.activity.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit() }

    @Test fun navigationTabsLightTheRightScreens() {
        assertTrue(navSelected("insights", "history"))
        assertTrue(navSelected("models", "settings"))
        assertTrue(navSelected("history", "history"))
        assertTrue(navSelected(Routes.NOTE, "history"))
        assertFalse(navSelected("models", "home"))
        assertFalse(navSelected("home", "settings"))
    }

    @Test fun noticesFallBackToAToastWithoutAHost() {
        compose.activity.notice("Recovery key copied")
        assertEquals("Recovery key copied", ShadowToast.getTextOfLatestToast())
    }

    @Test fun noticesAppearAsASnackbarWhileTheAppIsOnScreen() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.waitForIdle()
        ShadowToast.reset()
        compose.activity.notice("Copied to clipboard")
        compose.waitUntilIdling { compose.onAllNodesWithText("Copied to clipboard").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Copied to clipboard").assertIsDisplayed()
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test fun settingsKeepsEveryEntryRemovedFromHome() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onAllNodesWithText("Settings", useUnmergedTree = true).onLast().performClick()
        // The board lists the steps; each step holds the entries that used to sit on one long Settings screen.
        for (step in listOf("Speech", "Polishing", "Typing", "More", "Advanced")) compose.onNodeWithText(step).assertIsDisplayed()
        val held = mapOf(
            "Speech" to listOf("On my phone", "My cloud key", "My GPU server", "Models on this phone", "Languages"),
            "More" to listOf("Permissions & setup", "Backup & restore"),
            "Advanced" to listOf("My GPU server", "Connections", "Writing", "Speaker labels"),
        )
        for ((step, rows) in held) {
            compose.onNodeWithText(step).performClick()
            for (row in rows) compose.onNodeWithText(row).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Back to settings").performClick()
        }
    }

    @Test fun theBarHasFourSlotsAndNoLibraryTab() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onNodeWithText("Library", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("History", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Notes", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Search your notes").assertExists()
    }

    private val modelsIntro = "Models that live on your phone: speech, speaker labels and polishing. No account, API key or server needed."

    @Test fun modelsBackReturnsToSettings() {
        // An outside "models" (a download notification, the floating mic Models button) opens Models itself with Settings under
        // it. Back goes up to the Settings board, a screen the person knows, then to Home; it never exits the app or skips to Speech.
        compose.setContent { BabbleFlowApp(compose.activity, "models") }
        compose.onNodeWithText(modelsIntro).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to speech").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        compose.onNodeWithText(modelsIntro).assertDoesNotExist()
        systemBack()
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
        assertFalse(compose.activity.isFinishing)
    }

    @Test fun systemBackFromAnOutsideModelsWalksSettingsThenHome() {
        compose.setContent { BabbleFlowApp(compose.activity, "models") }
        compose.onNodeWithText(modelsIntro).assertIsDisplayed()
        systemBack()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        systemBack()
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
        assertFalse(compose.activity.isFinishing)
    }

    private fun systemBack() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    @Test fun settingsToSpeechModelsAndBackLandsOnSettings() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onAllNodesWithText("Settings", useUnmergedTree = true).onLast().performClick()
        compose.onNodeWithText("Speech").performClick()
        compose.onNodeWithText("Models on this phone").performScrollTo().performClick()
        compose.onNodeWithText(modelsIntro).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to speech").performClick()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        compose.onNodeWithText(modelsIntro).assertDoesNotExist()
    }

    @Test fun systemBackFromSpeechModelsLandsOnSettings() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onAllNodesWithText("Settings", useUnmergedTree = true).onLast().performClick()
        compose.onNodeWithText("Speech").performClick()
        compose.onNodeWithText("Models on this phone").performScrollTo().performClick()
        systemBack()
        systemBack()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
    }

    @Test fun providersToEditorAndBackLandsOnProviders() {
        compose.setContent { BabbleFlowApp(compose.activity, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("Custom OpenAI compatible").performScrollTo().performClick()
        compose.onNodeWithText("Base URL").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to connections").performClick()
        compose.onNodeWithText("Base URL").assertDoesNotExist()
        compose.onNodeWithText("YOUR CONNECTIONS").assertIsDisplayed()
    }

    @Test fun deepStartWalksUpToSettingsThenHome() {
        compose.setContent { BabbleFlowApp(compose.activity, "providers") }
        compose.onNodeWithText("YOUR CONNECTIONS").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to settings").performClick()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        systemBack()
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
    }

    @Test fun systemBackFromATabReturnsToHomeThenExits() {
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.onAllNodesWithText("Settings", useUnmergedTree = true).onLast().performClick()
        compose.onNodeWithText("FROM VOICE TO WORDS").assertIsDisplayed()
        compose.onNodeWithText("Notes", useUnmergedTree = true).performClick()
        systemBack()
        compose.onNodeWithText("Choose a speech model to begin.").assertIsDisplayed()
        assertFalse(compose.activity.isFinishing)
        systemBack()
        compose.runOnIdle { assertTrue(compose.activity.isFinishing) }
    }

    @Test fun everyLegacyScreenNameResolvesToADestination() {
        for (name in listOf("home", "history", "settings", "providers", "server", "backup", "setup", "studio", "insights", "speech", "polishing", "writing", "typing", "more"))
            assertEquals(name, Routes.resolve(name))
        for (old in listOf("welcome", "flow", "speaker-flow")) assertEquals(Routes.SPEECH, Routes.resolve(old))
        // "models" is no old name of a step: it is its own screen, so the download notices and the floating mic button open it.
        assertEquals(Routes.MODELS, Routes.resolve("models"))
        assertEquals("models?language=ta", Routes.resolve("models?language=ta"))
        for (old in listOf("polish-style", "polish-flow")) assertEquals(Routes.POLISHING, Routes.resolve(old))
        assertEquals(Routes.TYPING, Routes.resolve("snippets"))
        for (old in listOf("recordings", "library", "notes")) assertEquals(Routes.HISTORY, Routes.resolve(old))
        assertEquals(Routes.STUDIO, Routes.resolve("playground"))
        assertEquals(Routes.PROVIDERS, Routes.resolve("provider-editor"))
        assertEquals(Routes.HOME, Routes.resolve("nonsense"))
    }

    private fun secureFlag() = compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test fun screenshotsStayAllowedAcrossNavigationAndTransitions() {
        compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        compose.setContent { BabbleFlowApp(compose.activity) }
        compose.runOnIdle { assertFalse(secureFlag()) }
        for (label in listOf("Notes", "Settings", "Home")) {
            compose.onNodeWithText(label, useUnmergedTree = true).performClick()
            compose.waitForIdle()
            compose.runOnIdle { assertFalse(secureFlag()) }
        }
    }
}
