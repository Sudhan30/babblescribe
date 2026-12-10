package dev.sudharsana.babbleflow

/** How solid the floating mic looks while it sits idle. Stored as opacity (20 to 100); shown as "see-through". */
object BubbleOpacity {
    const val PREFERENCE_KEY = "bubble_idle_opacity_percent"
    const val MIN_PERCENT = 20
    const val DEFAULT_PERCENT = 60
    const val MAX_PERCENT = 100
    const val STEP_PERCENT = 10

    /** The see-through range the slider shows: 0 (solid) up to 80 (the most see-through). */
    const val SEE_THROUGH_MIN = 100 - MAX_PERCENT
    const val SEE_THROUGH_MAX = 100 - MIN_PERCENT

    /** A saved value, or the default when it is missing, out of range or not on a step. */
    fun preferencePercent(value: Int?): Int =
        if (value != null && value in MIN_PERCENT..MAX_PERCENT && (value - MIN_PERCENT) % STEP_PERCENT == 0) {
            value
        } else {
            DEFAULT_PERCENT
        }

    fun seeThroughPercent(opacity: Int): Int = 100 - preferencePercent(opacity)

    /** Opacity for a see-through slider position, snapped to the step grid and kept in range. */
    fun opacityForSeeThrough(seeThrough: Int): Int {
        val bounded = seeThrough.coerceIn(SEE_THROUGH_MIN, SEE_THROUGH_MAX)
        val snapped = ((bounded - SEE_THROUGH_MIN + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT + SEE_THROUGH_MIN
        return (100 - snapped).coerceIn(MIN_PERCENT, MAX_PERCENT)
    }

    fun idleAlpha(opacity: Int): Float = preferencePercent(opacity) / 100f

    fun valueLabel(opacity: Int, seeThrough: String = "see-through"): String =
        "${seeThroughPercent(opacity)}% $seeThrough"

    fun accessibilityDescription(
        opacity: Int,
        seeThrough: String = "see-through when idle",
        percentUnit: String = "percent",
    ): String = "${seeThroughPercent(opacity)} $percentUnit $seeThrough"
}
