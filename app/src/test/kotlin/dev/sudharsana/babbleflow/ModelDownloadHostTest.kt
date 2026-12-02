package dev.sudharsana.babbleflow

import android.app.job.JobScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Which Android mechanism hosts a model download on each version. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelDownloadHostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    /** Every service the app started so far. Only ours counts: other components (WorkManager, startup) may start or schedule things of their own. */
    private fun startedDownloadServices() =
        generateSequence { shadowOf(app).nextStartedService }.filter { it.component?.className == ModelDownloadService::class.java.name }.toList()
    private fun downloadJobs() = scheduler.allPendingJobs.filter { it.service.className == ModelDownloadJobService::class.java.name }
    private val scheduler get() = app.getSystemService(JobScheduler::class.java)
    private val ours get() = scheduler // Robolectric has no real namespaces; the namespace itself is checked by the recording test
    @org.junit.Before fun plainNamespaces() { if (android.os.Build.VERSION.SDK_INT >= 34) ModelDownloadHost.forNamespace = { s, _ -> s } }
    @org.junit.After fun restoreNamespaces() { if (android.os.Build.VERSION.SDK_INT >= 34) ModelDownloadHost.forNamespace = { s, ns -> s.forNamespace(ns) } }

    @Test @Config(sdk = [34]) fun `Android 14 schedules a user initiated data transfer job`() {
        assertEquals(DownloadHostPath.USER_INITIATED_JOB, ModelDownloadHost.ensureRunning(app))
        val job = ours.getPendingJob(ModelDownloadHost.JOB_ID)
        assertNotNull(job)
        assertTrue(job!!.isUserInitiated)
        assertEquals(android.app.job.JobInfo.NETWORK_TYPE_ANY, job.networkType)
        assertEquals(ModelDownloadJobService::class.java.name, job.service.className)
        assertTrue("no foreground service on the job path", startedDownloadServices().isEmpty())
    }

    @Test @Config(sdk = [35]) fun `Android 15 also uses the job`() {
        assertEquals(DownloadHostPath.USER_INITIATED_JOB, ModelDownloadHost.ensureRunning(app))
        assertNotNull(ours.getPendingJob(ModelDownloadHost.JOB_ID))
    }

    @Test @Config(sdk = [33]) fun `Android 13 starts the dataSync foreground service`() {
        assertEquals(DownloadHostPath.FOREGROUND_SERVICE, ModelDownloadHost.ensureRunning(app))
        assertEquals("the dataSync service was started once", 1, startedDownloadServices().size)
        assertEquals("no download job on the service path", 0, downloadJobs().size)
    }

    @Test @Config(sdk = [30]) fun `Android 11 starts the foreground service`() {
        assertEquals(DownloadHostPath.FOREGROUND_SERVICE, ModelDownloadHost.ensureRunning(app))
        assertEquals("the foreground service was started once", 1, startedDownloadServices().size)
        assertEquals("no download job on the service path", 0, downloadJobs().size)
    }

    @Test @Config(sdk = [34]) fun `the download job is scheduled and cancelled in its own namespace so a WorkManager job id can never collide with it`() {
        // Every scheduler the host touches comes from forNamespace; record the namespaces it asks for.
        val asked = mutableListOf<String>()
        ModelDownloadHost.forNamespace = { real, ns -> asked += ns; real }
        ModelDownloadHost.ensureRunning(app)
        assertEquals(listOf("model_downloads"), asked)
        ModelDownloadHost.cancelScheduled(app)
        assertEquals(listOf("model_downloads", "model_downloads"), asked)
        assertEquals("model_downloads", ModelDownloadHost.JOB_NAMESPACE)
    }

    @Test @Config(sdk = [34]) fun `cancelScheduled drops the job`() {
        ModelDownloadHost.ensureRunning(app)
        ModelDownloadHost.cancelScheduled(app)
        assertNull(ours.getPendingJob(ModelDownloadHost.JOB_ID))
    }

    @Test fun `path choice is by version`() {
        assertEquals(DownloadHostPath.FOREGROUND_SERVICE, ModelDownloadHost.pathFor(33))
        assertEquals(DownloadHostPath.USER_INITIATED_JOB, ModelDownloadHost.pathFor(34))
    }
}
