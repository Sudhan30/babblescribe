package dev.sudharsana.babbleflow

import android.os.PowerManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** onphone-speed S2b: the pure core count choice, the file reader and the switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechThreadsTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val none = PowerManager.THERMAL_STATUS_NONE
    @After fun tearDown() { SpeedFlags.cores = true; c.appPrefs().edit().clear().commit() }
    private fun cores(vararg groups: Pair<Int, Long>) = groups.flatMap { (n, f) -> List(n) { f } }

    @Test fun `cores outside the lowest group are counted, capped at 4`() {
        // 4 efficiency cores and 4 faster ones (1 prime + 3 performance): 4 outside the lowest group.
        assertEquals(4, SpeechThreads.pick(cores(4 to 2_000_000L, 3 to 2_800_000L, 1 to 3_300_000L), none))
        // 2 efficiency cores and 6 faster ones: 6 outside, capped at 4.
        assertEquals(4, SpeechThreads.pick(cores(2 to 2_000_000L, 6 to 3_000_000L), none))
        assertEquals(4, SpeechThreads.pick(cores(4 to 1_800_000L, 4 to 2_400_000L), none))
        assertEquals(3, SpeechThreads.pick(cores(4 to 1_800_000L, 3 to 2_400_000L), none))
    }

    @Test fun `a single group, or too few cores outside the lowest, gets the minimum of 2`() {
        // All 8 cores share one frequency: none are outside the lowest group, so the count is raised to 2.
        assertEquals(2, SpeechThreads.pick(cores(8 to 2_000_000L), none))
        assertEquals(2, SpeechThreads.pick(cores(6 to 1_800_000L, 2 to 2_800_000L), none))
        assertEquals(2, SpeechThreads.pick(cores(7 to 1_800_000L, 1 to 2_800_000L), none))
    }

    @Test fun `unreadable or empty frequencies give 2`() {
        assertEquals(2, SpeechThreads.pick(null, none)); assertEquals(2, SpeechThreads.pick(emptyList(), none))
    }

    @Test fun `MODERATE heat and above give 2, LIGHT keeps the count`() {
        val big = cores(4 to 2_000_000L, 4 to 3_000_000L)
        assertEquals(4, SpeechThreads.pick(big, PowerManager.THERMAL_STATUS_LIGHT))
        assertEquals(2, SpeechThreads.pick(big, PowerManager.THERMAL_STATUS_MODERATE))
        assertEquals(2, SpeechThreads.pick(big, PowerManager.THERMAL_STATUS_SEVERE))
        assertEquals(2, SpeechThreads.pick(big, PowerManager.THERMAL_STATUS_SHUTDOWN))
    }

    @Test fun `the reader gives every core's frequency, and null for an unreadable layout`() {
        val root = File.createTempFile("cpu", "").apply { delete(); mkdirs(); deleteOnExit() }
        fun core(n: Int, freq: String?) { File(root, "cpu$n/cpufreq").mkdirs(); freq?.let { File(root, "cpu$n/cpufreq/cpuinfo_max_freq").writeText(it) } }
        assertNull("no cores found", SpeechThreads.readMaxFreqs(root))
        core(0, "1800000\n"); core(1, "3000000\n"); File(root, "cpufreq").mkdirs(); File(root, "cpuidle").mkdirs()
        assertEquals(listOf(1_800_000L, 3_000_000L), SpeechThreads.readMaxFreqs(root)!!.sorted())
        core(2, null); assertNull("one unreadable file", SpeechThreads.readMaxFreqs(root))
        File(root, "cpu2/cpufreq/cpuinfo_max_freq").writeText("not a number"); assertNull(SpeechThreads.readMaxFreqs(root))
        assertNull(SpeechThreads.readMaxFreqs(File(root, "missing")))
    }

    @Test fun `the user switch off or the flag off passes 2 down, and on passes the pick`() {
        val freqs = { cores(4 to 2_000_000L, 4 to 3_000_000L) }
        assertEquals(4, SpeechThreads.forLoad(c, freqs) { none })
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF, false).commit()
        assertEquals("switch off", 2, SpeechThreads.forLoad(c, freqs) { none })
        c.appPrefs().edit().putBoolean(SpeedFlags.PREF, true).commit(); SpeedFlags.cores = false
        assertEquals("flag off", 2, SpeechThreads.forLoad(c, freqs) { none })
        SpeedFlags.cores = true
        assertEquals("a thermal reading that fails counts as hot", 2, SpeechThreads.forLoad(c, freqs) { error("no reading") })
        assertEquals("frequencies that fail to read", 2, SpeechThreads.forLoad(c, { error("x") }) { none })
    }

    @Test fun `the default and the create parameter keep every existing caller at 2`() {
        assertEquals(2, LocalTranscriber.DEFAULT_THREADS); assertEquals(SpeechThreads.MIN, LocalTranscriber.DEFAULT_THREADS)
    }
}
