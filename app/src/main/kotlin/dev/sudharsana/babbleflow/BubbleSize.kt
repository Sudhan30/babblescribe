package dev.sudharsana.babbleflow

import kotlin.math.roundToInt

object BubbleSize {
    const val PREFERENCE_KEY = "bubble_size_percent"
    const val MIN_PERCENT = 70
    const val DEFAULT_PERCENT = 85
    const val MAX_PERCENT = 150
    const val STEP_PERCENT = 5

    const val BUTTON_DP = 44
    const val RING_DP = 56
    const val PADDING_DP = 10
    const val MIN_TOUCH_TARGET_DP = 48
    /** The language chip corner, and how far from the bubble centre its tap zone must stay. */
    const val CHIP_ZONE_DP = 26
    const val CENTRE_MARGIN_DP = 4
    private const val TAP_THRESHOLD_DP = 10
    private const val FEEDBACK_OFFSET_DP = 64

    data class Dimensions(
        val buttonDp: Int,
        val ringDp: Int,
        val paddingDp: Int,
        val tapThresholdDp: Int,
        val feedbackOffsetDp: Int
    )

    /** Squircle corner radius for the floating button: 28% of its side, like an app icon. */
    const val CORNER_FRACTION = 0.28f
    /** Share of the button's side the brand mark fills. */
    const val MARK_FRACTION = 0.57f

    fun cornerRadiusPx(sizePx: Int): Float = sizePx * CORNER_FRACTION

    /** Padding that makes the mark fill [MARK_FRACTION] of [ringPx] inside an image view of [viewPx]. */
    fun markPaddingPx(viewPx: Int, ringPx: Int): Int = maxOf(0, ((viewPx - ringPx * MARK_FRACTION) / 2f).roundToInt())

    data class Position(val x: Int, val y: Int)

    fun preferencePercent(value: Int?): Int =
        if (value != null && value in MIN_PERCENT..MAX_PERCENT &&
            (value - MIN_PERCENT) % STEP_PERCENT == 0
        ) {
            value
        } else {
            DEFAULT_PERCENT
        }

    fun sliderPercent(value: Int): Int {
        val bounded = value.coerceIn(MIN_PERCENT, MAX_PERCENT)
        return MIN_PERCENT + ((bounded - MIN_PERCENT + STEP_PERCENT / 2) / STEP_PERCENT) * STEP_PERCENT
    }

    /**
     * Whether a touch at ([x], [y]) inside a bubble of [widthPx] by [heightPx] is on the language chip, the only part of an idle bubble that is not the
     * record button. It is the chip's own corner (bottom start) clipped to the quarter of the bubble that is clear of the centre by a margin, so a tap
     * meant to start dictation, which lands on or near the centre, can never flip the language. Pure, so it is tested for every bubble size.
     */
    fun inLanguageFlipZone(x: Float, y: Float, widthPx: Int, heightPx: Int, dp: Float): Boolean {
        val chip = CHIP_ZONE_DP * dp
        val clear = CENTRE_MARGIN_DP * dp
        return x >= 0f && y <= heightPx && x < minOf(chip, widthPx / 2f - clear) && y > maxOf(heightPx - chip, heightPx / 2f + clear)
    }

    fun dimensions(percent: Int): Dimensions {
        val scale = percent.coerceIn(MIN_PERCENT, MAX_PERCENT) / 100f
        fun scaled(value: Int) = (value * scale).roundToInt()

        return Dimensions(
            buttonDp = scaled(BUTTON_DP),
            ringDp = maxOf(MIN_TOUCH_TARGET_DP, scaled(RING_DP)),
            paddingDp = scaled(PADDING_DP),
            tapThresholdDp = scaled(TAP_THRESHOLD_DP),
            feedbackOffsetDp = scaled(FEEDBACK_OFFSET_DP)
        )
    }

    fun valueLabel(
        percent: Int,
        standard: String = "standard",
        smaller: String = "smaller",
        larger: String = "larger",
    ): String = when (percent) {
        DEFAULT_PERCENT -> "$percent% · $standard"
        in MIN_PERCENT until DEFAULT_PERCENT -> "$percent% · $smaller"
        else -> "$percent% · $larger"
    }

    fun accessibilityDescription(
        percent: Int,
        standard: String = "standard size",
        smaller: String = "smaller than standard",
        larger: String = "larger than standard",
        percentUnit: String = "percent",
    ): String = when (percent) {
        DEFAULT_PERCENT -> "$percent $percentUnit, $standard"
        in MIN_PERCENT until DEFAULT_PERCENT -> "$percent $percentUnit, $smaller"
        else -> "$percent $percentUnit, $larger"
    }

    fun clampPosition(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        ringSize: Int,
        margin: Int,
        /** The window's height, when it is not the ring's: a wide progress or error pill is wider than it is tall, so the width must not cap how low the bubble can go. */
        ringHeight: Int = ringSize
    ): Position {
        val maxX = maxOf(margin, screenWidth - ringSize - margin)
        val maxY = maxOf(margin, screenHeight - ringHeight - margin)
        return Position(x.coerceIn(margin, maxX), y.coerceIn(margin, maxY))
    }

    /** Which edge a bubble at [x] snaps to when a drag ends: the left one when its centre is in the left half. The one rule [snappedX] and the saved side use. */
    fun snapsLeft(x: Int, ringSize: Int, screenWidth: Int): Boolean = x + ringSize / 2 <= screenWidth / 2

    fun snappedX(x: Int, ringSize: Int, screenWidth: Int, margin: Int): Int {
        val maxX = maxOf(margin, screenWidth - ringSize - margin)
        return if (snapsLeft(x, ringSize, screenWidth)) margin else maxX
    }

    const val POSITION_PERCENT_KEY = "overlay_position_percent"
    const val ON_LEFT_KEY = "overlay_on_left"
    const val DEFAULT_POSITION_PERCENT = 50

    fun positionPercent(value: Int?): Int = (value ?: DEFAULT_POSITION_PERCENT).coerceIn(0, 100)

    /**
     * The saved percent for a bubble whose top edge is at [y]: the inverse of [positionFor], so a position the person dragged to is stored in the same
     * setting the Settings slider reads. The setting is a whole percent, so the bubble comes back within half a percent of the available height of where
     * it was left (a few pixels). A screen with no room to move gives the default.
     */
    fun percentFor(y: Int, screenHeight: Int, ringSize: Int, margin: Int): Int {
        val maxY = maxOf(margin, screenHeight - ringSize - margin)
        val span = maxY - margin
        if (span <= 0) return DEFAULT_POSITION_PERCENT
        return positionPercent(((y - margin) * 100f / span).roundToInt())
    }

    /** Where the bubble sits for a saved setting: [percent] is the share of the
     * available height (0 = top edge, 100 = bottom edge, margins included), so
     * the whole ring always stays on screen. */
    fun positionFor(
        percent: Int,
        onLeft: Boolean,
        screenWidth: Int,
        screenHeight: Int,
        ringSize: Int,
        margin: Int
    ): Position {
        val maxY = maxOf(margin, screenHeight - ringSize - margin)
        val y = margin + ((maxY - margin) * positionPercent(percent) / 100f).roundToInt()
        val x = if (onLeft) margin else screenWidth - ringSize - margin
        return clampPosition(x, y, screenWidth, screenHeight, ringSize, margin)
    }
}
