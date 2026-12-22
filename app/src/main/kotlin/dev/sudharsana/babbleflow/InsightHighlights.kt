package dev.sudharsana.babbleflow

import kotlin.math.roundToLong

/** The arithmetic behind the time saved figure and the word milestone. Pure, so tables test it (docs/designs/insights.md). */
internal object InsightHighlights {
    private val STEPS=longArrayOf(1_000,5_000,10_000,25_000,50_000,100_000,250_000,500_000,1_000_000)

    /**
     * Typing [words] at [typingWpm], less the time spent recording them and waiting for them. Never negative. It is taken over the whole
     * period, not take by take, so a slow take still counts against the fast ones.
     */
    fun timeSaved(words:Long,typingWpm:Int,recordingMs:Long,waitMs:Long):Long {
        if(typingWpm<=0)return 0
        return ((words.coerceAtLeast(0)*60_000.0/typingWpm).roundToLong()-recordingMs.coerceAtLeast(0)-waitMs.coerceAtLeast(0)).coerceAtLeast(0)
    }

    /** The first milestone above [words]: the fixed steps, then every million. Reaching a step moves on to the next one. */
    fun nextMilestone(words:Long):Long=STEPS.firstOrNull {it>words} ?: (words/1_000_000+1)*1_000_000
}
