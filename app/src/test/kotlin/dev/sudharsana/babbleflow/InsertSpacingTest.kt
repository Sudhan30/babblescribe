package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test

class InsertSpacingTest {
    private fun spaced(before: String?, text: String = "next", after: String? = null) = joinSpace(before, text, after) != text

    @Test fun `a space goes in after a letter, a digit or closing punctuation`() {
        assertEquals(" Please save me", joinSpace("late", "Please save me"))
        listOf("late", "10", "done.", "a,", "wow!", "why?", "so;", "note:", "wait…", "(ok)", "[1]", "{x}", "“hi”", "‘hi’", "«oui»", "\"hi\"", "'hi'", "\"hi.\"")
            .forEach { assertEquals(it, true, spaced(it)) }
    }

    @Test fun `no space after whitespace, a line start, an opener, a joiner or a sign`() {
        listOf(null, "", "a ", "a\n", "a\t", "a\u00A0", "(", "[", "{", "“", "‘", "«", "„", "¿", "¡", "say \"", "say '", "well-", "and/", "name@", "#", "a—")
            .forEach { assertEquals("$it", false, spaced(it)) }
    }

    @Test fun `emoji, percent and signs end a phrase`() {
        // The last two are what the keyboard sees of an emoji: one half of a pair.
        listOf("50%", "5‰", "٥٪", "😀", "❤️", "👍🏽", "1️⃣", "20°", "Acme™", "\uDE00").forEach { assertEquals(it, true, spaced(it)) }
        assertEquals(false, spaced("😀", "中"))
    }

    @Test fun `a lone straight quote is closing only to the one character reader`() {
        for (quote in listOf("\"", "'")) {
            assertEquals(true, spaced(quote))
            assertEquals(false, spaced(quote, after = ""))
        }
    }

    @Test fun `prices and currency signs`() {
        assertEquals(" \$50", joinSpace("costs", "\$50"))
        assertEquals("a sign without a number", "\$ and", joinSpace("costs", "\$ and"))
        assertEquals("\$", joinSpace("costs", "\$"))
        assertEquals(true, spaced("5€", "please"))
        assertEquals(false, spaced("\$", "50"))
    }

    @Test fun `only words and openers get the space`() {
        listOf("hello", "42", "\"quoted\"", "'quoted'", "“quoted”", "‘quoted’", "«oui»", "„ja“", "(aside)", "[1]", "{x}", "¿qué?", "𝐀")
            .forEach { assertEquals(it, true, spaced("a", it)) }
        listOf("", ".", ", and", "!", "?", ")", "”", "»", " padded", "\nline", "-5", "/path", "@name", "#tag", "😀")
            .forEach { assertEquals(it, it, joinSpace("a", it)) }
    }

    @Test fun `scripts written without spaces never get one on either side`() {
        for (s in listOf("中", "ひ", "カ", "コー", "ﾊﾟ", "ไทย", "ที่", "ລາວ", "ខ្មែរ", "မြန်မာ", "𠀋")) {
            assertEquals("after $s", false, spaced(s))
            assertEquals("before $s", false, spaced("abc", s))
            assertEquals("between $s", false, spaced(s, s))
        }
        listOf("好。", "好、", "好！", "「好」").forEach { assertEquals(it, false, spaced(it)) }
    }

    @Test fun `Tamil, Hindi, Arabic, Korean and Russian words are spaced`() {
        // Several of these end in a combining mark, which is not a letter by itself.
        for (word in listOf("தமிழ்", "வந்தேன", "है", "हिंदी", "हैं", "مَرْحَبًا", "مرحبا", "안녕", "привет")) {
            assertEquals(word, true, spaced(word, word))
        }
        listOf("है।", "كيف؟", "نعم،", "یہ۔").forEach { assertEquals(it, true, spaced(it)) }
    }

    @Test fun `inside a word there is no space`() {
        assertEquals(false, spaced("la", after = "te"))
        assertEquals(false, spaced("தமி", after = "ழ்"))
        assertEquals(false, spaced("1", after = "0"))
        listOf(null, "", " more", ".", ")").forEach { assertEquals("$it", true, spaced("late", after = it)) }
        assertEquals("after punctuation the next word does not matter", true, spaced("late.", after = "Then"))
    }
}
