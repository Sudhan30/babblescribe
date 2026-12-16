package dev.sudharsana.babbleflow

import android.content.Context
import android.content.res.Configuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.TimeZone

/**
 * A dictation with no stored call rows tells the user which controls remove call details. The two names come from the controls' own label strings, so
 * the sentence cannot name a control that was renamed or removed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictationBreakdownNoRowsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val tags = listOf("en", "es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")

    private fun contextFor(tag: String): Context {
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return app.createConfigurationContext(config)
    }

    private val linkedEntry = TranscriptEntry(
        id = "note-1", createdAt = 1_762_309_920_000L, text = "x", original = "x", durationMs = 12_000, recognitionMs = 3200, textProcessingMs = 1100,
        usageRunId = "run-1",
    )

    private fun noteIn(tag: String): String {
        val ctx = contextFor(tag)
        val locale = Locale.forLanguageTag(tag)
        return DictationBreakdown.build(ctx, linkedEntry, emptyList(), emptyMap(), locale, TimeZone.getTimeZone("UTC")).costNote!!
    }

    @Test fun `English names Delete all notes and Clear usage record`() {
        assertEquals(
            "No call record is stored for this dictation. Call details are kept for 90 days, and Delete all notes or Clear usage record removes them.",
            noteIn("en"),
        )
    }

    @Test fun `the line holds the exact current labels of both controls in every language`() {
        for (tag in tags) {
            val ctx = contextFor(tag)
            val note = noteIn(tag)
            val notes = ctx.getString(R.string.notes_delete_all)
            val usage = ctx.getString(R.string.l10n_set_usage_clear_button)
            assertTrue("$tag: missing '$notes' in: $note", note.contains(notes))
            assertTrue("$tag: missing '$usage' in: $note", note.contains(usage))
            assertTrue("$tag: the notes control comes first in: $note", note.indexOf(notes) < note.indexOf(usage))
            assertFalse("$tag: a placeholder was left in: $note", note.contains("%"))
            assertFalse("$tag: the line was built without its labels: $note", note.contains("\$s"))
        }
    }

    @Test fun `the labels follow the language and are not the English ones outside English`() {
        val english = noteIn("en")
        for (tag in tags.drop(1)) assertNotEquals("$tag shows the English line", english, noteIn(tag))
        assertTrue(noteIn("fr").contains("Supprimer toutes les notes"))
        assertTrue(noteIn("ja").contains("すべてのノートを削除"))
    }

    @Test fun `the string takes exactly two placeholders in every language and the old control name is gone`() {
        for (tag in tags) {
            val raw = contextFor(tag).getString(R.string.l10n_st_bd_no_rows)
            assertEquals("$tag: first placeholder", 1, Regex("%1\\\$s").findAll(raw).count())
            assertEquals("$tag: second placeholder", 1, Regex("%2\\\$s").findAll(raw).count())
            assertEquals("$tag: placeholder count", 2, Regex("%(\\d+\\\$)?[a-zA-Z%]").findAll(raw).count())
        }
        assertFalse(contextFor("en").getString(R.string.l10n_st_bd_no_rows).contains("Clear history"))
    }
}
