package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The bar's record button gesture, row by row from the design table, with a fake clock and a fake recorder. */
class QuickRecordGestureTest {
    private class Fake(var startOk: Boolean = true) : BarMicActions {
        val log = mutableListOf<String>()
        override fun start(): Boolean { log += "start"; return startOk }
        override fun stop() { log += "stop" }
        override fun cancel() { log += "cancel" }
        override fun lockByTap() { log += "lockByTap" }
        override fun lock() { log += "lock" }
    }

    private val idle = StudioPhase.IDLE
    private val rec = StudioPhase.RECORDING

    @Test fun `finger down starts a take`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false)
        assertEquals(listOf("start"), f.log)
    }

    @Test fun `release at 349 ms locks the take in place`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(1000, idle, false); g.up(1349, false)
        assertEquals(listOf("start", "lockByTap"), f.log)
    }

    @Test fun `release at 351 ms stops the take`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(1000, idle, false); g.up(1351, false)
        assertEquals(listOf("start", "stop"), f.log)
    }

    @Test fun `the boundary is the voice keyboard's own HOLD_MS`() {
        assertEquals(350L, MicGesture.HOLD_MS)
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(MicGesture.HOLD_MS, false)
        assertEquals(listOf("start", "stop"), f.log)
    }

    @Test fun `touching a locked take stops it and the release does nothing more`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(100, false)
        f.log.clear()
        g.down(5000, rec, true); g.up(5100, true)
        assertEquals(listOf("stop"), f.log)
    }

    @Test fun `a take locked elsewhere is stopped by a touch even though the gesture never saw the lock`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, rec, true); g.up(50, true)
        assertEquals(listOf("stop"), f.log)
    }

    @Test fun `after a tap lock ended from the panel the next touch starts a new take`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(100, false)
        f.log.clear()
        g.down(9000, idle, false)
        assertEquals(listOf("start"), f.log)
    }

    @Test fun `swipe up locks once and the release neither locks again nor stops`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false)
        assertTrue(g.swipeUp()); assertFalse(g.swipeUp())
        g.up(2000, true)
        assertEquals(listOf("start", "lock"), f.log)
    }

    @Test fun `swipe left discards once and the release does nothing`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.swipeLeft(); g.swipeLeft(); g.up(2000, false)
        assertEquals(listOf("start", "cancel"), f.log)
    }

    @Test fun `a touch taken away while held keeps the take and stops it normally`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.cancel(false)
        assertEquals(listOf("start", "stop"), f.log)
        assertFalse(f.log.contains("cancel"))
    }

    @Test fun `a button that leaves the screen while held keeps the take`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.dispose(false)
        assertEquals(listOf("start", "stop"), f.log)
    }

    @Test fun `a long hold released after the take was locked elsewhere does not stop it`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(1000, true)
        assertEquals(listOf("start"), f.log)
    }

    @Test fun `a touch taken away after the take locked leaves the audio alone`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.swipeUp(); g.cancel(true)
        assertEquals(listOf("start", "lock"), f.log)
    }

    @Test fun `a touch taken away after a quick tap lock leaves the audio alone`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(100, false); g.cancel(true)
        assertEquals(listOf("start", "lockByTap"), f.log)
    }

    @Test fun `no gesture without a take ever discards or stops other than the ones in the table`() {
        // Every touch records; only swipe left deletes.
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(10, false)
        assertFalse(f.log.contains("cancel")); assertFalse(f.log.contains("stop"))
    }

    @Test fun `a start that is refused leaves nothing to lock or stop`() {
        val f = Fake(startOk = false); val g = BarMicGesture(f)
        g.down(0, idle, false); g.up(100, false)
        assertEquals(listOf("start"), f.log)
        f.startOk = true; f.log.clear()
        g.down(500, idle, false)
        assertEquals(listOf("start"), f.log)
    }

    @Test fun `a touch while transcribing does nothing`() {
        val f = Fake(); val g = BarMicGesture(f)
        g.down(0, StudioPhase.PROCESSING, false); g.up(100, false)
        assertTrue(f.log.isEmpty())
    }

    @Test fun `screen reader click starts and locks then stops`() {
        val f = Fake(); val g = BarMicGesture(f)
        assertTrue(g.click(idle))
        assertEquals(listOf("start", "lock"), f.log)
        f.log.clear()
        assertTrue(g.click(rec))
        assertEquals(listOf("stop"), f.log)
    }

    @Test fun `screen reader click while transcribing is refused and a refused start does not lock`() {
        val f = Fake(); val g = BarMicGesture(f)
        assertFalse(g.click(StudioPhase.PROCESSING)); assertTrue(f.log.isEmpty())
        val refused = Fake(startOk = false); val h = BarMicGesture(refused)
        assertFalse(h.click(idle)); assertEquals(listOf("start"), refused.log)
    }

    @Test fun `the bar and the keyboard give the same command for the same input times`() {
        for (held in listOf(0L, 100L, 349L, 350L, 351L, 2000L)) {
            val keyboard = MicGesture(); val kd = keyboard.down(0); val ku = keyboard.up(held)
            val f = Fake(); val g = BarMicGesture(f)
            g.down(0, idle, false); g.up(held, false)
            assertEquals(MicCommand.START, kd)
            val expected = if (ku == MicCommand.LOCK) listOf("start", "lockByTap") else listOf("start", "stop")
            assertEquals("held $held ms", expected, f.log)
        }
    }

    // Silence stop

    /** Levels arrive every 500 ms, as the capture thread sends them. Returns the time of the first true, or -1. */
    private fun run(s: SilenceStop, from: Long, to: Long, level: Float): Long {
        var t = from
        while (t <= to) { if (s.feed(level, t)) return t; t += 500 }
        return -1
    }

    @Test fun `silence for 15 seconds ends a take once`() {
        val s = SilenceStop()
        assertEquals(15_000, run(s, 0, 20_000, 0f))
    }

    @Test fun `sound at 14 seconds restarts the timer`() {
        val s = SilenceStop()
        assertEquals(-1, run(s, 0, 14_000, 0f))
        assertEquals(-1, run(s, 14_500, 15_000, 0.3f))
        assertEquals(-1, run(s, 15_500, 29_500, 0f))
        assertEquals(30_500, run(s, 30_000, 40_000, 0f))
    }

    @Test fun `the floor is the stop path's peak of 64`() {
        assertEquals(64f / 16000f, SilenceStop.FLOOR, 0f)
        val s = SilenceStop()
        s.feed(SilenceStop.FLOOR, 0)
        assertFalse(s.feed(SilenceStop.FLOOR, 60_000))
    }

    @Test fun `a gap between levels longer than a second restarts the quiet run`() {
        val s = SilenceStop()
        assertEquals(-1, run(s, 0, 10_000, 0f))
        // 60 s with no levels (a pause), then quiet again: the 15 s start over from the first level after the gap.
        assertEquals(-1, run(s, 70_000, 84_500, 0f))
        assertEquals(85_000, run(s, 85_000, 90_000, 0f))
    }
}
