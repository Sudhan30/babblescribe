package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The other direction: a dark phone with Light chosen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "night")
class AppearanceModeNightTest {
    @get:org.junit.Rule val nightModeReset = NightModeReset()
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun `Light on a dark phone gives the light overlay colours`() {
        val system = OverlayStyle(app, "System")
        val light = OverlayStyle(app, "Light")
        assertTrue(system.dark); assertFalse(light.dark)
        assertNotEquals(system.surface, light.surface)
        assertEquals(system.surface, OverlayStyle(app, "Dark").surface)
    }
}
