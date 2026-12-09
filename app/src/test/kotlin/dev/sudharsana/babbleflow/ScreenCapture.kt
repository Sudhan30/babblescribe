package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.junit4.ComposeTestRule
import java.io.File

/**
 * The one way a test draws a screen for a person to look at.
 *
 * A Compose dialog or bottom sheet lives in its own window, so drawing only the activity (or only the last window) loses either the sheet or the screen
 * under it. [capture] draws the activity first and then every other open window in the order Android stacks them, each at its own position and with
 * the dim behind it that its window asks for, so a sheet renders over its screen the way it does on a phone.
 *
 * The clock is fixed by [settle]: the Compose test clock is advanced by the same amount every time, so a sheet that slides in or a field that fades is
 * at the same frame in every run. Callers that need a sheet shown must still assert it is displayed after [settle]; a drawing of an animation that
 * has not started is a blank rectangle that looks like a bug in the app.
 */
internal object ScreenCapture {
    /** The frame every capture is taken at: long enough for the slowest standard animation in the app (a sheet or a dialog, 300 ms) to finish. */
    const val SETTLE_MILLIS = 1000L

    /**
     * Waits for Compose to be idle, then advances the test clock by [millis] so animations are at their last frame, then waits for idle again. It does
     * NOT wait for work on other threads: neither `waitForIdle` call waits for `Dispatchers.IO` or `Dispatchers.Default`, so a screen that loads its
     * content off thread (Models storage, Usage, Snippets, Personal voice, the History list) is drawn in whatever state it has reached. A caller that
     * needs the loaded state must first wait for a marker of it with `waitUntilIdling` or `awaitTag` (from ComposeWaits.kt), then call this.
     */
    fun settle(rule: ComposeTestRule, millis: Long = SETTLE_MILLIS) {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(millis)
        rule.waitForIdle()
    }

    /** The windows to draw, bottom to top: the activity window first, then each shown window above it. */
    internal fun windows(activityRoot: View): List<View> {
        val others = WindowInspector.getGlobalWindowViews().filter { it !== activityRoot && it.isShown && it.width > 0 && it.height > 0 }
        return listOf(activityRoot) + others
    }

    /** Draws the activity and every open window over it into one bitmap the size of the activity. The caller recycles it. */
    fun bitmap(rule: ComposeTestRule, activityRoot: View): Bitmap {
        lateinit var image: Bitmap
        rule.runOnIdle {
            image = Bitmap.createBitmap(activityRoot.width, activityRoot.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            windows(activityRoot).forEachIndexed { index, view ->
                if (index > 0) dim(canvas, view, image.width, image.height)
                val at = if (index > 0) place(view, image.width, image.height) else Point(0, 0)
                // Each window is drawn on its own layer and placed at its position, so no canvas offset is needed.
                val layer = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(layer))
                canvas.drawBitmap(layer, at.x.toFloat(), at.y.toFloat(), null)
                layer.recycle()
            }
        }
        return image
    }

    /**
     * Where a pop-up window's top left corner is on the activity. Robolectric lays every window out at 0,0 and reports no position, so the place a
     * phone's window manager would give it is worked out from the window's own gravity and offsets, as Android does.
     */
    private fun place(view: View, width: Int, height: Int): Point {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return Point(0, 0)
        val out = Rect()
        Gravity.apply(params.gravity, view.width, view.height, Rect(0, 0, width, height), params.x, params.y, out)
        return Point(out.left, out.top)
    }

    /** The scrim a window asks for with FLAG_DIM_BEHIND, drawn over everything below it. */
    private fun dim(canvas: Canvas, view: View, width: Int, height: Int) {
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        if (params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND == 0 || params.dimAmount <= 0f) return
        val paint = Paint().apply { color = Color.argb((params.dimAmount * 255).toInt().coerceIn(0, 255), 0, 0, 0) }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }

    /** Settles the clock, draws every window and writes the PNG. Returns the file. */
    fun capture(rule: ComposeTestRule, activityRoot: View, file: File): File {
        settle(rule)
        val image = bitmap(rule, activityRoot)
        try {
            file.parentFile!!.mkdirs()
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            image.recycle()
        }
        return file
    }
}
