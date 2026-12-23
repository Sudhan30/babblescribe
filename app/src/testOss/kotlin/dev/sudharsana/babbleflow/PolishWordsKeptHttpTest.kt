package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** An opening or quote marks the speaker said stay in the polished text, whichever way it was polished. */
class PolishWordsKeptHttpTest : PolishStylesFixture() {
    private val said = "Here is the result: we won the bid."
    private val quoted = "\"Stop,\" he said. \"Go.\""

    @Test fun `a connection keeps an opening and quote marks the speaker said`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo()
            val route = route(server)
            for (text in listOf(said, "Cleaned text: we ship on Monday.", quoted)) {
                val result = clean(route, text)
                assertEquals("cleaned", result.outcome); assertEquals(text, result.text)
            }
        }
    }
    @Test fun `an opening and quote marks the model added are still removed`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "Here is the text: \"We won the bid.\"" }
            assertEquals("We won the bid.", clean(route(server), "we won the bid").text)
        }
    }
    @Test fun `the paired server path keeps them`() {
        MockWebServer().use { server ->
            server.dispatcher = Paired(oldCaps) { ok(it.getString("text")) }
            pair(server)
            val route = CleanupRouting.capture(c)!!
            assertEquals(said, clean(route, said).text); assertEquals(quoted, clean(route, quoted).text)
        }
    }
    @Test fun `the Custom path keeps them`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo()
            style(PolishStyles.CUSTOM, "Make it tidy")
            val route = route(server)
            assertEquals(said, clean(route, said).text); assertEquals(quoted, clean(route, quoted).text)
        }
    }
}
