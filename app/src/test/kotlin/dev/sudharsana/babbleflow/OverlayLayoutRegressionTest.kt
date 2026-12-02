package dev.sudharsana.babbleflow

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h240dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayLayoutRegressionTest {
    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun field(service: DictationOverlayService, name: String): Any? =
        DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    @Test fun errorPanelCanScrollToItsLastActionOnAShortScreen() {
        RuntimeEnvironment.setFontScale(2f)
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        try {
            var dismissed = false
            val error = OverlayError(ErrorClass.TEMPORARY, "Detailed recovery instructions. ".repeat(12),
                listOf(ErrorAction.RETRY, ErrorAction.COPY, ErrorAction.OPEN, ErrorAction.SETTINGS, ErrorAction.DISMISS),
                openLabel = "Open recording", settingsLabel = "Connection settings")
            val view = service.errorPanelView("A long explanation that must remain readable.", error) { dismissed = it == ErrorAction.DISMISS }
            val bubble = WindowManager.LayoutParams().apply { width = 112; height = 112 }
            val params = DictationOverlayService::class.java.getDeclaredMethod("panelParams", View::class.java, WindowManager.LayoutParams::class.java)
                .apply { isAccessible = true }.invoke(service, view, bubble) as WindowManager.LayoutParams
            assertTrue(params.height <= service.resources.displayMetrics.heightPixels)
            view.measure(View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(params.height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, params.width, params.height)
            val scroll = view.getChildAt(0) as ScrollView
            assertTrue("Recovery actions must be reachable by scrolling", scroll.canScrollVertically(1))
            scroll.fullScroll(View.FOCUS_DOWN)
            assertTrue(scroll.scrollY > 0)
            texts(view).last { it.isClickable }.performClick()
            assertTrue(dismissed)
        } finally { service.onDestroy(); RuntimeEnvironment.setFontScale(1f) }
    }

    @Test fun resizingTheMicPreservesWideStatusAndFitsScaledStatusLines() {
        RuntimeEnvironment.setFontScale(2f)
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        try {
            service.appPrefs().edit().clear().putBoolean("use_local", false).commit()
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
            shadowOf(Looper.getMainLooper()).idle()
            service.updatePill(StudioState(phase = StudioPhase.PROCESSING, source = "overlay"), "Transcribing")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            val params = field(service, "layoutParams") as WindowManager.LayoutParams
            val label = field(service, "pillText") as TextView
            val density = service.resources.displayMetrics.density
            val lineHeight = label.paint.fontMetricsInt.let { it.bottom - it.top }
            assertTrue(label.maxLines * lineHeight + (8 * density).toInt() <= params.height)
            assertTrue(field(service, "pillShowing") as Boolean)
            assertEquals((248 * density).toInt(), params.width)
            service.appPrefs().edit().putInt(BubbleSize.PREFERENCE_KEY, 150).commit()
            service.refreshBubbleSize(); shadowOf(Looper.getMainLooper()).idle()
            assertEquals((248 * density).toInt(), params.width)
            assertTrue(label.maxLines * lineHeight + (8 * density).toInt() <= params.height)
        } finally { service.onDestroy(); RuntimeEnvironment.setFontScale(1f) }
    }

    /** W-020: "No speech was heard. Try again closer to the mic." ended in an ellipsis at larger text. The pill window now grows to the lines the message needs. */
    @Test fun errorPillGrowsToShowALongMessageInsteadOfCuttingIt() {
        RuntimeEnvironment.setFontScale(1.6f)
        val service = Robolectric.buildService(DictationOverlayService::class.java).create().get()
        try {
            service.appPrefs().edit().clear().putBoolean("use_local", false).commit()
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
            shadowOf(Looper.getMainLooper()).idle()
            val message = service.getString(R.string.l10n_fin_a_no_speech)
            service.updatePill(StudioState(phase = StudioPhase.ERROR, source = "overlay", message = message), null)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            val params = field(service, "layoutParams") as WindowManager.LayoutParams
            val label = field(service, "pillText") as TextView
            val density = service.resources.displayMetrics.density
            val ring = (BubbleSize.dimensions(100).ringDp * density).toInt()
            val lineHeight = label.paint.fontMetricsInt.let { it.bottom - it.top }
            assertEquals(message, label.text.toString())
            assertTrue("the window is taller than the bubble: ${params.height} vs $ring", params.height > ring)
            assertTrue("more than two lines are allowed: ${label.maxLines}", label.maxLines > 2)
            assertTrue(label.maxLines * lineHeight + (8 * density).toInt() <= params.height)
            service.updatePill(StudioState(), null)
        } finally { service.onDestroy(); RuntimeEnvironment.setFontScale(1f) }
    }
}
