package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** ADR-010 BW-007 H12: what a dictionary entry may be and which pairs collide. Pure. */
class DictionaryRulesTest {
    private fun e(term: String, vararg aliases: String) = Dictionary.Entry(term, aliases.toList())
    private val existing = listOf(e("Sudharsana", "Sudarsana"), e("Kubera"))
    private fun check(entry: Dictionary.Entry, list: List<Dictionary.Entry> = existing) = DictionaryRules.check(entry, list)

    @Test fun `a plain term is fine and a pipe or a line break is refused because they are the line format`() {
        assertTrue(check(e("Babble Scribe")).ok)
        assertEquals(DictionaryRules.Problem.SEPARATOR, check(e("a|b")).problem)
        assertEquals(DictionaryRules.Problem.SEPARATOR, check(e("a\nb")).problem)
        assertEquals(DictionaryRules.Problem.SEPARATOR, check(e("Term", "x|y")).problem)
    }
    @Test fun `a comma in an alias is refused because it separates aliases`() {
        assertEquals(DictionaryRules.Problem.ALIAS_HAS_COMMA, check(e("Term", "one, two")).problem)
        assertTrue("a comma in the term itself is allowed", check(e("Smith, John")).ok)
    }
    @Test fun `length words hidden characters and only digits are refused`() {
        assertEquals(DictionaryRules.Problem.EMPTY, check(e("  ")).problem)
        assertEquals(DictionaryRules.Problem.TOO_LONG, check(e("a".repeat(101))).problem)
        assertEquals(DictionaryRules.Problem.TOO_MANY_WORDS, check(e("a b c d e f g")).problem)
        assertEquals(DictionaryRules.Problem.HIDDEN_CHARACTERS, check(e("bad‮evil")).problem)
        assertEquals(DictionaryRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, check(e("1234")).problem)
        assertEquals(DictionaryRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, check(e("...")).problem)
        assertTrue(check(e("a".repeat(100))).ok)
    }
    @Test fun `an alias equal to the term ignoring case is refused`() {
        assertEquals(DictionaryRules.Problem.ALIAS_IS_TERM, check(e("Sudharsana2", "SUDHARSANA2")).problem)
    }
    @Test fun `the same term is already there, and in another case it asks to replace and keeps the aliases`() {
        assertEquals(DictionaryRules.Problem.ALREADY_THERE, check(e("Kubera")).problem)
        val c = check(e("kubera"))
        assertTrue(c.ok);assertTrue(c.replace);assertEquals("Kubera", c.replaces)
        val after = DictionaryRules.apply(e("sudharsana"), existing)
        assertEquals(listOf("sudharsana | Sudarsana", "Kubera"), after.map { it.asLine() })
    }
    @Test fun `an alias that is another entry's term or already its alias is refused and names it`() {
        val term = check(e("Mine", "kubera"))
        assertEquals(DictionaryRules.Problem.ALIAS_IS_ANOTHER_TERM, term.problem);assertEquals("Kubera", term.other)
        val alias = check(e("Mine", "SUDARSANA"))
        assertEquals(DictionaryRules.Problem.ALIAS_ALREADY_USED, alias.problem);assertEquals("Sudharsana", alias.other)
    }
    @Test fun `a term that another entry lists as an alias is refused and names it`() {
        val c = check(e("sudarsana"))
        assertEquals(DictionaryRules.Problem.ALIAS_ALREADY_USED, c.problem);assertEquals("Sudharsana", c.other)
    }
    @Test fun `a new alias on an existing term is allowed and merged`() {
        assertTrue(check(e("Sudharsana", "Sudharshana")).ok)
        assertEquals("Sudharsana | Sudarsana, Sudharshana", DictionaryRules.apply(e("Sudharsana", "Sudharshana"), existing)[0].asLine())
    }
    @Test fun `the saved dictionary may not pass 100000 characters`() {
        // 990 terms of 100 characters are 99,989 characters with their line breaks: full but allowed.
        val full = (0 until 990).map { e("x".repeat(96) + "%04d".format(it)) }
        assertEquals(99_989, DictionaryRules.size(full))
        assertEquals(DictionaryRules.Problem.TOO_LARGE, check(e("y".repeat(100)), full).problem)
        assertTrue("a short one still fits", check(e("short"), full.dropLast(5)).ok)
        // A replace that does not grow the dictionary is fine even when it is full.
        assertTrue(check(e(full[0].canonical.uppercase()), full).ok)
    }
    @Test fun `Tamil text is kept as NFC and a decomposed form is stored composed`() {
        val pair = "\u0BC6\u0BBE"                       // e + aa, which composes to o
        assertEquals("\u0BCA", DictionaryRules.stored(pair))
        assertTrue(check(e("கட்டளை")).ok)
        assertEquals("கட்டளை | கட்டள", DictionaryRules.line(e("கட்டளை", "கட்டள")))
    }
    @Test fun `the line is exactly what the dictionary would write, and an alias equal to the term is left out`() {
        assertEquals("Sudharsana", DictionaryRules.line(e("Sudharsana")))
        assertEquals("Sudharsana | Sudarsana", DictionaryRules.line(e(" Sudharsana ", " Sudarsana ")))
        assertEquals("Sudharsana", DictionaryRules.line(e("Sudharsana", "sudharsana")))
    }
    @Test fun `a check never prints the entry`() {
        assertFalse(check(e("secret|x")).toString().contains("secret"))
    }
    @Test fun `words are counted across any Unicode space`() {
        // Seven words separated by no-break and ideographic spaces are still seven words.
        assertEquals(DictionaryRules.Problem.TOO_MANY_WORDS, check(e("a\u00A0b\u3000c\u2003d\u202Fe\u2009f\u00A0g")).problem)
        assertTrue(check(e("a\u00A0b\u3000c\u2003d\u202Fe\u2009f")).ok)
        assertEquals(1, DictionaryRules.wordCount("one"));assertEquals(0, DictionaryRules.wordCount("  \u00A0 "))
    }
    @Test fun `a term may hold at most ten sounds-like spellings, also after a merge`() {
        val ten = (1..10).map { "alias$it" }
        assertTrue(check(Dictionary.Entry("Big", ten)).ok)
        assertEquals(DictionaryRules.Problem.TOO_MANY_ALIASES, check(Dictionary.Entry("Big", ten + "alias11")).problem)
        val full = listOf(Dictionary.Entry("Big", ten))
        assertEquals(DictionaryRules.Problem.TOO_MANY_ALIASES, DictionaryRules.check(Dictionary.Entry("Big", listOf("another")), full).problem)
    }
}
