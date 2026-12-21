package dev.sudharsana.babbleflow

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.Assert.assertFalse
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The About row of the Play build: it opens the store page, in the Play app or else on the web. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RateRowTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @org.junit.After fun reset() { PlayReviewPrompt.resetForTest() }

    @Test fun `the About row is on the More screen and opens the store page, never the review popup`() {
        val c = compose.activity
        val manager = FakeManager(c).also { m -> PlayReviewPrompt.managerFor = { m } }
        compose.setContent { BabbleFlowTheme(false) { MoreSettingsScreen(c, c.appPrefs(), 0, TranscriptRepository.get(c), emptyList(), {}) } }
        compose.onNodeWithText("Rate on Google Play").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-rate").performClick()
        compose.waitForIdle()
        assertEquals("market://details?id=${c.packageName}", shadowOf(c).nextStartedActivity.dataString)
        assertEquals(0, manager.requests); assertEquals(0, manager.launches)
    }

    @Test fun `with no Play app and no browser it says so by returning false`() {
        val a = activity()
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true)
        assertFalse(openStorePage(a))
    }

    private fun activity() = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()

    @Test fun `opens the store page in the Play app`() {
        val a = activity()
        assertTrue(openStorePage(a))
        val sent = shadowOf(a).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, sent.action)
        assertEquals("market://details?id=${a.packageName}", sent.dataString)
        assertEquals("com.android.vending", sent.`package`)
    }

    @Test fun `falls back to the web page when there is no Play app`() {
        val a = activity()
        // Nothing but a browser can take a view intent.
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true)
        val browser = android.content.ComponentName("example.browser", "example.browser.Main")
        shadowOf(a.packageManager).addActivityIfNotPresent(browser)
        shadowOf(a.packageManager).addIntentFilterForActivity(browser, android.content.IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_BROWSABLE); addCategory(Intent.CATEGORY_DEFAULT); addDataScheme("https")
        })
        assertTrue(openStorePage(a))
        assertEquals("https://play.google.com/store/apps/details?id=${a.packageName}", shadowOf(a).nextStartedActivity.dataString)
    }
}
