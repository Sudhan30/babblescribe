package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "Language 2 after Language 1" (design language-toggle section 8): the queue pref and what starts when. No network: the starter is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelDownloaderQueueTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val started = mutableListOf<String>()
    private val en = ModelFixtures.model(ModelFixtures.PARAKEET_110M)
    private val ta = ModelFixtures.model(ModelFixtures.INDIC_TA)

    @Before fun setUp() {
        app.appPrefs().edit().clear().commit(); ModelFixtures.clear(app)
        ModelDownloader.queueStarter = { _, m -> started += m.archive; true }
    }
    @After fun tearDown() {
        ModelDownloader.queueStarter = { c, m -> ModelDownloader.download(c, m) }
        ModelDownloader.clearQueued(app); ModelFixtures.clear(app)
    }

    @Test fun `Language 1 starts now and Language 2 is only queued`() {
        assertTrue(ModelDownloader.downloadInOrder(app, en, ta))
        assertEquals(listOf(en.archive), started)
        assertEquals(en.archive to ta.archive, ModelDownloader.queued(app))
        assertEquals("${en.archive}|${ta.archive}", app.appPrefs().getString(ModelDownloader.QUEUED_KEY, null))
    }

    @Test fun `when Language 1 finishes the queued Language 2 starts, once, and the queue is cleared`() {
        ModelDownloader.downloadInOrder(app, en, ta); started.clear()
        ModelDownloader.startQueuedAfter(app, ta)            // another model finishing starts nothing
        assertEquals(emptyList<String>(), started)
        ModelDownloader.startQueuedAfter(app, en)
        assertEquals(listOf(ta.archive), started); assertNull(ModelDownloader.queued(app))
        ModelDownloader.startQueuedAfter(app, en)
        assertEquals("never twice", listOf(ta.archive), started)
    }

    @Test fun `the queue lives in a preference, so it survives a restart that resumes only Language 1`() {
        ModelDownloader.downloadInOrder(app, en, ta); started.clear()
        // A new process reads the same preference; resumePending touches only the pending Language 1.
        assertEquals(en.archive to ta.archive, ModelDownloader.queued(app))
        ModelDownloader.startQueuedAfter(app, en)
        assertEquals(listOf(ta.archive), started)
    }

    @Test fun `Language 1 already installed starts Language 2 at once`() {
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        assertTrue(ModelDownloader.downloadInOrder(app, en, ta))
        assertEquals(listOf(ta.archive), started); assertNull(ModelDownloader.queued(app))
    }

    @Test fun `Language 2 already installed or the same model queues nothing`() {
        ModelFixtures.install(app, ModelFixtures.INDIC_TA)
        ModelDownloader.downloadInOrder(app, en, ta)
        assertEquals(listOf(en.archive), started); assertNull(ModelDownloader.queued(app))
        started.clear()
        ModelDownloader.downloadInOrder(app, en, en)
        assertNull(ModelDownloader.queued(app)); assertEquals(listOf(en.archive), started)
        started.clear()
        ModelDownloader.downloadInOrder(app, en, null)
        assertNull(ModelDownloader.queued(app))
    }

    @Test fun `cancelling Language 1 drops the queued Language 2`() {
        ModelDownloader.downloadInOrder(app, en, ta)
        ModelDownloader.cancel(en, app)
        assertNull(ModelDownloader.queued(app))
        started.clear(); ModelDownloader.startQueuedAfter(app, en)
        assertEquals(emptyList<String>(), started)
    }

    @Test fun `cancelling an unrelated model keeps the queue`() {
        ModelDownloader.downloadInOrder(app, en, ta)
        ModelDownloader.cancel(ModelFixtures.model(ModelFixtures.WHISPER_BASE), app)
        assertNotNull(ModelDownloader.queued(app))
    }

    @Test fun `a malformed queue value reads as no queue`() {
        for (bad in listOf("", "a", "a|", "|b", "a|b|c")) {
            app.appPrefs().edit().putString(ModelDownloader.QUEUED_KEY, bad).commit()
            assertNull(bad, ModelDownloader.queued(app))
        }
        app.appPrefs().edit().putString(ModelDownloader.QUEUED_KEY, "no-such-a|no-such-b").commit()
        started.clear(); ModelDownloader.startQueuedAfter(app, en); assertEquals(emptyList<String>(), started)
    }

    private fun run(model: Model, files: List<ModelFile>? = null): DownloadState {
        val done = java.util.concurrent.CountDownLatch(1); var last: DownloadState? = null
        ModelDownloader.startDownload(app, model, "unused", files = files ?: model.files, networkAttempts = 1,
            onState = { last = it; if (it is DownloadState.Done || it is DownloadState.Error) done.countDown() })
        assertTrue("download did not end", done.await(30, java.util.concurrent.TimeUnit.SECONDS))
        return last!!
    }

    @Test fun `an already installed Language 1 found on resume still starts the queued Language 2`() {
        ModelDownloader.downloadInOrder(app, en, ta); started.clear()
        ModelFixtures.install(app, ModelFixtures.PARAKEET_110M)
        assertTrue(run(en) is DownloadState.Done)
        waitFor("Language 2 to start") { started.isNotEmpty() }
        assertEquals(listOf(ta.archive), started); assertNull(ModelDownloader.queued(app))
    }

    private fun waitFor(what: String, test: () -> Boolean) = awaitTrue(what, seen = { "started=$started queued=${ModelDownloader.queued(app)}" }, condition = test)

    @Test fun `Language 1 ending in an error drops the queued Language 2`() {
        ModelDownloader.downloadInOrder(app, en, ta); started.clear()
        val bad = listOf(ModelFile("model.onnx", "http://127.0.0.1:1/model.onnx", "0".repeat(64), 10))
        assertTrue(run(en, bad) is DownloadState.Error)
        waitFor("the queue to be dropped") { ModelDownloader.queued(app) == null }
        assertNull(ModelDownloader.queued(app)); assertEquals(emptyList<String>(), started)
    }
}
