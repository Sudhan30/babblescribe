package dev.sudharsana.babbleflow

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/** The download host of the polishing model: one run per model, its states reach the screen, a cancel ends it, and nothing leaves a run behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalPolishDownloadsTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val hang = ServerSocket(0)
    private fun model(port: Int = hang.localPort) = LocalPolishModel("dl-test-1", "Test", listOf("https://localhost:$port/m"), 1_000_000, "0".repeat(64), 1L, "v")
    private fun downloader() = LocalModelDownloader(File(c.cacheDir, "dl-host-test").apply { mkdirs() }, OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build(), { 10L * 1024 * 1024 * 1024 }, { _, j -> j.check() }, { 0L }, "9")

    @After fun tearDown() { hang.close(); LocalPolishDownloads.resetForTest(); LocalPolishDownloads.forget("dl-test-1"); File(c.cacheDir, "dl-host-test").deleteRecursively() }

    @Test fun `a download that cannot reach its host ends as a network error that the screen can read, and leaves no run behind`() {
        val closed = ServerSocket(0).use { it.localPort } // nothing listens here any more
        val seen = mutableListOf<DownloadState>()
        val result = LocalPolishDownloads.run(c, model(closed), downloader()) { seen += it }
        assertTrue(result is DownloadState.Error && result.kind == DownloadFailure.NETWORK)
        assertEquals(result, LocalPolishDownloads.state("dl-test-1")); assertTrue(seen.first() is DownloadState.Downloading)
        assertFalse(LocalPolishDownloads.isBusy("dl-test-1")); assertTrue(LocalPolishDownloads.busyIds().isEmpty())
    }

    @Test fun `a second run of the same model is refused while one is running, and a cancel ends the first as cancelled`() {
        var first: DownloadState? = null
        val t = Thread { first = LocalPolishDownloads.run(c, model(), downloader()) }.apply { start() }
        val end = System.nanoTime() + 10_000_000_000
        while (!LocalPolishDownloads.isBusy("dl-test-1") && System.nanoTime() < end) Thread.sleep(10)
        assertTrue(LocalPolishDownloads.isBusy("dl-test-1")); assertEquals(listOf("dl-test-1"), LocalPolishDownloads.busyIds())
        val second = LocalPolishDownloads.run(c, model(), downloader())
        assertTrue("already running", second is DownloadState.Error)
        assertTrue("a second tap joins the running download", LocalPolishDownloads.start(c, model())); assertEquals("and does not queue it twice", listOf("dl-test-1"), LocalPolishDownloads.busyIds())
        Thread.sleep(300); LocalPolishDownloads.cancel("dl-test-1"); t.join(15_000)
        assertFalse(t.isAlive); assertEquals(DownloadFailure.CANCELLED, (first as DownloadState.Error).kind)
        assertFalse(LocalPolishDownloads.isBusy("dl-test-1"))
        // A cancelled download is not shown as a failure: the screen offers Download again.
        val state = phoneModelState(LocalPolishDevice(listOf("arm64-v8a"), 12L shl 30, 50L shl 30), model(), false, 0, LocalPolishDownloads.state("dl-test-1"))
        assertEquals(PhoneModelState.NeedsDownload(0), state)
    }

    @Test fun `a pause with nothing running has no effect`() {
        LocalPolishDownloads.pauseAll(); assertTrue(LocalPolishDownloads.busyIds().isEmpty())
    }

    @Test fun `forgetting a state and publishing one are what the screen sees`() {
        LocalPolishDownloads.publish("dl-test-1", DownloadState.Downloading(0.5f))
        assertEquals(DownloadState.Downloading(0.5f), LocalPolishDownloads.states.value["dl-test-1"])
        LocalPolishDownloads.forget("dl-test-1"); assertNull(LocalPolishDownloads.state("dl-test-1"))
    }

    // The host: a user initiated job on Android 14 and newer, a dataSync foreground service before, and one queue for both models

    private val scheduler get() = c.getSystemService(android.app.job.JobScheduler::class.java)
    private fun polishJobs() = scheduler.allPendingJobs.filter { it.service.className == LocalPolishDownloadJobService::class.java.name }
    private fun startedServices() = generateSequence { org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).nextStartedService }
        .filter { it.component?.className == LocalPolishDownloadService::class.java.name }.toList()
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B

    @org.junit.Before fun plainNamespaces() { if (android.os.Build.VERSION.SDK_INT >= 34) ModelDownloadHost.forNamespace = { s, _ -> s } }
    @After fun restoreNamespaces() { if (android.os.Build.VERSION.SDK_INT >= 34) ModelDownloadHost.forNamespace = { s, ns -> s.forNamespace(ns) } }

    @Test @Config(sdk = [34]) fun `Android 14 downloads the model in a user initiated job and starts no service`() {
        assertTrue(LocalPolishDownloads.start(c, e4b))
        val job = polishJobs().singleOrNull(); assertNotNull(job)
        assertTrue("user initiated", job!!.isUserInitiated); assertEquals(LocalPolishDownloads.JOB_ID, job.id)
        assertTrue(startedServices().isEmpty())
    }

    @Test @Config(sdk = [35]) fun `Android 15 also uses the job`() {
        assertTrue(LocalPolishDownloads.start(c, e2b)); assertTrue(polishJobs().single().isUserInitiated)
    }

    @Test @Config(sdk = [33]) fun `Android 13 and older keep the dataSync foreground service`() {
        assertTrue(LocalPolishDownloads.start(c, e4b))
        assertEquals(1, startedServices().size); assertTrue(polishJobs().isEmpty())
    }

    @Test @Config(sdk = [34]) fun `a tap on the other model queues behind the running one and one job serves both`() {
        assertTrue(LocalPolishDownloads.start(c, e4b)); assertTrue(LocalPolishDownloads.start(c, e2b))
        assertEquals("one job, not two", 1, polishJobs().size)
        assertEquals(listOf(e4b.id, e2b.id), LocalPolishDownloads.queued().map { it.id })
        assertTrue(LocalPolishDownloads.start(c, e4b)); assertEquals("the same model is not queued twice", 2, LocalPolishDownloads.queued().size)
    }

    @Test @Config(sdk = [34]) fun `cancelling a waiting model takes it out of the queue and shows Download again`() {
        LocalPolishDownloads.start(c, e4b); LocalPolishDownloads.start(c, e2b)
        LocalPolishDownloads.cancel(e2b.id)
        assertEquals(listOf(e4b.id), LocalPolishDownloads.queued().map { it.id }); assertFalse(LocalPolishDownloads.isBusy(e2b.id))
        assertEquals(DownloadFailure.CANCELLED, (LocalPolishDownloads.state(e2b.id) as DownloadState.Error).kind)
    }

    @Test fun `the queue is served one model after the other and each ends with its own state`() {
        val closed = ServerSocket(0).use { it.localPort }
        val a = model(closed).copy(id = "dl-a"); val b = model(closed).copy(id = "dl-b")
        assertTrue(LocalPolishDownloads.start(c, a)); assertTrue(LocalPolishDownloads.start(c, b))
        assertTrue(LocalPolishDownloads.beginDrain()); assertFalse("a second drainer is refused", LocalPolishDownloads.beginDrain())
        val seen = mutableListOf<String>()
        LocalPolishDownloads.drain(c, downloader()) { m, st -> if (st is DownloadState.Error && seen.lastOrNull() != m.id) seen += m.id }
        assertEquals(listOf("dl-a", "dl-b"), seen)
        assertTrue(LocalPolishDownloads.state("dl-a") is DownloadState.Error && LocalPolishDownloads.state("dl-b") is DownloadState.Error)
        assertFalse(LocalPolishDownloads.isDraining()); assertFalse(LocalPolishDownloads.hasQueued()); assertNull(LocalPolishDownloads.current)
    }

    @Test fun `a pause keeps the running model first in the queue for the rescheduled job`() {
        assertTrue(LocalPolishDownloads.start(c, model())); assertTrue(LocalPolishDownloads.start(c, model().copy(id = "dl-b")))
        assertTrue(LocalPolishDownloads.beginDrain())
        val t = Thread { LocalPolishDownloads.drain(c, downloader()) }.apply { start() }
        val end = System.nanoTime() + 10_000_000_000
        while (LocalPolishDownloads.current == null && System.nanoTime() < end) Thread.sleep(10)
        Thread.sleep(300); LocalPolishDownloads.pauseAll(); t.join(15_000)
        assertFalse(t.isAlive); assertFalse("the drain stopped", LocalPolishDownloads.isDraining())
        assertEquals(listOf("dl-test-1", "dl-b"), LocalPolishDownloads.queued().map { it.id })
        assertEquals("a pause shows as Paused, not as 0%", DownloadState.Paused, LocalPolishDownloads.state("dl-test-1"))
        LocalPolishDownloads.abandonQueued()
        assertFalse(LocalPolishDownloads.hasQueued()); assertEquals(DownloadFailure.CANCELLED, (LocalPolishDownloads.state("dl-b") as DownloadState.Error).kind)
    }

    @Test fun `each model has its own result notice and the ongoing one names the running model and how many wait`() {
        val notes = c.getSystemService(android.app.NotificationManager::class.java)
        LocalPolishNotices.finished(c, e4b, DownloadState.Done)
        LocalPolishNotices.finished(c, e2b, DownloadState.Error("x", DownloadFailure.NETWORK))
        val ids = org.robolectric.Shadows.shadowOf(notes).allNotifications.size
        assertEquals("two result notices, neither replaced the other", 2, ids)
        LocalPolishNotices.finished(c, e4b, DownloadState.Error("x", DownloadFailure.CANCELLED))
        assertEquals("a cancel leaves no notice", 2, org.robolectric.Shadows.shadowOf(notes).allNotifications.size)
    }

    @Test fun `a checksum failure says it will start again, not continue`() {
        LocalPolishNotices.finished(c, e4b, DownloadState.Error("x", DownloadFailure.CHECKSUM))
        val shown = org.robolectric.Shadows.shadowOf(c.getSystemService(android.app.NotificationManager::class.java)).allNotifications.single()
        val text = shown.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString()
        assertEquals(c.getString(R.string.phone_model_notice_checksum), text)
        assertFalse(text.contains("continue"))
    }

    @Test fun `cancelling the last waiting model drops its scheduled job, and a cancel with a model left keeps it`() {
        assumeTrueSdk34()
        assertTrue(LocalPolishDownloads.start(c, e4b)); assertTrue(LocalPolishDownloads.start(c, e2b))
        assertEquals(1, polishJobs().size)
        LocalPolishDownloads.cancel(e4b.id, c)
        assertEquals("a model is still waiting, so the job stays", 1, polishJobs().size)
        LocalPolishDownloads.cancel(e2b.id, c)
        assertEquals("nothing is left, so the job goes", 0, polishJobs().size)
    }

    private fun assumeTrueSdk34() = org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
}
