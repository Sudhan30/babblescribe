package dev.sudharsana.babbleflow

import androidx.appcompat.app.AppCompatDelegate
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The in app Appearance choice reaches the window night mode and the floating mic's colours, not just Compose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "notnight")
class AppearanceModeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @After fun reset() = AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    @Test fun `the choice maps to AppCompat night modes and unknown follows the system`() {
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppearanceMode.nightMode("Dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppearanceMode.nightMode("Light"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppearanceMode.nightMode("System"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, AppearanceMode.nightMode("nonsense"))
    }

    @Test fun `apply sets the app wide mode and reports a change once`() {
        assertTrue(AppearanceMode.apply("Dark"))
        assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
        assertFalse("same choice again changes nothing, so nothing recreates", AppearanceMode.apply("Dark"))
        assertTrue(AppearanceMode.apply("Light"))
    }

    @Test fun `Dark on a light phone gives the dark overlay colours and Light on it gives the light ones`() {
        val system = OverlayStyle(app, "System")
        val dark = OverlayStyle(app, "Dark")
        assertFalse(system.dark); assertTrue(dark.dark)
        assertNotEquals(system.surface, dark.surface)
        assertNotEquals(system.ink, dark.ink)
        assertEquals(system.surface, OverlayStyle(app, "Light").surface)
    }

    @Test fun `System follows the phone`() {
        assertFalse(AppearanceMode.isDark(app, "System"))
        assertTrue(AppearanceMode.isDark(app, "Dark"))
        assertFalse(AppearanceMode.isDark(app, "Light"))
    }
}
