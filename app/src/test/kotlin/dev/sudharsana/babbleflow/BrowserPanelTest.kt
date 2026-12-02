package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The browser panel (ADR 0013): offered only when a browser provides it, https only, never the full browser app, and the setup it records holds no secret. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserPanelTest {
    private val activity: ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val preset = CONNECTION_PRESETS.first { it.keyPage.isNotBlank() }

    @Before fun reset() = BrowserPanel.resetForTest()
    @After fun restore() { BrowserPanel.endSession(activity); BrowserPanel.resetForTest() }

    @Test fun `available is false when no browser offers the panel`() {
        // The real lookup under Robolectric: no CustomTabsService resolves.
        assertFalse(BrowserPanel.available(activity))
    }

    @Test fun `available is true when a browser offers the panel`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        assertTrue(BrowserPanel.available(activity))
    }

    @Test fun `open with no panel opens nothing and records nothing`() {
        assertFalse(BrowserPanel.open(activity, preset.keyPage, preset, "editor-1"))
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(BrowserPanel.session)
    }

    @Test fun `open starts the panel in that browser and records the session`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        BrowserPanel.now = { 1234L }
        assertTrue(BrowserPanel.open(activity, preset.keyPage, preset, "editor-1"))
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(preset.keyPage, intent.data.toString())
        assertEquals("com.example.browser", intent.`package`)
        assertEquals(GuidedSession("editor-1", preset.title, "com.example.browser", 1234L, activity::class.java), BrowserPanel.session)
    }

    @Test fun `the panel is not a private tab and never a separate browser app`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        BrowserPanel.open(activity, preset.keyPage, preset, "editor-1")
        val intent = shadowOf(activity).nextStartedActivity
        assertFalse("a private tab would drop the user's provider sign ins", intent.getBooleanExtra("com.google.android.apps.chrome.EXTRA_OPEN_NEW_INCOGNITO_TAB", false))
        assertNotNull("the browser is named, so Android cannot pick another", intent.`package`)
    }

    @Test fun `only https opens`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        for (url in listOf("http://openrouter.ai/keys", "javascript:alert(1)", "intent://x#Intent;end", "file:///etc/hosts", "")) {
            assertFalse(url, BrowserPanel.open(activity, url, preset, "editor-1"))
        }
        assertNull(shadowOf(activity).nextStartedActivity)
        assertNull(BrowserPanel.session)
    }

    @Test fun `only a preset key page host or the privacy page opens`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        for (preset in CONNECTION_PRESETS.filter { it.keyPage.isNotBlank() }) assertTrue(preset.title, BrowserPanel.isAllowed(preset.keyPage))
        assertTrue(BrowserPanel.isAllowed(PolicyLinks.PRIVACY))
        for (url in listOf("https://evil.example/keys", "https://openrouter.ai.evil.example/keys", "https://evil.example/https://openrouter.ai/",
            "https://user@openrouter.ai/settings/keys", "https://user:pw@openrouter.ai/", "https://babblescribe.com.evil.example/privacy/", "https://sub.openrouter.ai/")) {
            assertFalse(url, BrowserPanel.isAllowed(url))
            assertFalse(url, BrowserPanel.open(activity, url, preset, "editor-1"))
        }
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun `opening a page with no preset records no session`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        assertTrue(BrowserPanel.open(activity, PolicyLinks.PRIVACY))
        assertNull(BrowserPanel.session)
    }

    @Test fun `endSession forgets the setup`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        BrowserPanel.open(activity, preset.keyPage, preset, "editor-1")
        assertNotNull(BrowserPanel.session)
        BrowserPanel.endSession(activity)
        assertNull(BrowserPanel.session)
    }

    @Test fun `the session age uses the elapsed realtime clock, not the wall clock`() {
        val real = android.os.SystemClock.elapsedRealtime()
        assertTrue(kotlin.math.abs(BrowserPanel.now() - real) < 5_000)
        assertTrue("the wall clock is far from elapsed realtime", kotlin.math.abs(System.currentTimeMillis() - real) > 5_000)
    }

    @Test fun `the session remembers the screen that opened the page`() {
        BrowserPanel.findBrowser = { "com.example.browser" }
        BrowserPanel.open(activity, preset.keyPage, preset, "editor-1")
        assertEquals(activity::class.java, BrowserPanel.session?.opener)
    }

    @Test fun `a session holds only the editor, the provider, the browser, the time and the opening screen`() {
        val fields = GuidedSession::class.java.declaredFields.filterNot { it.isSynthetic || it.name.startsWith("$") }.map { it.name }.toSet()
        assertEquals(setOf("editorId", "presetTitle", "browserPackage", "openedAt", "opener"), fields)
    }
}
