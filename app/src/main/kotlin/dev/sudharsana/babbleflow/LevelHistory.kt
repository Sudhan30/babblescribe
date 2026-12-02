package dev.sudharsana.babbleflow

/**
 * A ring buffer of the last [capacity] smoothed audio levels, oldest first, for a scrolling waveform.
 *
 * Each [push] is smoothed against the previous stored level: it rises fast and falls slowly (the repo's VU rule), so a pause
 * decays over a few frames instead of snapping to silence. The buffer is not thread safe: push and read on one thread.
 */
internal class LevelHistory(val capacity: Int = DEFAULT_CAPACITY, private val rise: Float = RISE, private val fall: Float = FALL) {
    private val levels = FloatArray(capacity)
    private var next = 0
    var size = 0
        private set

    init { require(capacity > 0) { "capacity must be positive" } }

    /** The newest stored level, or 0 when empty. */
    val last: Float get() = if (size == 0) 0f else levels[(next - 1 + capacity) % capacity]

    /** Stores the smoothed [raw] level (clamped to 0..1, NaN counts as silence) and drops the oldest when full. */
    fun push(raw: Float) {
        val target = if (raw.isNaN()) 0f else raw.coerceIn(0f, 1f)
        val previous = last
        val smoothed = previous + (target - previous) * (if (target > previous) rise else fall)
        levels[next] = smoothed.coerceIn(0f, 1f)
        next = (next + 1) % capacity
        if (size < capacity) size++
    }

    /** The level at [index], 0 for the oldest stored and size minus 1 for the newest. */
    operator fun get(index: Int): Float {
        require(index in 0 until size) { "index $index out of 0 until $size" }
        return levels[(next - size + index + capacity * 2) % capacity]
    }

    /** True when every stored level is below [epsilon], so a loop that only feeds a decaying tail can stop. */
    fun isSilent(epsilon: Float = 0.01f): Boolean = (0 until size).all { this[it] < epsilon }

    fun clear() { next = 0; size = 0 }

    companion object {
        const val DEFAULT_CAPACITY = 48
        /** One push every 50 ms, about 20 Hz. */
        const val INTERVAL_MS = 50L
        const val RISE = 0.6f
        const val FALL = 0.15f
    }
}
