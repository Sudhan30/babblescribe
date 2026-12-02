package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import androidx.annotation.VisibleForTesting
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One guided connection setup in progress: which editor asked for a web page, for which provider, in which browser, and when. Held in memory only
 * (guided connect design, section 2). It holds no key, no address and nothing the user typed.
 */
internal data class GuidedSession(val editorId: String, val presetTitle: String, val browserPackage: String, val openedAt: Long, val opener: Class<out Activity>)

/**
 * The one way a web page opens in this app: in the browser panel (a Custom Tab) over the app, never in a WebView and never in a separate browser app
 * (ADR 0013). The panel keeps the user's existing sign ins, because it is not a private tab, and it runs in this app's task, so closing it returns
 * to the screen the user came from.
 */
internal object BrowserPanel {
    /**
     * The durable expiry job. Replaced in tests: a real WorkManager job enqueued by a test keeps running on a WorkManager thread after the test's
     * Robolectric environment is gone, and its failure then surfaces in an unrelated later test.
     */
    @VisibleForTesting internal var scheduleExpiry: (Context) -> Unit = { WorkManager.getInstance(it).enqueueUniqueWork(EXPIRY_WORK, ExistingWorkPolicy.REPLACE, expiryRequest()) }
    @VisibleForTesting internal var cancelExpiry: (Context) -> Unit = { WorkManager.getInstance(it).cancelUniqueWork(EXPIRY_WORK) }

    /** The one time job that ends a setup after [SESSION_MS] even when the app was asleep or killed. */
    @VisibleForTesting internal fun expiryRequest() = OneTimeWorkRequestBuilder<TextMenuExpiryWorker>().setInitialDelay(SESSION_MS, TimeUnit.MILLISECONDS).build()

    /** The open setup, if any. Only [open] and [endSession] change it; nothing writes it to disk. */
    @Volatile var session: GuidedSession? = null
        private set

    /** The browser that offers the panel, or null. Replaced in tests: the real answer depends on the browsers installed. */
    @VisibleForTesting internal var findBrowser: (Context) -> String? = ::installedBrowser

    /** The clock, replaced in tests. Elapsed realtime, so a change of the wall clock cannot stretch the 15 minutes. */
    @VisibleForTesting internal var now: () -> Long = SystemClock::elapsedRealtime

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var expiry: Runnable? = null

    /** What the test stand ins for the expiry job were asked, in order. */
    @VisibleForTesting internal val expiryCalls = mutableListOf<String>()

    /** True once this process enqueued the durable expiry job. Only then does [endSession] touch WorkManager, so app start and a plain editor close never do. */
    private var workScheduled = false

    /** The activity behind "Use as connection key" in the text menu. It is off in the manifest and is on only while a [GuidedSession] is open. */
    private fun textMenu(context: Context) = ComponentName(context, KeyFromTextMenuActivity::class.java)

    private fun setTextMenu(context: Context, on: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            textMenu(context),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }

    /** The open setup while it is younger than [SESSION_MS], else null. The text menu activity asks this, so it cannot outlive the timer by a missed message. */
    fun activeSession(): GuidedSession? = session?.takeIf { now() - it.openedAt in 0 until SESSION_MS }

    private fun installedBrowser(context: Context): String? = CustomTabsClient.getPackageName(context, null)

    /** Puts the seams and the open setup back to their real values. */
    @VisibleForTesting internal fun resetForTest() {
        findBrowser = ::installedBrowser
        // Tests never touch the real WorkManager (see [scheduleExpiry]); the tests of the job itself call [expiryRequest] and read these calls.
        scheduleExpiry = { expiryCalls += "schedule" }
        cancelExpiry = { expiryCalls += "cancel" }
        expiryCalls.clear()
        now = SystemClock::elapsedRealtime
        session = null
        GuidedKeyInbox.clear()
        OpenRouterSignIn.clear()
        expiry?.let(handler::removeCallbacks)
        expiry = null
        workScheduled = false
    }

    /** True when some browser on this phone offers the panel. Needs the one manifest `<queries>` entry (ADR 0013). */
    fun available(context: Context): Boolean = findBrowser(context) != null

    /**
     * Opens [url] in the panel. Only https on a host from the preset key pages (or babblescribe.com, for the privacy page) opens, with no user info:
     * a key page comes from the preset table and never from what the user typed.
     * Returns false, and opens nothing, when no browser offers the panel or [url] is not https. It never falls back to the full browser app.
     * With a [preset] and [editorId] it also records the [GuidedSession].
     */
    fun open(activity: Activity, url: String, preset: ConnectionPreset? = null, editorId: String = "", textMenu: Boolean = true): Boolean {
        if (!isAllowed(url)) return false
        val browser = findBrowser(activity) ?: return false
        val colors = CustomTabColorSchemeParams.Builder().setToolbarColor(TOOLBAR_COLOR).build()
        val tab = CustomTabsIntent.Builder()
            .setDefaultColorSchemeParams(colors)
            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            .setUrlBarHidingEnabled(false)
            .build()
        // Naming the package keeps Android from handing the page to some other browser app.
        tab.intent.setPackage(browser)
        try {
            tab.launchUrl(activity, Uri.parse(url))
        } catch (_: ActivityNotFoundException) {
            return false
        }
        if (preset != null) beginSession(activity, preset, editorId, browser, textMenu)
        return true
    }

    /**
     * Records the open setup and starts its 15 minute timer. [textMenu] false is for Sign in with OpenRouter, which needs no text menu item: the key
     * comes back through the sign in return, not through selected text.
     */
    internal fun beginSession(activity: Activity, preset: ConnectionPreset, editorId: String, browser: String, textMenu: Boolean = true) {
        session = GuidedSession(editorId, preset.title, browser, now(), activity::class.java)
        if (textMenu) setTextMenu(activity, true)
        val app = activity.applicationContext
        expiry?.let(handler::removeCallbacks)
        expiry = Runnable { endSession(app) }.also { handler.postDelayed(it, SESSION_MS) }
        // The handler does not survive sleep or a kill, so a durable job switches the item off as well. App start does it too.
        workScheduled = true
        runCatching { scheduleExpiry(app) }
    }

    /** Hosts a page may open from: every preset's key page, and the site that serves the privacy page. */
    private val allowedHosts: Set<String> get() =
        CONNECTION_PRESETS.mapNotNull { it.keyPage.takeIf(String::isNotBlank)?.toHttpUrlOrNull()?.host }.toSet() + "babblescribe.com"

    @VisibleForTesting internal fun isAllowed(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty() && parsed.host in allowedHosts
    }

    /**
     * Forgets the open setup, empties [GuidedKeyInbox] and turns the text menu item off. Called on Save, when the editor closes, when the 15 minutes
     * are up and at every app start.
     */
    fun endSession(context: Context) {
        session = null
        GuidedKeyInbox.clear()
        OpenRouterSignIn.clear()
        expiry?.let(handler::removeCallbacks)
        expiry = null
        // An old job that outlives a kill is harmless: it only switches the item off, and a new session replaces it.
        if (workScheduled) {
            workScheduled = false
            runCatching { cancelExpiry(context.applicationContext) }
        }
        setTextMenu(context, false)
    }

    /** The name of the durable job that ends the setup after [SESSION_MS]. */
    const val EXPIRY_WORK = "guided-text-menu-expiry"

    /** How long a setup stays open: 15 minutes. */
    const val SESSION_MS = 15 * 60 * 1000L

    /** The accent colour of the app, so the panel's toolbar matches the screen it opened over. */
    private const val TOOLBAR_COLOR = 0xFF156B60.toInt()
}

/** Ends a guided setup when its 15 minutes are up, even if the app was asleep or killed in between: it removes "Use as connection key" from the text menu. */
class TextMenuExpiryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        BrowserPanel.endSession(applicationContext)
        return Result.success()
    }
}
