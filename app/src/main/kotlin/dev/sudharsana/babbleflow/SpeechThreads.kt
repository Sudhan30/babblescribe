package dev.sudharsana.babbleflow

import android.content.Context
import android.os.PowerManager
import java.io.File

/**
 * How many cores the on phone speech model uses (onphone-speed S2b). [pick] is pure; [readMaxFreqs] and [forLoad] read the phone. The count is read once
 * per load and is not part of the recognizer's key.
 */
internal object SpeechThreads {
    const val MIN = 2
    const val MAX = 4

    /**
     * The cores outside the lowest `cpuinfo_max_freq` group (the efficiency cores), at least [MIN] and at most [MAX]. A phone that is [PowerManager.THERMAL_STATUS_MODERATE]
     * or hotter, or whose frequencies could not be read, gets [MIN]. A phone whose cores are all in one group has none outside it, so it gets [MIN] too.
     */
    fun pick(maxFreqs: List<Long>?, thermal: Int): Int {
        if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) return MIN
        val freqs = maxFreqs?.takeIf { it.isNotEmpty() } ?: return MIN
        val lowest = freqs.min()
        return freqs.count { it > lowest }.coerceIn(MIN, MAX)
    }

    /** The `cpuinfo_max_freq` of every core, or null when any file cannot be read or no core is found. */
    fun readMaxFreqs(root: File = File("/sys/devices/system/cpu")): List<Long>? = runCatching {
        val cores = root.listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu[0-9]+")) }.orEmpty()
        if (cores.isEmpty()) return@runCatching null
        cores.map { File(it, "cpufreq/cpuinfo_max_freq").readText().trim().toLong() }
    }.getOrNull()

    /** The count for one load: [MIN] when the user switch or the flag is off, else [pick] from the phone as it is now. */
    fun forLoad(
        c: Context, freqs: () -> List<Long>? = { readMaxFreqs() },
        thermal: () -> Int = { LocalPolishConditions.read(c).thermalStatus },
    ): Int {
        if (!SpeedFlags.cores || !SpeedFlags.enabled(c.appPrefs())) return MIN
        // A reading that fails counts as hot: the safe answer is the old one.
        return pick(runCatching(freqs).getOrNull(), runCatching(thermal).getOrDefault(PowerManager.THERMAL_STATUS_MODERATE))
    }
}
