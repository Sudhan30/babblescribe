package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared CPU time gate helper: it runs the warm up and the timed runs it was asked for, and it does not count time spent waiting. */
class CpuTimeTest {
    @Test fun `the warm up runs are not timed and the value of the last run comes back`() {
        var runs = 0
        val (value, _) = cpuMillisOf(warmUps = 2, runs = 3) { ++runs }
        assertEquals("two warm ups and three timed runs", 5, runs)
        assertEquals("the value of the last timed run", 5, value)
        runs = 0
        cpuMillisOf(warmUps = 0) { runs++ }
        assertEquals("no warm up when asked for none", 1, runs)
    }

    @Test fun `time spent waiting is not CPU time`() {
        // A thread that sleeps uses no CPU; a wall clock would say 300 ms. The bound is wide: only a helper that read the wall clock fails it.
        val (_, ms) = cpuMillisOf(warmUps = 0) { Thread.sleep(300) }
        assertTrue("slept 300 ms of wall time, measured $ms ms of CPU", ms < 150)
    }
}
