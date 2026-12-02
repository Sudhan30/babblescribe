package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WordsLabelTest {
    private val c get() = RuntimeEnvironment.getApplication()

    @Test fun zeroOneAndMany() {
        assertEquals("0 words", wordsLabel(0))
        assertEquals("1 word", wordsLabel(1))
        assertEquals("2 words", wordsLabel(2))
    }

    @Test fun longCountsAndShownText() {
        assertEquals("1 word", wordsLabel(1L, "1"))
        assertEquals("1,200 words", wordsLabel(1200L, "1,200"))
    }

    @Test fun noteMetaUsesSingular() {
        assertEquals("2 to 1 word", wordCountLine(c, "hello there", "hello"))
        assertEquals("1 to 2 words", wordCountLine(c, "hello", "hello there"))
    }
}
