package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayLevelRingTest {
    private fun ring(animations: Boolean = true): LevelRingView {
        val view = LevelRingView(ApplicationProvider.getApplicationContext(), Color.RED) { animations }
        view.measure(View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 120, 120)
        return view
    }

    private fun redPixels(view: View): Int {
        val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        var count = 0
        for (x in 0 until 120) for (y in 0 until 120) if (Color.alpha(bitmap.getPixel(x, y)) > 0) count++
        bitmap.recycle()
        return count
    }

    @Test fun progressIsSoftTealAndEverythingElseIsSurface() {
        assertEquals(PillFill.SOFT_TEAL, OverlayLook.fillFor(PillKind.PROGRESS))
        for (kind in PillKind.entries.filter { it != PillKind.PROGRESS }) assertEquals(PillFill.SURFACE, OverlayLook.fillFor(kind))
    }

    @Test fun ringFractionStaysInsideTheWindow() {
        assertEquals(0.88f, OverlayLook.ringFraction(0f), 1e-6f)
        assertEquals(1f, OverlayLook.ringFraction(1f), 1e-6f)
        assertEquals(1f, OverlayLook.ringFraction(7f), 1e-6f)
        assertEquals(0.88f, OverlayLook.ringFraction(-1f), 1e-6f)
    }

    @Test fun smoothingRisesAtOnceAndFallsSlowly() {
        assertEquals(0.9f, OverlayLook.smooth(0.2f, 0.9f), 1e-6f)
        assertEquals(0.85f, OverlayLook.smooth(1f, 0f), 1e-6f)
        assertEquals(0.85f * 0.5f, OverlayLook.smooth(0.5f, 0f), 1e-6f)
    }

    @Test fun loudVoiceDrawsABiggerRingThanQuiet() {
        val quiet = ring().also { repeat(30) { _ -> it.setLevel(0f) } }
        val loud = ring().also { it.setLevel(1f) }
        assertTrue(redPixels(loud) > redPixels(quiet))
    }

    @Test fun resetReturnsToTheRestingRing() {
        val view = ring()
        view.setLevel(1f)
        assertEquals(1f, view.shownLevel, 1e-6f)
        view.reset()
        assertEquals(0f, view.shownLevel, 0f)
    }

    @Test fun removedAnimationsFreezeTheRingAtAMiddleSize() {
        val view = ring(animations = false)
        view.setLevel(1f)
        assertEquals(0.5f, view.shownLevel, 0f)
        view.setLevel(0f)
        assertEquals(0.5f, view.shownLevel, 0f)
    }
}
