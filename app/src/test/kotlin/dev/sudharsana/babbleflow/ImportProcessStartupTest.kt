package dev.sudharsana.babbleflow

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The processes that parse untrusted files or hold native models must not run the app's startup sweeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportProcessStartupTest {
    private class AppIn(val name: String) : BabbleFlowApplication() { override fun processNameOf() = name }

    private fun start(name: String): Pair<BabbleFlowApplication, File> {
        val base = RuntimeEnvironment.getApplication()
        // Robolectric already started the real application: its startup sweep runs on a thread and would delete the folder made below. Let it end first.
        (base as? BabbleFlowApplication)?.newestStampThread?.join(10_000)
        val app = AppIn(name)
        Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }.invoke(app, base)
        val private = File(base.cacheDir, "private-voice-live").apply { mkdirs(); File(this, "x").writeText("y") }
        app.onCreate()
        app.newestStampThread?.join(5_000)
        return app to private
    }

    @Test fun `the import process runs no startup work and leaves a private take alone`() {
        val (app, private) = start("${RuntimeEnvironment.getApplication().packageName}:import")
        assertNull("no stamp thread", app.newestStampThread)
        assertTrue("the private take folder is still there", private.exists())
    }

    @Test fun `the speaker and polish processes run none either`() {
        for (suffix in listOf(":speaker", ":polish")) {
            val (app, private) = start("${RuntimeEnvironment.getApplication().packageName}$suffix")
            assertNull(suffix, app.newestStampThread); assertTrue(suffix, private.exists())
        }
    }

    @Test fun `the main process still does its startup work`() {
        val (app, private) = start(RuntimeEnvironment.getApplication().packageName)
        assertNotNull(app.newestStampThread)
        assertFalse("stale private take folders are swept in the main process", private.exists())
    }
}
