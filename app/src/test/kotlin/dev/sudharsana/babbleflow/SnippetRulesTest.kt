package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** ADR-010 BW-006: what a trigger, an expansion and a cue may be, and the collision table. */
class SnippetRulesTest {
    private fun s(id: String, trigger: String, expansion: String = "X") = Snippet(id, trigger, expansion, 1, 1)
    private fun check(c: Snippet, existing: List<Snippet> = emptyList(), cue: String = "snippet", command: String? = "BabbleScribe Command") = SnippetRules.check(c, existing, cue, command)

    @Test fun `triggers length, words and characters`() {
        val table = listOf(
            "my meeting link" to null, "ab" to null, "வணக்கம்" to null, "a".repeat(60) to null, "one two three four five six seven eight" to null,
            "" to SnippetRules.Problem.EMPTY, "   " to SnippetRules.Problem.EMPTY, "a" to SnippetRules.Problem.TOO_SHORT, "a".repeat(61) to SnippetRules.Problem.TOO_LONG,
            "one two three four five six seven eight nine" to SnippetRules.Problem.TOO_MANY_WORDS,
            "12345" to SnippetRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, "?!..." to SnippetRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, "12 34" to SnippetRules.Problem.ONLY_DIGITS_OR_PUNCTUATION,
            "line\nbreak" to SnippetRules.Problem.LINE_BREAK, "tab\there" to SnippetRules.Problem.LINE_BREAK,
            "bidi‮ text" to SnippetRules.Problem.HIDDEN_CHARACTERS, "zero​width" to SnippetRules.Problem.HIDDEN_CHARACTERS, "privateuse" to SnippetRules.Problem.HIDDEN_CHARACTERS,
            "con\u0007trol" to SnippetRules.Problem.HIDDEN_CHARACTERS, "latin‍joiner" to SnippetRules.Problem.HIDDEN_CHARACTERS,
        )
        table.forEach { (trigger, want) -> assertEquals(trigger, want, SnippetRules.checkTrigger(trigger)) }
    }
    @Test fun `Tamil joiners between letters are kept and Latin ones are refused`() {
        assertNull(SnippetRules.checkTrigger("க‌ஷ"))      // ZWNJ between Tamil letters
        assertEquals(SnippetRules.Problem.HIDDEN_CHARACTERS, SnippetRules.checkTrigger("ab‌ba"))
    }
    @Test fun `expansions length and characters, newline and tab allowed`() {
        assertNull(SnippetRules.checkExpansion("12 Rosewood Lane\nSpringfield\tUSA")); assertNull(SnippetRules.checkExpansion("x".repeat(4_000)))
        assertNull(SnippetRules.checkExpansion("😀 நான் வருவேன்"))
        assertEquals(SnippetRules.Problem.EMPTY, SnippetRules.checkExpansion("  \n ")); assertEquals(SnippetRules.Problem.TOO_LONG, SnippetRules.checkExpansion("x".repeat(4_001)))
        assertEquals(SnippetRules.Problem.HIDDEN_CHARACTERS, SnippetRules.checkExpansion("a‮b")); assertEquals(SnippetRules.Problem.HIDDEN_CHARACTERS, SnippetRules.checkExpansion("a\u0000b"))
        assertEquals("4000 emoji are 8000 units but 4000 code points", null, SnippetRules.checkExpansion("😀".repeat(4_000)))
    }
    @Test fun `text is stored NFC, never NFKC`() {
        assertEquals("é", SnippetRules.stored("é")); assertEquals("ﬁle ① ＠", SnippetRules.stored("ﬁle ① ＠")); assertEquals("a\nb\nc", SnippetRules.stored("a\r\nb\rc"))
    }

    // collisions

    @Test fun `a duplicate trigger after normalising is refused and names the other snippet`() {
        val r = check(s("new", "My  Meeting-Link!"), listOf(s("old", "my meeting link")))
        assertEquals(SnippetRules.Problem.DUPLICATE, r.problem); assertEquals("old", r.other)
        assertTrue("editing itself is not a duplicate", check(s("old", "my meeting link"), listOf(s("old", "my meeting link"))).ok)
    }
    @Test fun `a trigger that equals or contains the cue or the command phrase is refused`() {
        assertEquals(SnippetRules.Problem.CONTAINS_CUE, check(s("a", "snippet")).problem)
        assertEquals(SnippetRules.Problem.CONTAINS_CUE, check(s("a", "send my snippet now")).problem)
        assertTrue(check(s("a", "snippets are fun")).ok)
        assertEquals(SnippetRules.Problem.CONTAINS_COMMAND, check(s("a", "babblescribe command")).problem)
        assertEquals(SnippetRules.Problem.CONTAINS_COMMAND, check(s("a", "please BabbleScribe Command go")).problem)
        assertTrue("with voice commands off there is no command phrase", check(s("a", "babblescribe command"), command = null).ok)
    }
    @Test fun `an expansion containing the command phrase is refused`() {
        assertEquals(SnippetRules.Problem.EXPANSION_HAS_COMMAND, check(s("a", "my link", "do babblescribe command now")).problem)
        assertTrue(check(s("a", "my link", "do babblescribe commandos now")).ok)
    }
    @Test fun `an expansion the floating mic detector would read as a command is refused, whole word or not`() {
        // extractCommand has no word boundary: an expansion that STARTS with the phrase is a command.
        assertEquals(SnippetRules.Problem.EXPANSION_HAS_COMMAND, check(s("a", "my link", "BabbleScribe Commands are listed at example.org")).problem)
        // extractTrailingCommand fails on Tamil vowel signs: the phrase கட்டள ends inside கட்டளை.
        assertEquals(SnippetRules.Problem.EXPANSION_HAS_COMMAND, SnippetRules.check(Snippet("a", "my link", "இது கட்டளை பட்டியல்", 1, 1), emptyList(), "snippet", "கட்டள").problem)
    }
    @Test fun `a prefix trigger and a one word trigger are allowed with a warning`() {
        val r = check(s("n", "my link"), listOf(s("o", "my link home")))
        assertTrue(r.ok); assertEquals(listOf(SnippetRules.Warning.LONGER_WINS), r.warnings)
        assertEquals(listOf(SnippetRules.Warning.ONE_WORD), check(s("n", "address")).warnings)
        assertEquals(emptyList<SnippetRules.Warning>(), check(s("n", "my address")).warnings)
        val both = check(s("n", "link"), listOf(s("o", "link home")))
        assertEquals(setOf(SnippetRules.Warning.LONGER_WINS, SnippetRules.Warning.ONE_WORD), both.warnings.toSet())
    }
    @Test fun `at most 200 snippets`() {
        val existing = (1..200).map { s("i$it", "trigger number $it") }
        assertEquals(SnippetRules.Problem.TOO_MANY_SNIPPETS, check(s("new", "one more trigger"), existing).problem)
        assertTrue(check(s("i5", "trigger number five edited"), existing).ok)
    }
    @Test fun `the cue is checked against every snippet and the command phrase`() {
        val items = listOf(s("a", "send snippet now"), s("b", "my link"))
        val r = SnippetRules.checkCue("snippet", items, null)
        assertEquals(SnippetRules.Problem.CUE_COLLIDES, r.problem); assertEquals("a", r.other)
        assertTrue(SnippetRules.checkCue("shortcut", items, "BabbleScribe Command").ok)
        assertTrue(SnippetRules.checkCue("குறுக்கு", items, null).ok)
        assertEquals(SnippetRules.Problem.CUE_IS_COMMAND, SnippetRules.checkCue("babblescribe command", emptyList(), "BabbleScribe Command").problem)
        assertEquals(SnippetRules.Problem.CUE_IS_COMMAND, SnippetRules.checkCue("command", emptyList(), "BabbleScribe Command").problem)
        assertEquals(SnippetRules.Problem.EMPTY, SnippetRules.checkCue(" ", items, null).problem); assertEquals(SnippetRules.Problem.TOO_SHORT, SnippetRules.checkCue("a", items, null).problem)
        assertEquals(SnippetRules.Problem.TOO_MANY_WORDS, SnippetRules.checkCue("a b c d", items, null).problem); assertEquals(SnippetRules.Problem.HIDDEN_CHARACTERS, SnippetRules.checkCue("a‮b", items, null).problem)
        assertEquals(SnippetRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, SnippetRules.checkCue("123", items, null).problem)
    }
    @Test fun `restored items are checked again one by one against those already accepted`() {
        val items = listOf(s("a", "my link"), s("b", "MY  link"), s("c", "ok one", "babblescribe command"), s("a", "other thing"), s("d", "send snippet now"), s("e", "fine one"))
        val (accepted, refused) = SnippetRules.revalidate(items, "snippet", "BabbleScribe Command")
        assertEquals(listOf("a", "e"), accepted.map { it.id }); assertEquals(listOf("b", "c", "a", "d"), refused)
    }
    @Test fun `a snippet never prints its trigger or expansion`() {
        assertFalse(s("id1", "secret trigger", "secret expansion").toString().contains("secret"))
    }
}
