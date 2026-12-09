package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.TimeZone

/** A skipped step reads "Skipped, <reason>": the reason after the comma starts in lower case and is the same words the note page shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationBreakdownSkipReasonTest {
    private val c get() = RuntimeEnvironment.getApplication()

    private fun skippedLine(locale: Locale): String {
        val step = SpeechStepRow(1, 1, "Sarvam", "m1", SpeechStepRow.SKIPPED, "model_language", null, 0, 12_000, false)
        val entry = TranscriptEntry(id = "n1", createdAt = 1_762_309_920_000L, text = "x", original = "x", durationMs = 12_000, speechSteps = listOf(step))
        val x = DictationBreakdown.build(c, entry, null, emptyMap(), locale, TimeZone.getTimeZone("UTC"))
        return x.speech.single().lines.single { it.contains(c.getString(R.string.trace_skipped, "")) }
    }

    private fun check(locale: Locale, wantLine: String) {
        val line = skippedLine(locale)
        val reason = skipLabel(c, "model_language")
        assertEquals(c.getString(R.string.trace_skip_model_language), reason)
        assertEquals(wantLine, line)
        val afterComma = line.substringAfter(", ")
        assertEquals(reason, afterComma)
        assertTrue("the reason must start in lower case: $afterComma", afterComma.first().isLowerCase())
    }

    @Test @Config(qualifiers = "en") fun `the model language reason after the comma is lower case and the note page wording in English`() =
        check(Locale.ENGLISH, "Result: Skipped, the model does not cover this language")

    @Test @Config(qualifiers = "fr") fun `the model language reason after the comma is lower case and the note page wording in French`() =
        check(Locale.FRENCH, "Résultat : Ignoré, le modèle ne couvre pas cette langue")
}
