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

    @Test fun `half the words gone is lost text`() {
        assertTrue(CloudPolishPlan.lostText("one two three four five six", "one two"))
        assertTrue(!CloudPolishPlan.lostText("um one two three", "One two three."))
    }
}
