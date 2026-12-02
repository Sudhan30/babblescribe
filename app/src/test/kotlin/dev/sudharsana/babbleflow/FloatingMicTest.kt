package dev.sudharsana.babbleflow

import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class FloatingMicTest {
    private lateinit var service:DictationOverlayService
    @Before fun setup() {
        service=Robolectric.buildService(DictationOverlayService::class.java).create().get()
        service.appPrefs().edit().clear().putBoolean("use_local",false).commit()
    }
    @After fun close() {service.onDestroy()}
    private fun view():View=DictationOverlayService::class.java.getDeclaredField("overlayView").apply {isAccessible=true}.get(service) as View
    private fun connect() {DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply {isAccessible=true}.invoke(service)}
    private fun advance() {shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(450))}
    private fun keyboard(open:Boolean,appPackage:String="com.android.chrome") {
        val root=AccessibilityNodeInfo.obtain().apply {packageName=appPackage;isEditable=true;isFocused=true}
        val app=AccessibilityWindowInfo.obtain().apply {shadowOf(this).setType(AccessibilityWindowInfo.TYPE_APPLICATION);shadowOf(this).setActive(true);shadowOf(this).setRoot(root)}
        val windows=mutableListOf(app)
        if(open)windows+=AccessibilityWindowInfo.obtain().apply {shadowOf(this).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD)}
        shadowOf(service).setWindows(windows);shadowOf(service).setRootInActiveWindow(root)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }
    @Test fun `mic stays hidden without a keyboard even with legacy always-visible preference`() {
        service.appPrefs().edit().putBoolean("floating_mic_always_visible",true).commit()
        connect();keyboard(false);advance()
        assertEquals(View.INVISIBLE,view().visibility)
        assertTrue((view().layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE!=0)
    }
    @Test fun `Chrome search and WhatsApp chat keyboards show the mic and closing them hides it`() {
        connect()
        for(app in listOf("com.android.chrome","com.whatsapp")) {
            keyboard(true,app);advance()
            val view=view();val params=view.layoutParams as WindowManager.LayoutParams
            assertEquals(View.VISIBLE,view.visibility);assertTrue(view.alpha>.1f)
            assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,params.type)
            assertEquals(0,params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE!=0)
            keyboard(false,app);advance()
            assertEquals(View.INVISIBLE,view.visibility)
        }
    }
    @Test fun `a focused editor and stale insets do not keep the mic after Back closes the keyboard`() {
        connect();keyboard(true);advance()
        DictationOverlayService::class.java.getDeclaredMethod("onKeyboardVisibilityChanged",Boolean::class.javaPrimitiveType).apply {isAccessible=true}.invoke(service,true)
        keyboard(false);advance()
        assertEquals(View.INVISIBLE,view().visibility)
    }
    @Test fun `BabbleScribe own keyboard never shows its overlay`() {
        connect();keyboard(true,service.packageName);advance()
        assertEquals(View.INVISIBLE,view().visibility)
    }
    @Test fun `refresh repairs a lost window only while a keyboard is visible`() {
        connect();keyboard(true);advance();val previous=view()
        service.refreshFloatingMic();advance();val current=view()
        assertNotSame(previous,current);assertEquals(View.VISIBLE,current.visibility)
        current.alpha=0f
        (current.layoutParams as WindowManager.LayoutParams).flags=(current.layoutParams as WindowManager.LayoutParams).flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        service.refreshMasterEnabled();advance()
        assertTrue(current.alpha>.1f)
        keyboard(false);advance();service.refreshFloatingMic();advance()
        assertEquals(View.INVISIBLE,view().visibility)
    }
    @Test fun `voice keyboard window hides the bubble and it returns when the keyboard goes`() {
        connect();keyboard(true);advance()
        assertEquals(View.VISIBLE,view().visibility)
        VoiceKeyboardPresence.show(true);advance()
        assertEquals(View.INVISIBLE,view().visibility)
        VoiceKeyboardPresence.show(false);advance()
        assertEquals(View.VISIBLE,view().visibility)
    }
}
