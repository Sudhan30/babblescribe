package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The app stamps the leftover cutoff when it starts, before any new take can exist. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LeftoverCutoffStartTest {
    @Test fun `starting the app stamps the cutoff`() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app is BabbleFlowApplication)
        assertTrue(app.appPrefs().contains(NoteDeletion.CUTOFF_PREF))
        assertTrue(NoteDeletion.cutoff(app) > 0)
    }
}
