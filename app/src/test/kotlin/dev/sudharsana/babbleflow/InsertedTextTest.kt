package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test

class InsertedTextTest {
    @Test fun `control characters are removed`() = assertEquals("ab", sanitizeInsertedText("a\u0000\u001B\u0007b\u007F"))
    @Test fun `trailing line breaks are trimmed so insertion never presses Enter`() {
        assertEquals("hello", sanitizeInsertedText("hello\n"))
        assertEquals("hello", sanitizeInsertedText("hello\r\n\r\n"))
        assertEquals("hello", sanitizeInsertedText("hello\r"))
    }
    @Test fun `inner line breaks and tabs survive and CRLF becomes LF`() = assertEquals("a\nb\tc\nd", sanitizeInsertedText("a\r\nb\tc\rd"))
    @Test fun `unicode text is untouched`() = assertEquals("வணக்கம் café", sanitizeInsertedText("வணக்கம் café\n"))
    @Test fun `only control characters leaves an empty string`() = assertEquals("", sanitizeInsertedText("\u0000\n\r"))
    @Test fun `C1 controls and bidi overrides are removed`() = assertEquals("ab", sanitizeInsertedText("a\u0085\u009F\u202E\u202A\u2066\u2069b"))
}
