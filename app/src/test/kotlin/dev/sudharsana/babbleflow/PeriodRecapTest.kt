package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.crypto.KeyGenerator

/** Which months and years have a recap, and what each one says. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PeriodRecapTest {
    private val utc: ZoneId = ZoneOffset.UTC
    private fun at(time: String, zone: ZoneId = utc): Instant = LocalDateTime.parse(time).atZone(zone).toInstant()

    private fun note(time: String, words: Int = 10, zone: ZoneId = utc, source: String = "studio", durationMs: Long = 60_000, id: String = UUID.randomUUID().toString()): TranscriptEntry {
        val text = List(words) { "w$it" }.joinToString(" ")
        return TranscriptEntry(id = id, createdAt = at(time, zone).toEpochMilli(), text = text, original = text, source = source, durationMs = durationMs)
    }

    private fun three(day: String, words: Int = 10, zone: ZoneId = utc) = listOf("08", "09", "10").map { note("${day}T$it:00:00", words, zone) }

    private fun periods(entries: List<TranscriptEntry>, now: String, zone: ZoneId = utc) = PeriodRecaps.periods(entries, at(now, zone), zone)
    private fun figures(entries: List<TranscriptEntry>, period: RecapPeriod, now: String, zone: ZoneId = utc, typing: Int = 36) =
        PeriodRecaps.figures(entries, period, at(now, zone), zone, typing)

    @Test fun `empty and cleared history have no recap`() {
        val none = periods(emptyList(), "2026-11-20T12:00:00")
        assertTrue(none.isEmpty)
        assertNull(none.lead)
    }

    @Test fun `two notes are too few, three are enough, and notes without words are not`() {
        val two = three("2026-10-05").drop(1)
        assertTrue(periods(two, "2026-11-20T12:00:00").isEmpty)
        assertEquals(LocalDate.of(2026, 10, 1), periods(three("2026-10-05"), "2026-11-20T12:00:00").lead?.start)
        assertTrue(periods(three("2026-10-05", words = 0), "2026-11-20T12:00:00").isEmpty)
    }

    @Test fun `the card leads with the last full month or year, and the year around the turn`() {
        val history = three("2025-06-10") + three("2026-10-10") + three("2026-11-10") + three("2026-12-03")
        fun lead(now: String) = periods(history, now).lead?.let { Triple(it.grain, it.start, it.soFar) }
        assertEquals(Triple(InsightGrain.MONTH, LocalDate.of(2026, 10, 1), false), lead("2026-11-30T23:00:00"))
        assertEquals(Triple(InsightGrain.YEAR, LocalDate.of(2026, 1, 1), true), lead("2026-12-22T12:00:00"))
        assertEquals(Triple(InsightGrain.YEAR, LocalDate.of(2026, 1, 1), false), lead("2027-01-02T12:00:00"))
        assertEquals(Triple(InsightGrain.MONTH, LocalDate.of(2026, 12, 1), false), periods(history, "2027-01-02T12:00:00").months.first().let { Triple(it.grain, it.start, it.soFar) })
        // In February neither January nor 2026 is older than the last full one: the year is the only full period left.
        assertEquals(Triple(InsightGrain.YEAR, LocalDate.of(2026, 1, 1), false), lead("2027-02-10T12:00:00"))
        // Data only further back than the last full month and year: the card stays hidden, the page still lists it.
        val old = periods(three("2026-06-10"), "2026-11-20T12:00:00")
        assertNull(old.lead)
        assertEquals(1, old.months.size)
    }

    @Test fun `the running month is never offered and the running year only in December`() {
        val history = three("2026-11-10")
        val november = periods(history, "2026-11-20T12:00:00")
        assertTrue(november.months.isEmpty())
        assertTrue(november.years.isEmpty())
        val december = periods(history, "2026-12-01T00:00:00")
        assertEquals(listOf(LocalDate.of(2026, 11, 1)), december.months.map { it.start })
        assertEquals(listOf(true), december.years.map { it.soFar })
    }

    @Test fun `month ends, the leap day and the year change fall in the right period`() {
        val history = listOf(
            note("2027-12-31T23:59:59", 5), note("2028-01-01T00:00:00", 7), note("2028-01-31T23:59:59", 11),
            note("2028-02-01T00:00:00", 13), note("2028-02-28T12:00:00", 17), note("2028-02-29T23:59:59", 19), note("2028-03-01T00:00:00", 23),
        )
        val now = "2028-03-15T12:00:00"
        val february = periods(history, now).months.first()
        assertEquals(LocalDate.of(2028, 2, 1), february.start)
        val f = figures(history, february, now)
        assertEquals(13L + 17 + 19, f.words)
        assertEquals(3, f.days)
        // 28 and 29 February follow each other; 1 February stands alone.
        assertEquals(2, f.streak)
        // January holds two notes, so it has no recap, and 2027 one.
        assertEquals(listOf(february.start), periods(history, now).months.map { it.start })
        assertTrue(periods(history, now).years.isEmpty())
    }

    @Test fun `the phone's time zone decides the month, across a daylight saving change`() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val la = ZoneId.of("America/Los_Angeles")
        // 2026-09-30 20:00 UTC is already October in Tokyo.
        val history = (0..2).map { note("2026-09-30T20:0$it:00", zone = utc) }
        assertEquals(LocalDate.of(2026, 10, 1), PeriodRecaps.periods(history, at("2026-11-20T12:00:00"), tokyo).months.single().start)
        assertEquals(LocalDate.of(2026, 9, 1), PeriodRecaps.periods(history, at("2026-11-20T12:00:00"), la).months.single().start)
        // The clocks go back on 1 November 2026 in Los Angeles: the days on both sides still count once each and stay in a row.
        val dst = listOf(note("2026-10-31T23:30:00", zone = la), note("2026-11-01T01:30:00", zone = la), note("2026-11-01T23:30:00", zone = la), note("2026-11-02T00:30:00", zone = la))
        val november = PeriodRecaps.periods(dst, at("2026-12-10T12:00:00", la), la).months.first()
        val f = PeriodRecaps.figures(dst, november, at("2026-12-10T12:00:00", la), la, 36)
        assertEquals(2, f.days)
        assertEquals(2, f.streak)
        assertEquals(30L, f.words)
    }

    @Test fun `the streak is the longest inside the period, not the longest ever`() {
        val history = (1..9).map { note("2026-09-0${it}T09:00:00") } + three("2026-10-05") + note("2026-10-06T09:00:00") + note("2026-10-20T09:00:00")
        val now = "2026-11-20T12:00:00"
        assertEquals(2, figures(history, periods(history, now).months.first(), now).streak)
    }

    @Test fun `figures with no data are left out, never shown as zero`() {
        val history = three("2026-10-05").map { it.copy(durationMs = 0) }
        val now = "2026-11-20T12:00:00"
        val period = periods(history, now).months.single()
        val f = figures(history, period, now)
        assertNull("nothing was timed", f.savedMs)
        assertNull("no period before", f.change)
        assertNull("the comparison is off", figures(three("2026-10-05"), period, now, typing = 0).savedMs)
        val c: Context = ApplicationProvider.getApplicationContext()
        assertEquals(listOf("words", "days", "streak", "busiest", "longest"), recapRows(c, f).map { it.tag })
        assertNull(recapChangeLine(c, f))
    }

    @Test fun `the figures are the ones Insights gives, with the change against the period before`() {
        val history = three("2026-09-10", words = 100) + three("2026-10-10", words = 400)
        val now = "2026-11-20T12:00:00"
        val f = figures(history, periods(history, now).months.first(), now)
        val s = Insights.calculate(history, InsightGrain.MONTH, at(now), utc, offset = 1)
        assertEquals(s.words, f.words)
        assertEquals(s.timeSavedMs(36), f.savedMs)
        assertEquals(s.heatmap.busiest, f.busiest)
        assertEquals(400, f.longestWords)
        assertEquals(900L, f.change)
        val c: Context = ApplicationProvider.getApplicationContext()
        assertEquals("+900 words compared with September 2026.", recapChangeLine(c, f))
    }

    @Test fun `a year so far is compared with the same point last year`() {
        val history = three("2025-03-10", words = 10) + three("2025-12-30", words = 500) + three("2026-03-10", words = 20)
        val now = "2026-12-22T12:00:00"
        val year = periods(history, now).years.first()
        assertTrue(year.soFar)
        val f = figures(history, year, now)
        assertEquals("the end of last year is not the same point", 30L, f.change)
        val c: Context = ApplicationProvider.getApplicationContext()
        assertEquals("2026 so far", recapPeriodName(c, year))
        assertEquals("+30 words compared with the same point last year.", recapChangeLine(c, f))
    }

    @Test fun `meetings and shared audio are not counted`() {
        val others = listOf("meeting", "shared").flatMap { source -> three("2026-10-10").map { it.copy(id = UUID.randomUUID().toString(), source = source) } }
        assertTrue(periods(others, "2026-11-20T12:00:00").isEmpty)
    }

    @Test fun `a recap skips the word lists it never shows, and no other figure changes`() {
        val history = three("2026-10-10", words = 40)
        val now = at("2026-11-20T12:00:00")
        val full = Insights.calculate(history, InsightGrain.MONTH, now, utc, offset = 1)
        val light = Insights.calculate(history, InsightGrain.MONTH, now, utc, offset = 1, wordStats = false)
        assertTrue(full.wordLists.english.tokens > 0)
        assertEquals(InsightWordLists.EMPTY, light.wordLists)
        assertEquals(full.copy(wordLists = InsightWordLists.EMPTY, heatmap = light.heatmap), light)
    }

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun `private takes and takes made with history off are never saved, so no recap counts them`() = runBlocking {
        val app: Context = ApplicationProvider.getApplicationContext()
        app.appPrefs().edit().clear().commit()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "recap-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        three("2026-10-10").forEach { repo.save(it, repo.policy(privateSession = true)) }
        assertTrue(periods(repo.entries(), "2026-11-20T12:00:00").isEmpty)
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        three("2026-10-10").forEach { repo.save(it, repo.policy()) }
        assertTrue(periods(repo.entries(), "2026-11-20T12:00:00").isEmpty)
        app.appPrefs().edit().putBoolean("save_history", true).commit()
        three("2026-10-10").forEach { repo.save(it, repo.policy()) }
        assertFalse(periods(repo.entries(), "2026-11-20T12:00:00").isEmpty)
        repo.clear()
        assertTrue(periods(repo.entries(), "2026-11-20T12:00:00").isEmpty)
    }
}
