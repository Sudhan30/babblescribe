package dev.sudharsana.babbleflow

import android.widget.ImageView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The idle floating mic shows a microphone and is 60 percent solid unless the person chose another value, which stays exactly as it was saved. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayIdleLookTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var service: DictationOverlayService

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
    }
    @After fun cleanup() { service.onDestroy() }

    private fun connect() {
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    private fun idleAlpha() = DictationOverlayService::class.java.getDeclaredMethod("idleAlpha").apply { isAccessible = true }.invoke(service) as Float

    @Test fun `nothing saved gives 60 percent`() {
        connect()
        assertEquals(0.6f, idleAlpha(), 0.0001f)
    }

    @Test fun `a saved 40 stays 40`() {
        app.appPrefs().edit().putInt(BubbleOpacity.PREFERENCE_KEY, 40).commit()
        connect()
        assertEquals(0.4f, idleAlpha(), 0.0001f)
    }

    @Test fun `a saved 100 stays 100`() {
        app.appPrefs().edit().putInt(BubbleOpacity.PREFERENCE_KEY, 100).commit()
        connect()
        assertEquals(1f, idleAlpha(), 0.0001f)
    }

    @Test fun `the idle bubble shows the microphone icon`() {
        connect()
        val button = DictationOverlayService::class.java.getDeclaredField("button").apply { isAccessible = true }.get(service) as ImageView
        assertEquals(R.drawable.ic_mic, shadowOf(button.drawable).createdFromResId)
    }
}
