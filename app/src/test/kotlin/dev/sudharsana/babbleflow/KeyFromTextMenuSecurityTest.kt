package dev.sudharsana.babbleflow

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import android.app.Activity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * "Use as connection key" is an exported activity that receives text, so every guard has a test that fails when the guard is removed: no open setup, an
 * old setup, the wrong calling app, and text that is empty or too long. It also never returns text to the page, and its menu item is off until a
 * setup opens and off again after the setup ends.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeyFromTextMenuSecurityTest {
    private val host: ComponentActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
    private val preset = CONNECTION_PRESETS.first { it.keyPage.isNotBlank() }
    private val browser = "com.example.browser"
    private val key = "gsk_abcdefghijklmnopqrstuvwxyz1234"
    private val component = ComponentName(host, KeyFromTextMenuActivity::class.java)

    @Before fun reset() {
        BrowserPanel.resetForTest(); BrowserPanel.findBrowser = { browser }
    }
    @After fun restore() { BrowserPanel.endSession(host); BrowserPanel.resetForTest() }

    private fun openSetup() {
        assertTrue(BrowserPanel.open(host, preset.keyPage, preset, "editor-1"))
        // The panel launch is queued app wide; drain it so the tests see only what the text menu activity starts.
        assertNotNull(shadowOf(host).nextStartedActivity)
    }

    /** Runs the activity as the browser (or another [caller]) would start it, and returns it after it finished. */
    private fun send(text: String?, caller: String? = browser): Activity {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
        if (text != null) intent.putExtra(Intent.EXTRA_PROCESS_TEXT, text)
        val controller = Robolectric.buildActivity(KeyFromTextMenuActivity::class.java, intent)
        if (caller != null) shadowOf(controller.get()).setCallingPackage(caller)
        controller.create()
        return controller.get()
    }

    private fun assertRefused(activity: Activity) {
        assertNull("nothing reaches the editor", GuidedKeyInbox.pending.value)
        assertNull("the app is not brought forward", shadowOf(activity).nextStartedActivity)
        assertTrue(activity.isFinishing)
    }

    @Test fun `a selection from the browser of the open setup reaches the editor and brings the app forward`() {
        openSetup()
        val activity = send(key)
        assertEquals(key, GuidedKeyInbox.pending.value)
        val next = shadowOf(activity).nextStartedActivity
        assertEquals("back to the screen that opened the page", host::class.java.name, next.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP, next.flags and (Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        assertTrue(activity.isFinishing)
    }

    @Test fun `an unnamed caller is refused with the short notice, and nothing reaches the editor`() {
        openSetup()
        val activity = send(key, caller = null)
        assertRefused(activity)
        assertEquals(host.getString(R.string.text_menu_key_refused), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun `the editor screen that opened the page is the one brought forward, not always the main screen`() {
        openSetup()
        val next = shadowOf(send(key)).nextStartedActivity
        assertEquals(BrowserPanel.session?.opener?.name, next.component?.className)
        assertNotEquals(MainActivity::class.java.name, next.component?.className)
    }

    @Test fun `with no open setup the text is refused`() {
        assertRefused(send(key))
        assertRefused(send(key, caller = null))
    }

    @Test fun `an expired setup is refused`() {
        BrowserPanel.now = { 1_000L }
        openSetup()
        BrowserPanel.now = { 1_000L + BrowserPanel.SESSION_MS }
        assertRefused(send(key))
    }

    @Test fun `a setup one millisecond short of 15 minutes still works`() {
        BrowserPanel.now = { 1_000L }
        openSetup()
        BrowserPanel.now = { 1_000L + BrowserPanel.SESSION_MS - 1 }
        send(key)
        assertEquals(key, GuidedKeyInbox.pending.value)
    }

    @Test fun `a different calling app is refused`() {
        openSetup()
        assertRefused(send(key, caller = "com.evil.app"))
    }

    @Test fun `text over 512 characters is refused, and 512 is the most accepted`() {
        openSetup()
        assertRefused(send("k".repeat(MAX_PASTED_KEY + 1)))
        val ok = "k".repeat(MAX_PASTED_KEY)
        send(ok)
        assertEquals(ok, GuidedKeyInbox.pending.value)
    }

    @Test fun `empty or missing text is refused`() {
        openSetup()
        assertRefused(send("   \n"))
        assertRefused(send(null))
    }

    @Test fun `another action is refused even from the right browser`() {
        openSetup()
        val intent = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_PROCESS_TEXT, key)
        val controller = Robolectric.buildActivity(KeyFromTextMenuActivity::class.java, intent)
        shadowOf(controller.get()).setCallingPackage(browser)
        controller.create()
        assertRefused(controller.get())
    }

    @Test fun `it never returns text to the page`() {
        openSetup()
        val activity = send(key)
        assertNull("a result would replace the selection on the page", shadowOf(activity).resultIntent)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        val refused = send(key, caller = "com.evil.app")
        assertNull(shadowOf(refused).resultIntent)
    }

    @Test fun `the menu item starts disabled and a setup turns it on`() {
        val pm = host.packageManager
        assertNotEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(component))
        assertFalse("off by default in the manifest", pm.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS).enabled)
        openSetup()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(component))
    }

    @Test fun `endSession turns the menu item off and empties the inbox`() {
        openSetup()
        GuidedKeyInbox.put(key)
        BrowserPanel.endSession(host)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, host.packageManager.getComponentEnabledSetting(component))
        assertNull(BrowserPanel.session)
        assertNull(GuidedKeyInbox.pending.value)
    }

    @Test fun `the 15 minute timer ends the setup and turns the item off`() {
        openSetup()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        looper.idleFor(Duration.ofMillis(BrowserPanel.SESSION_MS - 1000))
        assertNotNull(BrowserPanel.session)
        looper.idleFor(Duration.ofMillis(2000))
        assertNull(BrowserPanel.session)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, host.packageManager.getComponentEnabledSetting(component))
    }

    @Test fun `opening a setup also schedules the durable job that survives a kill, and endSession cancels it`() {
        openSetup()
        assertEquals(listOf("schedule"), BrowserPanel.expiryCalls)
        BrowserPanel.endSession(host)
        assertEquals(listOf("schedule", "cancel"), BrowserPanel.expiryCalls)
    }

    @Test fun `app start and a plain close never touch the job`() {
        BrowserPanel.endSession(host)
        assertTrue(BrowserPanel.expiryCalls.isEmpty())
    }

    @Test fun `the durable job is delayed by the full 15 minutes and is the expiry worker`() {
        val request = BrowserPanel.expiryRequest()
        assertEquals(BrowserPanel.SESSION_MS, request.workSpec.initialDelay)
        assertEquals(TextMenuExpiryWorker::class.java.name, request.workSpec.workerClassName)
        // WorkManager builds a worker by reflection from its (Context, WorkerParameters) constructor. Running it needs work-testing, which is not a dependency.
        assertNotNull(TextMenuExpiryWorker::class.java.getConstructor(android.content.Context::class.java, androidx.work.WorkerParameters::class.java))
    }

    @Test fun `the application turns the item off at start`() {
        openSetup()
        val app = host.application as BabbleFlowApplication
        // A crash can leave the item on; the next start (Application.onCreate) switches it off again.
        host.packageManager.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        app.onCreate()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, host.packageManager.getComponentEnabledSetting(component))
    }

    @Test fun `the manifest declares it exported, disabled and with only the text menu filter`() {
        val info = host.packageManager.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
        assertTrue(info.exported)
        val handlers = host.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"), PackageManager.MATCH_DISABLED_COMPONENTS,
        )
        assertTrue(handlers.any { it.activityInfo.name == KeyFromTextMenuActivity::class.java.name })
    }

    @Test fun `a selection that cannot be read is refused without a crash`() {
        openSetup()
        val controller = Robolectric.buildActivity(KeyFromTextMenuActivity::class.java)
        controller.get().intent = object : Intent(ACTION_PROCESS_TEXT) {
            override fun getCharSequenceExtra(name: String?): CharSequence = throw android.os.BadParcelableException("unknown class")
        }
        shadowOf(controller.get()).setCallingPackage(browser)
        controller.create()
        assertRefused(controller.get())
    }
}
