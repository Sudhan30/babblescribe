package dev.sudharsana.babbleflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NonSpeechTagsTest {
    @Test fun `tag only text is recognized`() {
        for (t in listOf("[Music]", "(upbeat music)", "♪ ♪", "[BLANK_AUDIO]", " [Music] [Applause] ", "*silence*", "(no speech)", "♪ [Music] ♫"))
            assertTrue(t, NonSpeechTags.isOnlyTags(t))
    }
    @Test fun `real words are never tags`() {
        for (t in listOf("[Music] hello", "hello", "Thank you.", "வணக்கம் நண்பர்களே", "(laughs) okay", "(he said this is a very long aside music)", "[Music] இன்று"))
            assertFalse(t, NonSpeechTags.isOnlyTags(t))
    }
    @Test fun `blank and punctuation only are false`() {
        for (t in listOf("", "   ", "...", "[]"))
            assertFalse(t, NonSpeechTags.isOnlyTags(t))
    }
}
