package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test

class BubbleOpacityTest {
    @Test
    fun `idle opacity defaults to 60 percent which is 40 percent see-through`() {
        assertEquals(60, BubbleOpacity.DEFAULT_PERCENT)
        assertEquals(60, BubbleOpacity.preferencePercent(null))
        assertEquals(40, BubbleOpacity.seeThroughPercent(BubbleOpacity.DEFAULT_PERCENT))
        assertEquals(0.6f, BubbleOpacity.idleAlpha(BubbleOpacity.DEFAULT_PERCENT), 0.0001f)
    }

    @Test
    fun `a saved 40 stays 40, the old default is still a choice`() {
        assertEquals(40, BubbleOpacity.preferencePercent(40))
        assertEquals(0.4f, BubbleOpacity.idleAlpha(40), 0.0001f)
        assertEquals(60, BubbleOpacity.seeThroughPercent(40))
    }

    @Test
    fun `values on the 10 step grid from 20 to 100 are kept`() {
        for (v in 20..100 step 10) assertEquals(v, BubbleOpacity.preferencePercent(v))
    }

    @Test
    fun `out of range or off grid values fall back to the default`() {
        for (v in listOf(-10, 0, 10, 19, 25, 55, 101, 110, 1000)) {
            assertEquals("value $v", BubbleOpacity.DEFAULT_PERCENT, BubbleOpacity.preferencePercent(v))
        }
    }

    @Test
    fun `slider positions convert to opacity and snap to the grid`() {
        assertEquals(20, BubbleOpacity.opacityForSeeThrough(80))
        assertEquals(100, BubbleOpacity.opacityForSeeThrough(0))
        assertEquals(60, BubbleOpacity.opacityForSeeThrough(40))
        assertEquals(60, BubbleOpacity.opacityForSeeThrough(44))
        assertEquals(50, BubbleOpacity.opacityForSeeThrough(45))
        assertEquals(20, BubbleOpacity.opacityForSeeThrough(500))
        assertEquals(100, BubbleOpacity.opacityForSeeThrough(-5))
    }

    @Test
    fun `labels read as see-through`() {
        assertEquals("80% see-through", BubbleOpacity.valueLabel(20))
        assertEquals("0% see-through", BubbleOpacity.valueLabel(100))
        assertEquals("50% see-through", BubbleOpacity.valueLabel(50))
        assertEquals("80 percent see-through when idle", BubbleOpacity.accessibilityDescription(20))
    }
}
