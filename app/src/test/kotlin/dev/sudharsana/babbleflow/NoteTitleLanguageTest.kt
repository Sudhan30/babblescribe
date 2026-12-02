package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** Section 6 of the design: one order for the language later steps use. */
class NoteTitleLanguageTest {
    private fun note(reported: String?, requested: String?) = TranscriptEntry(text = "hello", reportedLanguage = reported, requestedLanguage = requested)

    @Test fun `the title language is the reported one first`() {
        assertEquals("en", NoteTitleLanguage.of(note("en", "ta"), pairActive = true))
        assertEquals("en", NoteTitleLanguage.of(note("en", "ta"), pairActive = false))
    }

    @Test fun `with an active pair the requested language comes before auto`() {
        // IndicConformer and Parakeet report no language, so a Tamil note would otherwise be titled with no language at all.
        assertEquals("ta", NoteTitleLanguage.of(note(null, "ta"), pairActive = true))
    }

    @Test fun `without an active pair a note with no reported language is auto, as it always was`() {
        assertEquals("auto", NoteTitleLanguage.of(note(null, "ta"), pairActive = false))
        assertEquals("auto", NoteTitleLanguage.of(note(null, null), pairActive = true))
    }

    @Test fun `the route's requested language follows the first step, then the pair language, then the one saved language`() {
        val server = ServerConfig("https://speech.example", "m", "fr", true, allowNoKey = true)
        assertEquals("fr", StudioRoute(false, "m", "p", server = server, languages = setOf("ta"), pairLanguage = "ta").requestedLanguage())
        assertEquals("ta", StudioRoute(false, "m", "p", server = server.copy(language = "auto"), languages = setOf("en"), pairLanguage = "ta").requestedLanguage())
        assertEquals("en", StudioRoute(false, "m", "p", languages = setOf("en")).requestedLanguage())
        assertNull(StudioRoute(false, "m", "p", languages = setOf("en", "ta")).requestedLanguage())
        assertNull(StudioRoute(false, "m", "p").requestedLanguage())
    }
}
