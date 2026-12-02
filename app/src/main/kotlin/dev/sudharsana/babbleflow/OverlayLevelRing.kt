package dev.sudharsana.babbleflow

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.max

/** Which fill the floating pill shows for a pill kind. Progress is soft teal, so working looks different from resting. */
internal enum class PillFill { SURFACE, SOFT_TEAL }

internal object OverlayLook {
    fun fillFor(kind: PillKind): PillFill = if (kind == PillKind.PROGRESS) PillFill.SOFT_TEAL else PillFill.SURFACE

    /**
     * The ring's radius as a share of its maximum for a smoothed [level]. The 32 dp stop button fills 0.8 of the 40 dp ring view,
     * so the resting ring sits just outside it (0.88) and never grows past the view (1).
     */
    fun ringFraction(level: Float): Float = 0.88f + 0.12f * level.coerceIn(0f, 1f)

    /** Rises at once, falls slowly: the repo's VU rule, shared by the ring and the old waveform. */
    fun smooth(previous: Float, raw: Float): Float = max(raw.coerceIn(0f, 1f), previous * 0.85f)
}

/**
 * A red ring behind the stop button that swells with the voice. One stroke and one faint halo: no animator, only the level
 * calls [setLevel] and invalidate. With animations removed the ring stays still at a middle size.
 */
internal class LevelRingView(
    context: Context,
    private val color: Int,
    private val animationsEnabled: () -> Boolean = { ValueAnimator.areAnimatorsEnabled() },
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * dp; color = this@LevelRingView.color }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = this@LevelRingView.color }
    private var level = 0f

    /** The smoothed level currently drawn, for tests. */
    val shownLevel: Float get() = level

    fun setLevel(raw: Float) {
        level = if (animationsEnabled()) OverlayLook.smooth(level, raw) else 0.5f
        postInvalidateOnAnimation()
    }

    fun reset() { level = 0f; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val max = minOf(width, height) / 2f - stroke.strokeWidth / 2f
        if (max <= 0f) return
        val fraction = OverlayLook.ringFraction(level)
        halo.alpha = (255 * 0.10f + 255 * 0.12f * level).toInt()
        canvas.drawCircle(cx, cy, max * fraction, halo)
        stroke.alpha = (255 * (0.35f + 0.6f * level)).toInt()
        canvas.drawCircle(cx, cy, max * fraction, stroke)
    }
}
