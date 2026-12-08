package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** ADR-010 H4 against mock servers on plain HTTP (the oss build): the real requests, the strict check and the usage rows. */
class TidyRunHttpTest : PolishStylesFixture() {
    private fun run(style: String, note: String, privateSession: Boolean = false) = runBlocking { TidyRun.run(c, style, note, privateSession, epoch = 1) }

    @Test fun `a note is one request and one polish row, with no dictionary`() {
        MockWebServer().use { server ->
            val echo = Echo { "Buy milk." }; server.dispatcher = echo; route(server)
            val r = run(PolishStyles.LIGHT, "um buy milk")
            assertTrue(r.keepable); assertEquals("Buy milk.", r.after); assertEquals(PolishStyles.LIGHT, r.style)
            assertEquals(1, echo.bodies.size); assertEquals(0, echo.user(0).getJSONArray("dictionary").length())
            assertEquals(listOf("polish"), sink.rows.map { it.feature }); assertTrue(sink.privates.isEmpty())
        }
    }
    @Test fun `in a Private session the row goes to the totals only`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "Buy milk." }; route(server)     // a localhost step is an own network step
            assertTrue(run(PolishStyles.POLISHED, "um buy milk", privateSession = true).keepable)
            assertTrue(sink.rows.isEmpty()); assertEquals(1, sink.privates.size)
        }
    }
    @Test fun `the strict check rejects a dropped negation, an invented number and lost Tamil script`() {
        val cases = listOf(
            "I do not want to go on Monday" to "I want to go on Monday.",
            "Buy milk on Monday" to "Buy 3 milk on Monday.",
            "நான் நாளை வருவேன் okay" to "I will come tomorrow okay.",
        )
        for ((note, bad) in cases) {
            MockWebServer().use { server ->
                server.dispatcher = Echo { bad }; route(server)
                for (style in listOf(PolishStyles.LIGHT, PolishStyles.POLISHED)) {
                    val r = run(style, note)
                    assertFalse("$style: $bad", r.keepable); assertNull(r.after)
                    assertTrue(r.line, r.line.startsWith("Nothing changed"))
                }
            }
        }
    }
    @Test fun `a good answer to the same notes is accepted, so the fixtures prove the check and not the plumbing`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { it.replaceFirstChar { ch -> ch.uppercase() } + "." }; route(server)
            assertTrue(run(PolishStyles.LIGHT, "i do not want to go on Monday").keepable)
        }
    }
    @Test fun `the paired old server runs Polished as Light, sends no style, and the result is filed as light`() {
        MockWebServer().use { server ->
            pair(server); val paired = Paired(oldCaps) { ok("Buy milk.") }; server.dispatcher = paired
            val r = run(PolishStyles.POLISHED, "um buy milk")
            assertTrue(r.keepable); assertEquals(PolishStyles.LIGHT, r.style)
            assertEquals("Accepted · your paired server ran Light polish instead", r.line)
            assertFalse(paired.cleanup.single().has("style")); assertEquals(listOf("polish"), sink.rows.map { it.feature })
        }
    }
    @Test fun `a long note runs per section and a rejected section gives a partial result`() {
        MockWebServer().use { server ->
            val echo = Echo { if (it.contains("ZZZ")) "$it 99" else it.trim() + "." }; server.dispatcher = echo; route(server)
            val note = (1..200).joinToString(" ") { "alpha$it" } + " " + (1..200).joinToString(" ") { "beta$it" } + " ZZZ"
            assertTrue(note.length > FaithfulCleanup.SECTION_CHARS)
            val r = run(PolishStyles.LIGHT, note)
            assertTrue("sections: ${echo.bodies.size}", echo.bodies.size >= 2)
            assertTrue(r.line, r.keepable); assertNotNull(r.partial); assertTrue(r.partial!!.endsWith("parts tidied · the rest kept as it was"))
            assertEquals(echo.bodies.size, sink.rows.size)
        }
    }
    @Test fun `nothing is stored by a tidy run`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "Buy milk." }; route(server)
            awaitStartupStamp(c)
            val before = c.appPrefs().all.toMap()
            run(PolishStyles.LIGHT, "um buy milk")
            assertEquals(before, c.appPrefs().all.toMap())
        }
    }
    @Test fun `a long note returned unchanged gets no extra line breaks and offers no Keep`() {
        MockWebServer().use { server ->
            // The model trims every part, as models do. The note's own spacing must come back exactly.
            val echo = Echo { it.trim() }; server.dispatcher = echo; route(server)
            val note = (1..260).joinToString(" ") { "alpha$it" } + "\n\n" + (1..260).joinToString(" ") { "beta$it" } + " end."
            assertTrue(note.length > 2 * FaithfulCleanup.SECTION_CHARS)
            val r = run(PolishStyles.LIGHT, note)
            assertTrue("parts: ${echo.bodies.size}", echo.bodies.size >= 3)
            assertFalse(r.line, r.keepable); assertEquals(TidyRun.UNCHANGED, r.line); assertNull(r.after)
        }
    }
    @Test fun `a long note with one real change keeps its own spacing around it`() {
        MockWebServer().use { server ->
            val echo = Echo { if (it.contains("alpha1 ")) it.trim().replaceFirst("alpha1 ", "Alpha1, ") else it.trim() }; server.dispatcher = echo; route(server)
            val note = (1..260).joinToString(" ") { "alpha$it" } + "\n\n" + (1..260).joinToString(" ") { "beta$it" } + " end."
            val r = run(PolishStyles.LIGHT, note)
            assertTrue(r.line, r.keepable)
            assertEquals(note.replaceFirst("alpha1 ", "Alpha1, "), r.after)
        }
    }
}
