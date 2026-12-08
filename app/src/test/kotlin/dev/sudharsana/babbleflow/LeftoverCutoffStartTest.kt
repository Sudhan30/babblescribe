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
    // The application stamps the cutoff on a background thread (BabbleFlowApplication.newestStampThread), so the test first waits for that
    // thread to finish. Without the wait it can read the preferences before the thread has written, which fails closed in the app by design.
    @Test fun `starting the app stamps the cutoff`() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app is BabbleFlowApplication)
        assertNotNull("the startup thread ran", (app as BabbleFlowApplication).newestStampThread)
        awaitStartupStamp(app)
        assertTrue(app.appPrefs().contains(NoteDeletion.CUTOFF_PREF))
        assertTrue(NoteDeletion.cutoff(app) > 0)
    }
}
