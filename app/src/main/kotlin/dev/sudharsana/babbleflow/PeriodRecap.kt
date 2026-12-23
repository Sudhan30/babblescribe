package dev.sudharsana.babbleflow

import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale

/** A month or a year needs this many saved dictations, and at least one word, before it gets a recap. Fewer say nothing about a period. */
internal const val RECAP_MIN_NOTES = 3

/** One month or year that has a recap. [offset] counts periods back from the current one, as [Insights.calculate] does. */
internal data class RecapPeriod(val grain: InsightGrain, val start: LocalDate, val offset: Int, val soFar: Boolean = false)

/** The periods that have a recap, newest first, and the one the Insights card leads with (null hides the card). */
internal data class RecapPeriods(val months: List<RecapPeriod>, val years: List<RecapPeriod>, val lead: RecapPeriod?) {
    fun of(grain: InsightGrain): List<RecapPeriod> = if (grain == InsightGrain.YEAR) years else months
    val isEmpty: Boolean get() = months.isEmpty() && years.isEmpty()
}

/**
 * The figures of one recap. A null figure has no data and is left out: a recap never shows a zero it made up. It holds numbers and dates
 * only, so nothing drawn from it can carry a word, a title or a name out of a note.
 */
internal data class RecapFigures(
    val period: RecapPeriod, val words: Long?, val savedMs: Long?, val typingWpm: Int, val days: Int?, val streak: Int?,
    /** Weekday (0 is Monday) and four hour block. */
    val busiest: Pair<Int, Int>?, val longestWords: Int?,
    /** Words more (or fewer) than the period before; for a year so far, than the same point last year. */
    val change: Long?,
    /** Words in each day of a month, or each month of a year: the bars Insights charts. */
    val activity: List<Long>? = null,
)

/** Which months and years have a recap, and their figures. Every figure comes from [Insights.calculate]. */
internal object PeriodRecaps {
    fun periods(entries: List<TranscriptEntry>, now: Instant, zone: ZoneId): RecapPeriods {
        val today = now.atZone(zone).toLocalDate()
        val notes = Insights.counted(entries, now).map { Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate() to it.words }
        fun enough(start: (LocalDate) -> LocalDate) = notes.groupBy { start(it.first) }
            .filterValues { group -> group.size >= RECAP_MIN_NOTES && group.any { it.second > 0 } }.keys.sortedDescending()
        val thisMonth = today.withDayOfMonth(1)
        val months = enough { it.withDayOfMonth(1) }.filter { it < thisMonth }
            .map { RecapPeriod(InsightGrain.MONTH, it, ChronoUnit.MONTHS.between(it, thisMonth).toInt()) }
        // Full years only, except that in December the current year is nearly whole and is offered "so far".
        val years = enough { it.withDayOfYear(1) }.filter { it.year < today.year || today.month == Month.DECEMBER }
            .map { RecapPeriod(InsightGrain.YEAR, it, today.year - it.year, soFar = it.year == today.year) }
        val lastMonth = months.firstOrNull { it.offset == 1 }
        val lastYear = years.firstOrNull { it.offset == 1 }
        val lead = when (today.month) {
            // The turn of the year is when a year is worth a look back.
            Month.DECEMBER -> years.firstOrNull { it.soFar } ?: lastMonth ?: lastYear
            Month.JANUARY -> lastYear ?: lastMonth
            else -> lastMonth ?: lastYear
        }
        return RecapPeriods(months, years, lead)
    }

    fun figures(entries: List<TranscriptEntry>, period: RecapPeriod, now: Instant, zone: ZoneId, typingWpm: Int): RecapFigures {
        val s = Insights.calculate(entries, period.grain, now, zone, period.offset, wordStats = false)
        val days = s.days.filter { it.takes > 0 }.map { it.date }
        return RecapFigures(
            period,
            words = s.words.takeIf { it > 0 },
            savedMs = s.timeSavedMs(typingWpm)?.takeIf { it >= 1000 },
            typingWpm = typingWpm,
            days = s.activeDays.takeIf { it > 0 },
            streak = Insights.longestRun(days).takeIf { it > 0 },
            busiest = s.heatmap.busiest?.takeIf { s.takes >= BUSIEST_MIN_NOTES },
            longestWords = s.length.longest?.words?.takeIf { it > 0 },
            change = s.previousWords?.takeIf { it > 0 }?.let { s.words - it },
            activity = s.chart.map { it.words },
        )
    }
}

/** The period's name in the phone's language, in that language's own order: "November 2026", or "2026 so far". */
internal fun recapPeriodName(c: Context, period: RecapPeriod): String {
    val name = recapDateName(period.grain, period.start)
    return if (period.soFar) c.getString(R.string.recap_so_far, name) else name
}

internal fun recapDateName(grain: InsightGrain, start: LocalDate, midSentence: Boolean = false): String {
    val format = android.icu.text.DateFormat.getInstanceForSkeleton(if (grain == InsightGrain.YEAR) "y" else "yMMMM", Locale.getDefault())
    format.timeZone = android.icu.util.TimeZone.GMT_ZONE
    // A title starts with a capital; inside a sentence Spanish, French and others write the month in lower case.
    format.setContext(
        if (midSentence) android.icu.text.DisplayContext.CAPITALIZATION_FOR_MIDDLE_OF_SENTENCE else android.icu.text.DisplayContext.CAPITALIZATION_FOR_STANDALONE,
    )
    val name = format.format(Date(start.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()))
    // The platform leaves some languages' months in lower case even for a title, so the first letter is raised here.
    return if (midSentence) name else name.replaceFirstChar { it.titlecase(Locale.getDefault()) }
}

/** The words of a comparison with their sign: "+1,200 words". */
internal fun changeWords(c: Context, change: Long): String {
    val words = (if (change > 0) "+" else "") + wordsLabel(c, change, count(change))
    // Straight after a Japanese or Chinese character a hyphen reads as a dash in the sentence, so these take the minus sign.
    return if (c.resources.configuration.locales[0].language in setOf("ja", "zh")) words.replaceFirst('-', '\u2212') else words
}

/** "+1,200 words compared with October 2026." in the wording of the comparison on Insights. */
internal fun recapChangeLine(c: Context, figures: RecapFigures): String? {
    val change = figures.change ?: return null
    val period = figures.period
    val words = changeWords(c, change)
    if (period.soFar) return samePointLine(c, period.grain, words)
    val before = if (period.grain == InsightGrain.YEAR) period.start.minusYears(1) else period.start.minusMonths(1)
    // A date that ends in an abbreviation ("2026 г.") would otherwise put two full stops at the end of the sentence.
    return c.getString(R.string.insx_compare_line, words, recapDateName(period.grain, before, midSentence = true).removeSuffix("."))
}

/** One line of a recap: what the figure is, and its value as the screen words it. */
internal data class RecapRow(val label: String, val value: String, val tag: String)

/** The rows of a recap, in order, with no row for a figure that has no data. The page draws these and nothing else. */
internal fun recapRows(c: Context, figures: RecapFigures): List<RecapRow> = listOfNotNull(
    figures.words?.let { RecapRow(c.getString(R.string.insx_fig_words), count(it), "words") },
    figures.days?.let { RecapRow(c.getString(R.string.recap_days), c.resources.getQuantityString(R.plurals.insx_days, it, it), "days") },
    figures.streak?.let { RecapRow(c.getString(R.string.recap_streak), c.resources.getQuantityString(R.plurals.insx_days, it, it), "streak") },
    figures.busiest?.let { (day, block) ->
        RecapRow(c.getString(R.string.insights_busiest_time), c.getString(R.string.insy_day_block, InsightHeatmap.dayName(day), InsightHeatmap.blockRange(c, block)), "busiest")
    },
    figures.longestWords?.let { RecapRow(c.getString(R.string.insy_longest_note), wordsLabel(c, it.toLong(), count(it.toLong())), "longest") },
)
