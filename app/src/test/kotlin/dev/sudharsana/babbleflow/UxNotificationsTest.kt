package dev.sudharsana.babbleflow

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Notification taps open the Models screen, timeouts say they paused, and the keyboard's mic denial is never silent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UxNotificationsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val notes get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    private fun screenOf(n: Notification): String? = shadowOf(n.contentIntent).savedIntent.getStringExtra("screen")
    /** The route the app opens when the notification is tapped: the extra goes through MainActivity's own resolution. */
    private fun routeOf(n: Notification): String = Routes.resolve(requestedScreen("home", shadowOf(n.contentIntent).savedIntent))

    @org.junit.After fun restoreRationale() { MicPermissionActivity.rationale = { it.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) } }

    @Test fun `the model download notification opens the Models screen and MainActivity accepts it`() {
        val intent = shadowOf(ModelDownloadHost.openApp(app)).savedIntent
        assertEquals(Routes.MODELS, intent.getStringExtra("screen"))
        assertTrue(Routes.isKnown(intent.getStringExtra("screen")))
        assertEquals(Routes.MODELS, requestedScreen("home", intent))
        // What the app does with the tap: Models itself, with Settings under it, not the Speech step.
        assertEquals(Routes.MODELS, Routes.resolve(requestedScreen("home", intent)))
        assertEquals(listOf(Routes.SETTINGS), Routes.parents(Routes.MODELS))
    }

    @Test fun `the polishing model notices have a tap target that opens Models`() {
        val model = LocalPolishModels.GEMMA_4_E4B
        assertEquals(Routes.MODELS, screenOf(LocalPolishNotices.ongoing(app)))
        assertEquals(Routes.MODELS, routeOf(LocalPolishNotices.ongoing(app)))
        LocalPolishNotices.finished(app, model, DownloadState.Done)
        assertEquals(Routes.MODELS, screenOf(notes.allNotifications.single()))
        assertEquals(Routes.MODELS, routeOf(notes.allNotifications.single()))
    }

    @Test fun `a download service timeout says it paused and a tap opens Models`() {
        val service = Robolectric.buildService(ModelDownloadService::class.java).create().get()
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
        val n = notes.allNotifications.single()
        assertEquals(app.getString(R.string.model_download_paused_text), n.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Routes.MODELS, screenOf(n))
        assertEquals(Routes.MODELS, routeOf(n))
    }

    @Test fun `a polishing download service timeout says it paused and a tap opens Models`() {
        val service = Robolectric.buildService(LocalPolishDownloadService::class.java).create().get()
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
        val n = notes.allNotifications.single { it.extras.getString(Notification.EXTRA_TEXT) == app.getString(R.string.model_download_paused_text) }
        assertEquals(Routes.MODELS, screenOf(n))
        assertEquals(Routes.MODELS, routeOf(n))
    }

    @Test fun `a meeting pass timeout says it paused with no meeting text and a tap opens the meeting`() {
        val service = Robolectric.buildService(MeetingPassService::class.java).create().get()
        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue(shadowOf(service).isStoppedBySelf)
        val n = notes.allNotifications.single { it.extras.getString(Notification.EXTRA_TEXT) == app.getString(R.string.meeting_pass_timeout_text) }
        assertEquals(Routes.MEETING, screenOf(n))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
    }

    private fun micResult(granted: Boolean, asked: Boolean, rationaleBefore: Boolean = false): Pair<Boolean, Intent?> {
        org.robolectric.shadows.ShadowToast.reset()
        app.appPrefs().edit().clear().apply { if (asked) putBoolean("asked_microphone", true) }.commit()
        val controller = Robolectric.buildActivity(MicPermissionActivity::class.java)
        val activity = controller.get()
        MicPermissionActivity.rationale = { rationaleBefore }
        controller.setup()
        MicPermissionActivity.rationale = { false }
        val request = shadowOf(activity).nextStartedActivityForResult
        while (shadowOf(activity).nextStartedActivity != null) { /* drop the permission request itself */ }
        val grant = if (granted) android.content.pm.PackageManager.PERMISSION_GRANTED else android.content.pm.PackageManager.PERMISSION_DENIED
        val data = Intent().putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", arrayOf(Manifest.permission.RECORD_AUDIO))
            .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", intArrayOf(grant))
        shadowOf(activity).receiveResult(request.intent, android.app.Activity.RESULT_OK, data)
        val settings = shadowOf(activity).nextStartedActivity
        return (org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == app.getString(R.string.vk_permission_denied)) to settings
    }

    @Test fun `a denial after the app already asked shows the toast and opens App info`() {
        val (toast, settings) = micResult(granted = false, asked = true)
        assertTrue(toast); assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings?.action)
    }

    @Test fun `markMicAsked is what turns the first keyboard denial after an in-app denial into the toast`() {
        val (silentToast, silentSettings) = micResult(granted = false, asked = false)
        assertFalse("never asked: the old silent path", silentToast); assertNull(silentSettings)
        org.robolectric.shadows.ShadowToast.reset()
        app.appPrefs().edit().clear().commit(); markMicAsked(app)
        assertTrue(app.appPrefs().getBoolean("asked_microphone", false))
    }

    @Test fun `a real second denial with a rationale before it is just a denial, no App info`() {
        val (toast, settings) = micResult(granted = false, asked = true, rationaleBefore = true)
        assertFalse(toast); assertNull(settings)
    }

    private fun stoppedParams(reason: Int): android.app.job.JobParameters {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val p = unsafe.allocateInstance(android.app.job.JobParameters::class.java) as android.app.job.JobParameters
        val f = generateSequence<Class<*>>(p.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }.first { it.name.equals("mStopReason", true) || it.name.equals("stopReason", true) }
        f.isAccessible = true; f.setInt(p, reason)
        return p
    }
    private val systemReason = 4 // STOP_REASON_CONSTRAINT_CONNECTIVITY, one of the system's own

    private fun startBlockedDownload(): java.net.ServerSocket {
        val server = java.net.ServerSocket(0)
        val files = listOf(ModelFile("model.bin", "http://127.0.0.1:${server.localPort}/m", "00", 10L))
        assertTrue(ModelDownloader.startDownload(app, MODEL_CATALOG.first(), "unused", files = files, networkAttempts = 1))
        val end = System.nanoTime() + 5_000_000_000
        while (ModelDownloader.activeModels().isEmpty() && System.nanoTime() < end) Thread.sleep(10)
        return server
    }

    /**
     * Stops the download job once with [reason] while a download really is active. A stop pauses the download, and the worker thread then leaves and
     * removes itself from the downloader on its own schedule, so a second stop on the same download can find none running and post no notice. Each stop
     * therefore gets its own blocked download, and the wait afterwards lets the worker finish before the next one starts.
     */
    private fun stopJobOnce(reason: Int) {
        val server = startBlockedDownload()
        try {
            val job = Robolectric.buildService(ModelDownloadJobService::class.java).create().get()
            job.onStopJob(stoppedParams(reason))
        } finally {
            MODEL_CATALOG.first().let { ModelDownloader.cancel(it, app) }
            val end = System.nanoTime() + 10_000_000_000
            while (ModelDownloader.activeModels().isNotEmpty() && System.nanoTime() < end) Thread.sleep(5)
            assertTrue("the download worker left", ModelDownloader.activeModels().isEmpty())
            server.close()
        }
    }

    @Test @Config(sdk = [34, 35]) fun `a system stop of the download job says it paused, a cancel or a user stop says nothing`() {
        stopJobOnce(1); assertTrue("app cancel", notes.allNotifications.isEmpty())
        stopJobOnce(13); assertTrue("user stop", notes.allNotifications.isEmpty())
        stopJobOnce(systemReason)
        val n = notes.allNotifications.single()
        assertEquals(app.getString(R.string.model_download_paused_text), n.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Routes.MODELS, screenOf(n))
        assertEquals(Routes.MODELS, routeOf(n))
    }
    @Test @Config(sdk = [34, 35]) fun `a system stop of the polishing job posts one paused notice and no stopped notice`() {
        val model = LocalPolishModels.GEMMA_4_E4B
        assertTrue(LocalPolishDownloads.start(app, model))
        val job = Robolectric.buildService(LocalPolishDownloadJobService::class.java).create().get()
        job.onStopJob(stoppedParams(1)); job.onStopJob(stoppedParams(13))
        assertTrue("app cancel and user stop say nothing", notes.allNotifications.isEmpty())
        job.onStopJob(stoppedParams(systemReason))
        val n = notes.allNotifications.single()
        assertEquals(app.getString(R.string.model_download_paused_text), n.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Routes.MODELS, screenOf(n))
        assertEquals(Routes.MODELS, routeOf(n))
        assertNotEquals(app.getString(R.string.phone_model_notice_stopped), n.extras.getString(Notification.EXTRA_TEXT))
        LocalPolishDownloads.abandonQueued()
    }

    @Test fun `no notice id of the polishing and download notices collides with the per model ranges`() {
        assertFalse(LocalPolishNotices.PAUSED_ID in 7400..7663)
        assertFalse(ModelDownloadHost.PAUSED_ID in 7400..7663)
    }
}
