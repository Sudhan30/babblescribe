package dev.sudharsana.babbleflow

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The About row opens the one public policy URL in a browser, and a phone with no browser gets a notice, not a crash. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class PolicyLinksTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `the constant is the blog policy page over https`() {
        assertEquals("https://babblescribe.com/privacy/", PolicyLinks.PRIVACY)
    }

    @Test fun `the About row starts ACTION_VIEW with the constant URL`() {
        compose.setContent { BabbleFlowApp(compose.activity, "more") }
        compose.onNodeWithText("Privacy policy").performScrollTo().performClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(PolicyLinks.PRIVACY, intent.data.toString())
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun `with no browser installed the call reports failure and starts nothing`() {
        shadowOf(compose.activity.application).checkActivities(true)
        assertFalse(PolicyLinks.openPrivacy(compose.activity))
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test fun `with a browser panel available the policy opens in it, in that browser, and not as a plain view`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        try {
            assertTrue(PolicyLinks.openPrivacy(compose.activity))
            val intent = shadowOf(compose.activity).nextStartedActivity
            assertEquals(PolicyLinks.PRIVACY, intent.data.toString())
            assertEquals("com.example.browser", intent.`package`)
            assertTrue("a Custom Tab carries the session extra", intent.hasExtra("android.support.customtabs.extra.SESSION"))
            assertNull("opening a policy page starts no key setup session", BrowserPanel.session)
        } finally {
            BrowserPanel.resetForTest()
        }
    }
}
