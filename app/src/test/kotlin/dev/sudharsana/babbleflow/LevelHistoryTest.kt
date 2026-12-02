package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelHistoryTest {
    @Test fun emptyHistoryHasNoLevelsAndReadsSilent() {
        val h = LevelHistory(4)
        assertEquals(0, h.size)
        assertEquals(0f, h.last, 0f)
        assertTrue(h.isSilent())
        assertThrows(IllegalArgumentException::class.java) { h[0] }
    }

    @Test fun pushKeepsOrderOldestFirst() {
        val h = LevelHistory(4, rise = 1f, fall = 1f)
        listOf(.1f, .2f, .3f).forEach(h::push)
        assertEquals(3, h.size)
        assertEquals(listOf(.1f, .2f, .3f), (0 until h.size).map { h[it] })
        assertEquals(.3f, h.last, 1e-6f)
    }

    @Test fun wrapDropsTheOldestAndKeepsTheNewest() {
        val h = LevelHistory(3, rise = 1f, fall = 1f)
        (1..7).forEach { h.push(it / 10f) }
        assertEquals(3, h.size)
        assertEquals(listOf(.5f, .6f, .7f), (0 until 3).map { h[it] })
    }

    @Test fun capacityOfFortyEightIsTheDefault() {
        val h = LevelHistory()
        repeat(100) { h.push(.5f) }
        assertEquals(48, h.size)
    }

    @Test fun smoothingRisesFasterThanItFalls() {
        val h = LevelHistory(8)
        h.push(1f)
        val afterRise = h.last
        assertEquals(LevelHistory.RISE, afterRise, 1e-6f)
        repeat(20) { h.push(1f) }
        val peak = h.last
        h.push(0f)
        val dropped = peak - h.last
        assertTrue("fall ${dropped} must be smaller than rise $afterRise", dropped < afterRise)
        assertTrue(h.last > 0f)
    }

    @Test fun smoothedValuesNeverLeaveZeroToOne() {
        val h = LevelHistory(6)
        listOf(5f, -3f, Float.NaN, Float.POSITIVE_INFINITY, 0.4f).forEach(h::push)
        (0 until h.size).forEach { assertTrue(h[it] in 0f..1f) }
    }

    @Test fun decayingTailBecomesSilentAndClearEmpties() {
        val h = LevelHistory(4)
        repeat(4) { h.push(1f) }
        assertFalse(h.isSilent())
        repeat(80) { h.push(0f) }
        assertTrue(h.isSilent())
        h.clear()
        assertEquals(0, h.size)
        h.push(.2f)
        assertEquals(1, h.size)
    }
}
