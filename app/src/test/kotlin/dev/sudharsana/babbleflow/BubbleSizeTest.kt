package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleSizeTest {
    @Test
    fun `missing and invalid preferences use standard size`() {
        assertEquals(BubbleSize.DEFAULT_PERCENT, BubbleSize.preferencePercent(null))
        assertEquals(BubbleSize.DEFAULT_PERCENT, BubbleSize.preferencePercent(69))
        assertEquals(BubbleSize.DEFAULT_PERCENT, BubbleSize.preferencePercent(96))
        assertEquals(BubbleSize.DEFAULT_PERCENT, BubbleSize.preferencePercent(155))
    }

    @Test
    fun `standard is 85 percent and the range is 70 to 150`() {
        assertEquals(85, BubbleSize.DEFAULT_PERCENT)
        assertEquals(85, BubbleSize.preferencePercent(null))
        assertEquals(70, BubbleSize.preferencePercent(70))
        assertEquals(85, BubbleSize.preferencePercent(65))
        assertEquals(150, BubbleSize.preferencePercent(150))
    }

    @Test
    fun `a stored 100 stays valid and is not migrated`() {
        assertEquals(100, BubbleSize.preferencePercent(100))
        val full = BubbleSize.dimensions(100)
        assertEquals(44, full.buttonDp)
        assertEquals(56, full.ringDp)
    }

    @Test
    fun `default sizing shrinks the button but keeps the 48dp touch target`() {
        val dimensions = BubbleSize.dimensions(BubbleSize.DEFAULT_PERCENT)

        assertEquals(37, dimensions.buttonDp)
        assertEquals(48, dimensions.ringDp)
        assertEquals(54, dimensions.feedbackOffsetDp)
    }

    @Test
    fun `range scales dimensions while maintaining a 48dp touch target`() {
        val minimum = BubbleSize.dimensions(BubbleSize.MIN_PERCENT)
        val maximum = BubbleSize.dimensions(BubbleSize.MAX_PERCENT)

        assertEquals(31, minimum.buttonDp)
        assertEquals(BubbleSize.MIN_TOUCH_TARGET_DP, minimum.ringDp)
        assertEquals(7, minimum.paddingDp)
        assertEquals(66, maximum.buttonDp)
        assertEquals(84, maximum.ringDp)
        assertTrue(minimum.ringDp >= BubbleSize.MIN_TOUCH_TARGET_DP)
    }

    @Test
    fun `slider values are bounded and snapped to five percent increments`() {
        assertEquals(BubbleSize.MIN_PERCENT, BubbleSize.sliderPercent(0))
        assertEquals(70, BubbleSize.sliderPercent(72))
        assertEquals(75, BubbleSize.sliderPercent(73))
        assertEquals(150, BubbleSize.sliderPercent(200))
        assertEquals(115, BubbleSize.preferencePercent(115))
    }

    @Test
    fun `resizing clamps position and edge snapping uses updated ring size`() {
        assertEquals(
            BubbleSize.Position(8, 2308),
            BubbleSize.clampPosition(-20, 5000, 1080, 2400, 84, 8)
        )
        assertEquals(8, BubbleSize.snappedX(300, 84, 1080, 8))
        assertEquals(988, BubbleSize.snappedX(900, 84, 1080, 8))
    }

    @Test
    fun `position percent maps onto the free height and keeps the ring on screen`() {
        // 2400 px screen, 84 px ring, 8 px margin: free range is y 8..2308.
        assertEquals(8, BubbleSize.positionFor(0, false, 1080, 2400, 84, 8).y)
        assertEquals(1158, BubbleSize.positionFor(50, false, 1080, 2400, 84, 8).y)
        assertEquals(2308, BubbleSize.positionFor(100, false, 1080, 2400, 84, 8).y)
    }

    @Test
    fun `position percent outside 0 to 100 is clamped`() {
        assertEquals(8, BubbleSize.positionFor(-20, true, 1080, 2400, 84, 8).y)
        assertEquals(2308, BubbleSize.positionFor(250, true, 1080, 2400, 84, 8).y)
        assertEquals(50, BubbleSize.positionPercent(null))
    }

    @Test
    fun `side switch picks the left or right edge`() {
        assertEquals(8, BubbleSize.positionFor(50, true, 1080, 2400, 84, 8).x)
        assertEquals(988, BubbleSize.positionFor(50, false, 1080, 2400, 84, 8).x)
    }

    @Test
    fun `a screen shorter than the ring never gives a negative position`() {
        val position = BubbleSize.positionFor(100, false, 1080, 90, 84, 8)
        assertTrue(position.y >= 8)
        assertTrue(position.x >= 8)
    }

    @Test
    fun `selection is described in relative terms`() {
        assertEquals("85% · standard", BubbleSize.valueLabel(85))
        assertEquals("70% · smaller", BubbleSize.valueLabel(70))
        assertEquals("100% · larger", BubbleSize.valueLabel(100))
        assertEquals("150% · larger", BubbleSize.valueLabel(150))
        assertEquals("85 percent, standard size", BubbleSize.accessibilityDescription(85))
        assertEquals("150 percent, larger than standard", BubbleSize.accessibilityDescription(150))
    }

    @Test
    fun `floating button is a squircle with the mark filling about 57 percent`() {
        assertEquals(15.68f, BubbleSize.cornerRadiusPx(56), 0.001f)
        // 56dp ring at 3x: view 132px, mark 0.57 * 168 = 95.76px, so padding 18px each side.
        assertEquals(18, BubbleSize.markPaddingPx(132, 168))
        assertEquals(0, BubbleSize.markPaddingPx(10, 168))
    }
}
