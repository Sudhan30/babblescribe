package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class TextMeaningTest {
    @Test fun `cleanup refuses both dropped and newly added negation`() {
        for ((source, answer) in listOf("Do not take it" to "Take it", "Take it" to "Do not take it")) {
            assertThrows(IllegalArgumentException::class.java) { FaithfulCleanup.validate(source, answer) }
            assertThrows(IllegalArgumentException::class.java) { TranscriptRewrite.validate(source, answer) }
        }
    }
    @Test fun `equivalent negation and explicit spoken corrections remain usable`() {
        assertTrue(TextMeaning.preserved("I cannot attend", "I can't attend."))
        assertTrue(TextMeaning.preserved("Send five kilos of rice, no, six kilos of rice.", "Send six kilos of rice."))
        assertTrue(TextMeaning.preserved("Friday, no no, Thursday is the day.", "Thursday is the day."))
        assertFalse(TextMeaning.preserved("No", "Yes"))
    }
}
