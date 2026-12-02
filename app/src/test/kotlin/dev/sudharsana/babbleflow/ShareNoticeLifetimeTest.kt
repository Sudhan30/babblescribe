package dev.sudharsana.babbleflow

import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** W-001 and W-005: the ready notice is on screen before the service can stop, and a cancel posts no failure notice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareNoticeLifetimeTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val manager get() = c.getSystemService(NotificationManager::class.java)
    private fun tags() = manager.activeNotifications.filter { it.id == ShareImportService.READY_ID }.map { it.tag }.toSet()
    private fun job(id: String, state: ShareState, failure: String = "") = ShareJob(id, ShareDestination.NO_CLOUD, "en", 1, state, failure = failure)

    @Before fun setUp() { ShareImportRuntime.resetForTest() }
    @After fun tearDown() { ShareImportRuntime.resetForTest(); TranscriptRepository.resetForTest() }

    @Test fun `a share that completes and then the service is destroyed at once still leaves the ready notice`() {
        val controller = Robolectric.buildService(ShareImportService::class.java).create()
        val service = controller.get()
        manager.createNotificationChannel(android.app.NotificationChannel(ShareImportService.CHANNEL, "x", NotificationManager.IMPORTANCE_DEFAULT))
        // The note exists: a ready notice for a note that is gone is taken down on purpose.
        kotlinx.coroutines.runBlocking { val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val repo = TranscriptRepository.createForTest(c, AesHistoryCipher { key }); repo.save(TranscriptEntry(id = "done-1", text = "hello", source = TranscriptSource.SHARED), repo.policy()) }
        service.onJob(job("done-1", ShareState.DONE))
        controller.destroy()
        assertEquals(setOf("done-1"), tags())
    }

    @Test fun `a cancelled job posts no failure notice and takes its earlier notice away`() {
        val service = Robolectric.buildService(ShareImportService::class.java).create().get()
        manager.createNotificationChannel(android.app.NotificationChannel(ShareImportService.CHANNEL, "x", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify("c1", ShareImportService.READY_ID, NotificationCompat.Builder(c, ShareImportService.CHANNEL).setSmallIcon(R.drawable.ic_mic).build())
        service.onJob(job("c1", ShareState.FAILED, ShareFailure.CANCELLED))
        assertEquals(emptySet<String>(), tags())
    }

    @Test fun `a real failure still posts its notice`() {
        val service = Robolectric.buildService(ShareImportService::class.java).create().get()
        service.onJob(job("f1", ShareState.FAILED, ShareFailure.DECODE_FAILED))
        assertEquals(setOf("f1"), tags())
    }

    @Test fun `a stored cancel survives a restart as CANCELLED and is never retryable`() {
        val j = job("k", ShareState.FAILED, ShareFailure.CANCELLED)
        val back = ShareJob.parse(j.json())!!
        assertEquals(ShareFailure.CANCELLED, back.failure)
        assertFalse(ShareText.canRetry(back)); assertFalse(back.state.runnable)
    }

    @Test fun `a cancel is not counted as trouble in Diagnostics`() {
        ShareTrouble.record(c, ShareFailure.CANCELLED)
        assertEquals(0, ShareTrouble.counts(c)[ShareFailure.CANCELLED] ?: 0)
    }
}
