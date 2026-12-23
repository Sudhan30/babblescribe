package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

/** The dates Insights prints follow the phone's language: its order of year, month and day, and its standalone month names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InsightsDateLocaleTest {
    private val now = Instant.parse("2026-10-21T12:00:00Z")

    private fun label(grain: InsightGrain, offset: Int = 0, at: Instant = now) =
        Insights.calculate(listOf(TranscriptEntry(id = "a", createdAt = at.toEpochMilli(), text = "one two")), grain, at, ZoneId.of("UTC"), offset,
            c = RuntimeEnvironment.getApplication()).label.replace(Regex("[\\u00A0\\u202F]"), " ")

    private fun month() = label(InsightGrain.MONTH)
    private fun week() = label(InsightGrain.WEEK, 1)
    private fun crossingMonths() = label(InsightGrain.WEEK, at = Instant.parse("2026-10-01T12:00:00Z"))
    private fun crossingYears() = label(InsightGrain.WEEK, at = Instant.parse("2027-01-01T12:00:00Z"))

    @Config(qualifiers = "en-rUS") @Test fun `american english puts the month first`() {
        assertEquals("October 2026", month())
        assertEquals("Oct 12 to 18, 2026", week())
        // Two months or two years are both named in full.
        assertEquals("Sep 28 to Oct 4, 2026", crossingMonths())
        assertEquals("Dec 28, 2026 to Jan 3, 2027", crossingYears())
    }

    @Config(qualifiers = "en-rGB") @Test fun `british english puts the day first`() {
        assertEquals("12 to 18 Oct 2026", week())
        assertEquals("28 Dec 2026 to 3 Jan 2027", crossingYears())
    }

    @Config(qualifiers = "ja") @Test fun `japanese puts the year first`() {
        assertEquals("2026年10月", month())
        assertEquals("2026年10月12日から10月18日", week())
        assertEquals("2026年9月28日から10月4日", crossingMonths())
        assertEquals("2026年12月28日から2027年1月3日", crossingYears())
    }

    @Config(qualifiers = "zh-rCN") @Test fun `chinese puts the year first`() {
        assertEquals("2026年10月", month())
        assertEquals("2026年10月12日 至 10月18日", week())
    }

    @Config(qualifiers = "ru") @Test fun `russian names a month on its own in the nominative`() {
        assertEquals("октябрь 2026 г.", month())
        assertEquals("с 12 по 18 окт. 2026 г.", week())
    }

    @Config(qualifiers = "es") @Test fun `spanish week`() = assertEquals("12 a 18 oct 2026", week())

    @Config(qualifiers = "it") @Test fun `italian week`() = assertEquals("da 12 a 18 ott 2026", week())

    @Config(qualifiers = "pt-rBR") @Test fun `brazilian portuguese week`() = assertEquals("12 a 18 de out. de 2026", week())

    @Config(qualifiers = "tr") @Test fun `turkish week`() = assertEquals("12 ile 18 Eki 2026 arası", week())

    @Config(qualifiers = "fr") @Test fun `french compares a past week in a sentence that takes a range`() {
        assertEquals("12 au 18 oct. 2026", week())
        assertEquals("+2 mots par rapport à la période : 12 au 18 oct. 2026.", pastPeriodLine(RuntimeEnvironment.getApplication(), "+2 mots", week()))
    }

    @Config(qualifiers = "ru") @Test fun `a comparison with a date that ends in an abbreviation has one full stop`() {
        val line = pastPeriodLine(RuntimeEnvironment.getApplication(), "+2 слова", month()).replace(Regex("[\\u00A0\\u202F]"), " ")
        assertEquals("+2 слова по сравнению с периодом: октябрь 2026 г.", line)
    }
}
