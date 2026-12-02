package dev.sudharsana.babbleflow

import android.app.ActivityManager
import android.content.Context

/**
 * The memory gate of a speech model. A model that lists [Model.minTotalMemMb] is offered only on a phone whose total memory (what Android reports, a
 * little under the number on the box) reaches it. Pure apart from [totalBytes], so a test passes the number.
 */
internal object ModelMemory {
    private const val MIB = 1024L * 1024L

    fun fits(model: Model, totalMemBytes: Long): Boolean = model.minTotalMemMb <= 0 || totalMemBytes >= model.minTotalMemMb * MIB

    /** Memory sizes phones are sold with, in GB. */
    private val SIZES_GB = listOf(2, 3, 4, 6, 8, 12, 16, 24)

    /** What Android reports as total memory, at least, as a share of the number on the box (a 4 GB phone reports about 3.6 GB). */
    private const val REPORTED_SHARE = 0.88

    /**
     * The phone size to show in "needs about N GB": the smallest size sold whose reported memory still reaches the gate. A gate of 3000 MB shows 4,
     * because a phone sold as 3 GB reports about 2.7 GB and is refused. The text never understates what a phone needs.
     */
    fun gigabytes(model: Model): Int =
        SIZES_GB.firstOrNull { it * 1024 * REPORTED_SHARE >= model.minTotalMemMb } ?: ((model.minTotalMemMb + 1023) / 1024)

    fun totalBytes(c: Context): Long =
        ActivityManager.MemoryInfo().also { (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }.totalMem
}
