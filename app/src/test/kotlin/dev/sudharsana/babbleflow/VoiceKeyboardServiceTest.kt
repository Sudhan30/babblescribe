package dev.sudharsana.babbleflow

import android.content.pm.PackageManager
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceKeyboardServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun `owners are attached to the view so Compose can host`() {
        val view = View(app)
        val service = Robolectric.buildService(VoiceKeyboardService::class.java).create().get()
        attachOwners(view, service)
        assertSame(service, view.findViewTreeLifecycleOwner())
        assertSame(service, view.findViewTreeSavedStateRegistryOwner())
        assertSame(service, view.findViewTreeViewModelStoreOwner())
        service.onDestroy()
    }

    @Test fun `the input view is a ComposeView with owners and a password field blocks the panel`() {
        val service = Robolectric.buildService(VoiceKeyboardService::class.java).create().get()
        val view = service.onCreateInputView()
        assertTrue(view is ComposeView)
        assertNotNull(view.findViewTreeLifecycleOwner())
        assertNotNull(view.findViewTreeSavedStateRegistryOwner())
        assertFalse(service.onEvaluateFullscreenMode())
        val password = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            packageName = "com.example.app"
        }
        service.session.onStartInput(password, false)
        assertEquals(PanelMode.BLOCKED, service.session.ui.value.mode)
        assertEquals(StatusId.PASSWORD, service.session.ui.value.status)
        service.session.onStartInput(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT; packageName = "com.example.app" }, false)
        assertNotEquals(StatusId.PASSWORD, service.session.ui.value.status)
        service.onDestroy()
    }

    @Test fun `a recording marked for deletion is not reported as kept`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore.createForTest(java.io.File(app.cacheDir, "kb-${java.util.UUID.randomUUID()}"), AesHistoryCipher { key })
        val service = Robolectric.buildService(VoiceKeyboardService::class.java).create().get()
        try {
            val host = VoiceKeyboardService::class.java.getDeclaredField("host").apply { isAccessible = true }.get(service) as KeyboardHost
            store.create("a", 16000); store.modify("a") { it.copy(status = "saved") }
            assertTrue(host.audioKept("a"))
            store.modify("a") { it.copy(status = VoiceRecording.DISCARDED) }
            assertFalse(host.audioKept("a"))
            assertFalse(host.audioKept("missing"))
        } finally { service.onDestroy(); VoiceRecordingStore.resetForTest() }
    }

    @Test fun `showing the panel hides the floating bubble flag and destroying clears it`() {
        val service = Robolectric.buildService(VoiceKeyboardService::class.java).create().get()
        service.onCreateInputView()
        VoiceKeyboardPresence.show(true)
        assertTrue(VoiceKeyboardPresence.showing)
        service.onDestroy()
        assertFalse(VoiceKeyboardPresence.showing)
        assertNull(VoiceKeyboardPresence.ownedSession)
    }

    @Test fun `manifest declares a guarded input method and an unexported permission activity`() {
        val pm = app.packageManager
        val service = pm.getServiceInfo(android.content.ComponentName(app, VoiceKeyboardService::class.java), PackageManager.GET_META_DATA)
        assertEquals("android.permission.BIND_INPUT_METHOD", service.permission)
        assertTrue(service.exported)
        assertFalse(service.directBootAware)
        assertNotNull(service.metaData.getInt("android.view.im").takeIf { it != 0 })
        val activity = pm.getActivityInfo(android.content.ComponentName(app, MicPermissionActivity::class.java), 0)
        assertFalse(activity.exported)
    }

    @Test fun `the not downloaded marker starts the app on Models for that language, with nothing else`() {
        val service = Robolectric.buildService(VoiceKeyboardService::class.java).create().get()
        service.session.openModels("ta")
        val started = org.robolectric.Shadows.shadowOf(service).nextStartedActivity
        assertEquals(MainActivity::class.java.name, started.component!!.className)
        assertEquals("models", started.getStringExtra("screen")); assertEquals("ta", started.getStringExtra("language"))
        assertEquals(setOf("screen", "language"), started.extras!!.keySet())
        service.session.openModels("not-a-code")
        assertNull(org.robolectric.Shadows.shadowOf(service).nextStartedActivity)
        service.onDestroy()
    }
}
