package dev.sudharsana.babbleflow

import java.lang.management.ManagementFactory

/**
 * CPU time of the calling thread in nanoseconds. Unlike a wall clock it leaves out the moments the thread waited for a core, was throttled, or was parked
 * at a safepoint for a garbage collection, which is what made speed gates fail on a loaded 4 core runner with no change in the code. It counts only this
 * thread, so it fits work done on the test thread (a parse, a diff, a refusal) and not work handed to another thread.
 */
fun threadCpuNanos(): Long {
    val bean = ManagementFactory.getThreadMXBean()
    check(bean.isCurrentThreadCpuTimeSupported) { "this JVM cannot measure thread CPU time" }
    return bean.currentThreadCpuTime
}

/**
 * Runs [block] [warmUps] times without timing it (class loading, the first interpreted pass and lazy tables are paid there), then [runs] more times,
 * and returns the value of the last run with the median CPU time of the timed runs in milliseconds.
 *
 * Use this for a gate that guards against work turning slow (quadratic, or an expensive step that must not run). A gate must still sit well above the
 * normal cost and well below the regression it catches. Pass `warmUps = 0` when [block] cannot run twice (it changes state or is meant to run once);
 * then the run is cold, so leave more room above the normal cost.
 */
fun <T> cpuMillisOf(warmUps: Int = 1, runs: Int = 1, block: () -> T): Pair<T, Long> {
    require(runs >= 1) { "at least one timed run" }
    repeat(warmUps) { block() }
    var value: T? = null
    val times = (1..runs).map {
        val started = threadCpuNanos()
        value = block()
        (threadCpuNanos() - started) / 1_000_000
    }.sorted()
    @Suppress("UNCHECKED_CAST")
    return (value as T) to times[times.size / 2]
}
