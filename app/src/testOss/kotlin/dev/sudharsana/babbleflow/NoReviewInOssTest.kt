package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The GitHub build has no rating prompt: no library, no counting, nothing stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoReviewInOssTest {
    @Test fun `the Play review library is not on the oss classpath`() {
        try { Class.forName("com.google.android.play.core.review.ReviewManagerFactory"); fail("review library present in oss") }
        catch (_: ClassNotFoundException) { }
    }

    @Test fun `the oss prompt stores nothing`() {
        val app = RuntimeEnvironment.getApplication()
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().commit()
        val before = app.appPrefs().all.toMap()
        val prompt = flavorReviewPrompt()
        repeat(30) { prompt.dictationFinished(app, true, false) }
        prompt.dictationFailed(app)
        assertTrue(app.appPrefs().all.none { it.key.startsWith("review_") })
        assertEquals("nothing was written at all", before, app.appPrefs().all.toMap())
    }

    @Test fun `the oss build has no rating row string`() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(0, app.resources.getIdentifier("settings_more_rate_title", "string", app.packageName))
    }
}
