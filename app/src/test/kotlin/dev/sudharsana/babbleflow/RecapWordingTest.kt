package dev.sudharsana.babbleflow

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.Locale

/** The sentences a recap and the Insights comparison build, in the phone's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecapWordingTest {
    private fun context(qualifier: String): Context {
        RuntimeEnvironment.setQualifiers("+$qualifier")
        return ApplicationProvider.getApplicationContext()
    }

    private fun figures(grain: InsightGrain, change: Long, soFar: Boolean = false) = RecapFigures(
        RecapPeriod(grain, LocalDate.of(2026, if (grain == InsightGrain.YEAR) 1 else 9, 1), if (soFar) 0 else 1, soFar),
        words = 1, savedMs = null, typingWpm = 36, days = 1, streak = 1, busiest = null, longestWords = 1, change = change,
    )

    private fun line(qualifier: String, grain: InsightGrain, change: Long, soFar: Boolean = false) =
        recapChangeLine(context(qualifier), figures(grain, change, soFar))!!

    @Test fun `a fall in words takes the plural of its size`() {
        fun words(q: String, n: Long) = wordsLabel(context(q), n, n.toString())
        assertEquals("-1 word", words("en", -1))
        assertEquals("-2 words", words("en", -2))
        assertEquals("-1200 words", words("en", -1200))
        assertEquals("-2 mots", words("fr", -2))
        assertEquals("-1200 mots", words("fr", -1200))
        assertEquals("-2 palavras", words("pt-rBR", -2))
        assertEquals("-2 слова", words("ru", -2))
        assertEquals("-21 слово", words("ru", -21))
        assertEquals("-5 слов", words("ru", -5))
    }

    @Test fun `a month inside a sentence is written as that language writes it mid sentence`() {
        assertEquals("+2 palabras en comparación con el periodo: agosto de 2026.", line("es", InsightGrain.MONTH, 2))
        assertTrue(line("fr", InsightGrain.MONTH, 2).endsWith("à la période : août 2026."))
        assertTrue(line("it", InsightGrain.MONTH, 2).endsWith("rispetto al periodo: agosto 2026."))
        // The space before "г." is a no break space in the platform's date data.
        assertTrue(line("ru", InsightGrain.MONTH, 2).contains(Regex("август 2026[ \\u00A0\\u202F]г\\.$")))
        // In a title the month still starts with a capital.
        context("es")
        assertEquals("Septiembre de 2026", recapDateName(InsightGrain.MONTH, LocalDate.of(2026, 9, 1)))
        // The platform leaves Portuguese months in lower case even at the start of a title.
        context("pt-rBR")
        assertEquals("Setembro de 2026", recapDateName(InsightGrain.MONTH, LocalDate.of(2026, 9, 1)))
    }

    @Test fun `the same point last year is one whole sentence in every language`() {
        val expected = mapOf(
            "en" to "+2 words compared with the same point last year.",
            "es" to "+2 palabras en comparación con el mismo momento del año pasado.",
            "fr" to "+2 mots par rapport au même moment l’année dernière.",
            "it" to "+2 parole rispetto allo stesso momento dell’anno scorso.",
            "ja" to "昨年の同じ時点と比べて+2語。",
            "pt-rBR" to "+2 palavras em comparação com o mesmo momento do ano passado.",
            "ru" to "+2 слова по сравнению с тем же периодом прошлого года.",
            "tr" to "Geçen yılın aynı dönemine göre +2 sözcük.",
            "zh-rCN" to "与去年同期相比+2 词。",
        )
        expected.forEach { (qualifier, sentence) ->
            val words = wordsLabel(context(qualifier), 2L, "+2")
            val wanted = if (qualifier == "zh-rCN") "与去年同期相比$words。" else sentence
            assertEquals(qualifier, wanted, line(qualifier, InsightGrain.YEAR, 2, soFar = true))
        }
    }
}
