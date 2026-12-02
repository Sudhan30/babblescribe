package dev.sudharsana.babbleflow

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityRoutingTest {
    @Test fun `a note extra is ignored, so no exported intent can carry a note id`() {
        val intent = Intent().putExtra("screen", Routes.HISTORY).putExtra("note", "7f3a-bc")
        assertEquals(Routes.HISTORY, requestedScreen("home", intent))
        // Nothing in the exported path may reach the in-process handoff: a note extra must leave it empty.
        OpenNote.take();requestedScreen("home", intent);assertNull(OpenNote.take())
        // Library and Recordings no longer exist as places: every old name for them opens Notes.
        for (old in listOf("recordings", "library", "history", "notes")) assertEquals(old, Routes.HISTORY, Routes.resolve(requestedScreen("home", Intent().putExtra("screen", old))))
    }
    @Test fun `a new intent for the screen already showing does not move or rebuild anything`() {
        assertNull(routeChange(Routes.HOME, "home"))
        assertNull(routeChange(Routes.SETTINGS, "settings"))
        assertNull(routeChange(Routes.NOTE, "history"))
        assertNull(routeChange("history", "history"))
        assertEquals(Routes.HISTORY, routeChange(Routes.HOME, "recordings"))
        assertEquals(Routes.HISTORY, routeChange(Routes.HOME, "library"))
        assertNull(routeChange("history", "recordings"))
        assertNull(routeChange(Routes.NOTE, "library"))
        assertEquals(Routes.HISTORY, routeChange(Routes.HOME, "history"))
        assertEquals(Routes.STUDIO, routeChange(Routes.PROVIDERS, "playground"))
    }
    @Test fun `the in-process note handoff is taken once`() {
        OpenNote.request("abc");assertEquals("abc", OpenNote.take());assertNull(OpenNote.take())
    }
    @Test fun `tab two opens settings and the old tab number never reaches another screen`() {
        assertEquals(Routes.SETTINGS, requestedScreen("home", Intent().putExtra("tab", 2)))
        assertEquals(Routes.SETTINGS, requestedScreen("home", Intent().putExtra("tab", 2).putExtra("screen", "bogus")))
        assertEquals(Routes.HOME, requestedScreen("home", Intent().putExtra("tab", 1)))
    }
    @Test fun `a home request moves a running app that sits on another screen, and an empty intent does not`() {
        // G-007: the start screen is "home", so a named home used to be dropped by the activity's own comparison.
        val home = Intent().putExtra("screen", "home")
        assertTrue(shouldNavigate("home", home, requestedScreen("home", home)))
        val tab = Intent().putExtra("tab", 1)
        assertTrue(shouldNavigate("home", tab, requestedScreen("home", tab)))
        val bare = Intent()
        assertFalse(shouldNavigate("home", bare, requestedScreen("home", bare)))
        val settings = Intent().putExtra("screen", "settings")
        assertTrue(shouldNavigate("home", settings, requestedScreen("home", settings)))
        // The voice keyboard settings activity strips extras, so it never moves for "home".
        assertFalse(shouldNavigate("typing", bare, requestedScreen("typing", bare)))
    }
}
