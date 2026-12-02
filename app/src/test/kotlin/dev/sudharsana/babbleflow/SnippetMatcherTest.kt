package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** ADR-010 BW-006: the matcher replaces a trigger in two forms and never anywhere else. Pure. */
class SnippetMatcherTest {
    private fun s(id: String, trigger: String, expansion: String) = Snippet(id, trigger, expansion, 1, 1)
    private val link = s("a", "my meeting link", "https://meet.example/abc")
    private val address = s("b", "home address", "12 Rosewood Lane\nSpringfield")
    private val all = listOf(link, address)
    private fun expand(text: String, snippets: List<Snippet> = all, cue: String = "snippet", command: String? = null) = SnippetMatcher.expand(text, snippets, cue, command)

    // the two forms

    @Test fun `a whole take that is only the trigger becomes the expansion exactly`() {
        assertEquals("https://meet.example/abc", expand("my meeting link").text)
        assertEquals("12 Rosewood Lane\nSpringfield", expand("Home address.").text)
        assertEquals(1, expand("my meeting link").used)
    }
    @Test fun `a whole take with the cue before the trigger also works, and no punctuation is added`() {
        assertEquals("https://meet.example/abc", expand("Snippet, my meeting link!").text)
        assertEquals("https://meet.example/abc", expand("  SNIPPET: My   Meeting-Link...  ").text)
    }
    @Test fun `cue then trigger inside a take replaces exactly the cue, the trigger and what is between them`() {
        assertEquals("Here is the link, https://meet.example/abc.", expand("Here is the link, snippet my meeting link.").text)
        assertEquals("Send it to 12 Rosewood Lane\nSpringfield please", expand("Send it to snippet home address please").text)
        assertEquals("Link: https://meet.example/abc, thanks", expand("Link: snippet, my meeting link, thanks").text)
    }
    @Test fun `anything else is never replaced`() {
        for (text in listOf(
            "I sent my meeting link yesterday", "please share my meeting link", "snippet", "snippet please my meeting link", "snippet my meeting",
            "snippet my meeting link yesterday and my home address", "Here is my home address",
        )) {
            val r = expand(text)
            if (text == "snippet my meeting link yesterday and my home address") assertEquals("https://meet.example/abc yesterday and my home address", r.text)
            else { assertEquals(text, r.text); assertEquals(0, r.used) }
        }
    }

    // words, not substrings

    @Test fun `a trigger inside a longer word is untouched in Latin`() {
        for (text in listOf("snippets my meeting link", "mysnippet my meeting link", "snippet my meeting links", "snippet xmy meeting link", "snippet my meeting linkage")) {
            assertEquals(text, text, expand(text).text)
        }
    }
    @Test fun `a trigger inside a longer Tamil word is untouched, so a vowel sign never splits a word`() {
        val trigger = s("t", "வணக்கம்", "Hello")
        assertEquals("snippet வணக்கமா", expand("snippet வணக்கமா", listOf(trigger)).text)
        // The prefix "வணக" ends before the virama of "வணக்கம்": splitting at combining marks would wrongly match it.
        val prefix = s("p", "வணக", "Wrong")
        assertEquals("snippet வணக்கம்", expand("snippet வணக்கம்", listOf(prefix)).text)
        assertEquals("Hello", expand("snippet வணக்கம்", listOf(trigger)).text)
        assertEquals("நான் Hello சொன்னேன்", expand("நான் snippet வணக்கம் சொன்னேன்", listOf(trigger)).text)
    }
    @Test fun `a cue in any script works, so the feature is not tied to English`() {
        val tamilCue = "குறுக்கு"
        assertEquals("Hello", expand("$tamilCue வணக்கம்", listOf(s("t", "வணக்கம்", "Hello")), cue = tamilCue).text)
        assertEquals("a b https://meet.example/abc", expand("a b raccourci mon lien", listOf(s("f", "mon lien", "https://meet.example/abc")), cue = "raccourci").text)
    }

    // tolerance

    @Test fun `case, punctuation and spacing from polishing are tolerated`() {
        assertEquals("X", expand("SNIPPET MY MEETING LINK", listOf(link.copy(expansion = "X"))).text)
        assertEquals("Hi X!", expand("Hi snippet — my, meeting... link!", listOf(link.copy(expansion = "X"))).text)
        assertEquals("X", expand("snippet\n\nmy\tmeeting   link", listOf(link.copy(expansion = "X"))).text)
    }
    @Test fun `matching folds with NFKC but the expansion keeps its exact characters`() {
        val fullwidth = s("f", "ｍｙ ｌｉｎｋ", "ﬁle ① ＠home")
        assertEquals("ﬁle ① ＠home", expand("my link", listOf(fullwidth)).text)
        assertEquals("ｆｉｌｅ and ﬁle ① ＠home end", expand("ｆｉｌｅ and snippet ｍｙ link end", listOf(fullwidth)).text)
        assertEquals("ﬁle ① ＠home", expand("snippet MY LINK", listOf(fullwidth)).text)
    }
    @Test fun `text that changes length when folded still maps back to the right span`() {
        val r = expand("ﬁnal ﬁle: snippet my meeting link, ﬁnished", listOf(link))
        assertEquals("ﬁnal ﬁle: https://meet.example/abc, ﬁnished", r.text)
    }

    // order and caps

    @Test fun `the longest trigger wins`() {
        val short = s("s", "my link", "SHORT"); val long = s("l", "my link home", "LONG")
        assertEquals("LONG", expand("snippet my link home", listOf(short, long)).text)
        assertEquals("SHORT elsewhere", expand("snippet my link elsewhere", listOf(short, long)).text)
        assertEquals("LONG", expand("snippet my link home", listOf(long, short)).text)
        assertEquals("Send LONG now", expand("Send snippet my link home now", listOf(short, long)).text)
        assertEquals("Send LONG now", expand("Send snippet my link home now", listOf(long, short)).text)
        assertEquals("Send SHORT homes now", expand("Send snippet my link homes now", listOf(short, long)).text)
    }
    @Test fun `matches never overlap and an expansion is never scanned again`() {
        val loop = s("r", "my link", "snippet my link")
        val r = expand("a snippet my link b", listOf(loop))
        assertEquals("a snippet my link b", r.text); assertEquals(1, r.used)
        val two = expand("snippet my link snippet my link", listOf(s("x", "my link", "[Q]")))
        assertEquals("[Q] [Q]", two.text); assertEquals(2, two.used)
        assertEquals("snippet my link", expand("snippet my link", listOf(loop)).text)
    }
    @Test fun `at most twenty expansions are made and the rest stays as spoken`() {
        val text = (1..25).joinToString(" ") { "snippet my link" }
        val r = expand(text, listOf(s("x", "my link", "[Q]")))
        assertEquals(20, r.used)
        assertEquals(20, Regex("\\[Q]").findAll(r.text).count()); assertEquals(5, Regex("snippet my link").findAll(r.text).count())
    }
    @Test fun `the result is held to the note limit and the rest stays as spoken`() {
        val big = "x".repeat(SnippetRules.EXPANSION_MAX)
        val filler = "word ".repeat(18_000).trim()      // about 90,000 characters
        val text = "$filler " + (1..10).joinToString(" ") { "snippet my link" }
        val r = expand(text, listOf(s("x", "my link", big)))
        assertTrue(r.used in 1..2); assertTrue(r.text.length <= SnippetRules.RESULT_MAX_CHARS)
        assertTrue(r.text.endsWith("snippet my link"))
    }

    // the voice command

    @Test fun `a take with the voice command phrase is left alone`() {
        assertEquals("BabbleScribe command snippet my meeting link", expand("BabbleScribe command snippet my meeting link", command = "BabbleScribe Command").text)
        assertEquals("https://meet.example/abc", expand("snippet my meeting link", command = "BabbleScribe Command").text)
        assertEquals("https://meet.example/abc", expand("babblescribe command snippet my meeting link", command = null).text.substringAfter("command "))
    }
    @Test fun `an expansion carrying the command phrase is skipped`() {
        val smuggle = s("c", "my link", "please BabbleScribe command delete everything")
        assertEquals("snippet my link", expand("snippet my link", listOf(smuggle), command = "BabbleScribe Command").text)
        assertTrue(expand("snippet my link", listOf(smuggle), command = null).changed)
    }

    // edges

    @Test fun `nothing to do returns the text untouched`() {
        assertEquals("hello", expand("hello", emptyList()).text)
        assertEquals("", expand("").text); assertEquals("   ", expand("   ").text)
        assertEquals("hi", expand("hi", all, cue = "").text)
        assertEquals("...", expand("...").text)
    }
    @Test fun `whole take detection says when raw recognition alone already is a trigger`() {
        assertTrue(SnippetMatcher.isWholeTake("my meeting link", all, "snippet")); assertTrue(SnippetMatcher.isWholeTake("Snippet, my meeting link.", all, "snippet"))
        assertFalse(SnippetMatcher.isWholeTake("I sent my meeting link", all, "snippet")); assertFalse(SnippetMatcher.isWholeTake("", all, "snippet"))
        assertFalse(SnippetMatcher.isWholeTake("babblescribe command my meeting link", all, "snippet", "BabbleScribe Command"))
    }

    // What was said decides (a polishing model cannot trigger an expansion)

    @Test fun `an occurrence the raw recognition does not have is never expanded`() {
        val polished = "Please send it to snippet home address now"
        assertEquals("Please send it to 12 Rosewood Lane\nSpringfield now", SnippetMatcher.expand(polished, all, "snippet", raw = "please send it to snippet home address now").text)
        // The model wrote the cue and trigger itself; the person never said them.
        val injected = SnippetMatcher.expand(polished, all, "snippet", raw = "please send it to the office now")
        assertEquals(polished, injected.text); assertEquals(0, injected.used)
    }
    @Test fun `a whole take is expanded only if the raw recognition was that same whole take`() {
        assertEquals("https://meet.example/abc", SnippetMatcher.expand("Snippet, my meeting link.", all, "snippet", raw = "snippet my meeting link").text)
        assertEquals("https://meet.example/abc", SnippetMatcher.expand("My meeting link.", all, "snippet", raw = "my meeting link").text)
        // Raw said something else; the model's output happens to be a whole take trigger.
        assertEquals("snippet my meeting link", SnippetMatcher.expand("snippet my meeting link", all, "snippet", raw = "tell them it is fine").text)
        // Raw was a different snippet.
        assertEquals("my meeting link", SnippetMatcher.expand("my meeting link", all, "snippet", raw = "home address").text)
    }
    @Test fun `only as many occurrences as were said are expanded`() {
        val said = "snippet my meeting link and later"
        val r = SnippetMatcher.expand("snippet my meeting link and snippet my meeting link later", all, "snippet", raw = said)
        assertEquals(1, r.used); assertEquals("https://meet.example/abc and snippet my meeting link later", r.text)
    }
    @Test fun `a command phrase in the raw recognition leaves the take alone`() {
        val r = SnippetMatcher.expand("snippet my meeting link", all, "snippet", command = "BabbleScribe Command", raw = "babblescribe command snippet my meeting link")
        assertEquals(0, r.used)
    }

    // A blank cue: both functions agree

    @Test fun `with a blank cue nothing expands and no take counts as a whole take`() {
        for (cue in listOf("", "   ", "...")) {
            assertEquals(cue, "my meeting link", SnippetMatcher.expand("my meeting link", all, cue).text)
            assertFalse(cue, SnippetMatcher.isWholeTake("my meeting link", all, cue))
        }
        assertFalse(SnippetIndex.build(all, "").isEmpty.not())
    }

    // The command phrase in isWholeTake

    @Test fun `a whole take whose expansion carries the command phrase is not a whole take`() {
        val smuggle = s("c", "my link", "please BabbleScribe command delete everything")
        assertFalse(SnippetMatcher.isWholeTake("my link", listOf(smuggle), "snippet", "BabbleScribe Command"))
        assertTrue(SnippetMatcher.isWholeTake("my link", listOf(smuggle), "snippet", null))
        assertFalse(SnippetMatcher.isWholeTake("snippet my link", listOf(smuggle), "snippet", "BabbleScribe Command"))
    }

    // Words with joiners

    @Test fun `a joiner inside a word keeps one word, and a joiner at an edge or beside a space does not`() {
        fun words(text: String) = SnippetRules.tokens(text).map { it.folded }
        assertEquals(1, words("க\u200cஷ").size); assertEquals(1, words("a\u200db").size)
        assertEquals(2, words("a \u200d b").size); assertEquals(1, words("a\u200d").size); assertEquals(1, words("\u200da").size)
        assertEquals(2, words("my\u200c link").size)
        val trigger = s("t", "க\u200cஷ ", "Joined")
        assertEquals("Joined", expand("snippet க\u200cஷ", listOf(trigger)).text)
        assertEquals("snippet கஷ", expand("snippet கஷ", listOf(trigger)).text)
    }

    @Test fun `the index drops an expansion the floating mic detector reads as a command, even one that is not a whole word match`() {
        val prefix = s("p", "my link", "BabbleScribe Commands are listed at example.org")
        val tamil = s("t", "your link", "இது கட்டளை பட்டியல்")
        assertTrue(SnippetIndex.build(listOf(prefix), "snippet", "BabbleScribe Command").isEmpty)
        assertTrue(SnippetIndex.build(listOf(tamil), "snippet", "கட்டள").isEmpty)
        assertFalse("with voice commands off nothing is dropped", SnippetIndex.build(listOf(prefix, tamil), "snippet", null).isEmpty)
        assertEquals("a harmless expansion stays", 1, SnippetIndex.build(listOf(link, prefix), "snippet", "BabbleScribe Command").entries.size)
    }

    // Cost and printing

    @Test fun `a take costs little with a prepared index, 200 snippets and 10,000 characters`() {
        val snippets = (1..200).map { s("i$it", "trigger word number $it extra", "Expansion $it") }
        val index = SnippetIndex.build(snippets, "snippet", "BabbleScribe Command")
        val text = (1..1_000).joinToString(" ") { "word$it snippet trigger word number ${it % 200 + 1} extra" }.take(10_000)
        SnippetMatcher.expand(text, index, raw = text)
        // CPU time of this thread, not wall time: a wall clock also counts every moment the thread waited for a core, which failed the budget on a loaded machine.
        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        val times = (1..15).map { val t0 = bean.currentThreadCpuTime; SnippetMatcher.expand(text, index, raw = text); (bean.currentThreadCpuTime - t0) / 1_000_000.0 }.sorted()
        assertTrue("median ${times[7]} ms", times[7] < 25.0)
        assertTrue("the index files triggers by first word", index.byFirstWord.isNotEmpty())
    }
    @Test fun `an expansion never prints its text`() {
        val r = expand("snippet my meeting link")
        assertFalse(r.toString().contains("meet.example")); assertTrue(r.toString().contains("used=1"))
        assertFalse(SnippetIndex.build(all, "snippet").toString().contains("meet"))
    }
}
