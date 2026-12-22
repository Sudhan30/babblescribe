package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudPolishPlanTest {
    @Test fun `the estimate counts by script`() {
        assertEquals(270, CloudPolishPlan.estimateTokens("a".repeat(1000)))
        assertEquals(1500, CloudPolishPlan.estimateTokens("\u0BA4".repeat(1000)))
        assertEquals(1500, CloudPolishPlan.estimateTokens("\u0939".repeat(1000)))
        assertEquals(1100, CloudPolishPlan.estimateTokens("\u3042".repeat(1000)))
        assertEquals(600, CloudPolishPlan.estimateTokens("\u0436".repeat(1000)))
    }

    @Test fun `the output budget has room for reasoning and never passes the ceiling`() {
        assertEquals(1_024 + 3, CloudPolishPlan.outputTokens("hello there"))
        assertEquals(CloudPolishPlan.MAX_OUTPUT_TOKENS, CloudPolishPlan.outputTokens("a".repeat(100_000)))
    }

    @Test fun `pieces join back exactly and never split a surrogate pair`() {
        val text = "ab\uD83D\uDE00".repeat(100)
        val pieces = CloudPolishPlan.pieces(text, 7)
        assertEquals(text, pieces.joinToString(""))
        assertTrue(pieces.all { it.length <= 7 && !Character.isHighSurrogate(it.last()) })
        assertEquals(listOf(""), CloudPolishPlan.pieces(""))
    }

    @Test fun `lines cut at a new line, a sentence or a space`() {
        assertEquals(listOf("one two.", "three four"), CloudPolishPlan.lines("one two. three four", 12))
        assertEquals(listOf("abcdefg", "hij"), CloudPolishPlan.lines("abcdefg\nhij", 8))
        assertEquals(listOf("abcd", "efgh", "ij"), CloudPolishPlan.lines("abcdefghij", 4))
    }

    @Test fun `lines cut after a full width sentence end, which no space follows`() {
        assertEquals(listOf("今日は晴れ。", "明日は雨です"), CloudPolishPlan.lines("今日は晴れ。明日は雨です", 8))
    }

    @Test fun `parts join with a new line only where the words had a paragraph`() {
        // Cut at a space inside a sentence, or at the end of a chunk of a recording.
        assertEquals(" ", CloudPolishPlan.join("we went to the ", "shop today", "to the", "shop today"))
        assertEquals(" ", CloudPolishPlan.join("we went to the\n", "shop today", "to the", "shop today"))
        // A sentence end alone is inside a paragraph.
        assertEquals(" ", CloudPolishPlan.join("We went. ", "Then home.", "went.", "Then home."))
        assertEquals("\n", CloudPolishPlan.join("We went.\n", "Then home.", "went.", "Then home."))
        assertEquals("\n", CloudPolishPlan.join("He said \"go.\"\n", "Then home.", "go.\"", "Then home."))
        assertEquals("\n\n", CloudPolishPlan.join("milk and eggs\n\n", "Next week", "eggs", "Next week"))
        // A cut inside a word, and scripts written without spaces.
        assertEquals("", CloudPolishPlan.join("super", "market", "super", "market"))
        assertEquals("", CloudPolishPlan.join("今日は", "晴れです", "今日は", "晴れです"))
        assertEquals("", CloudPolishPlan.join("今日は\n", "晴れです", "今日は", "晴れです"))
        assertEquals("\n", CloudPolishPlan.join("晴れです。\n", "明日は", "です。", "明日は"))
    }

    @Test fun `half the words gone is lost text`() {
        assertTrue(CloudPolishPlan.lostText("one two three four five six", "one two"))
        assertTrue(!CloudPolishPlan.lostText("um one two three", "One two three."))
    }
}
