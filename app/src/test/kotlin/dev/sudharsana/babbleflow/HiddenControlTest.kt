package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which characters a provider's or server's text may not carry (the audit of the speaker step), and which a dictated text keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HiddenControlTest {
    private val added = listOf(0x2028, 0x2029, 0x200B, 0x200E, 0x200F, 0xFEFF, 0x061C)

    @Test fun `separators, zero width and direction marks, the byte order mark and the Arabic letter mark are hidden`() {
        for (c in added) assertTrue("U+%04X".format(c), isHiddenControl(c.toChar()))
    }

    @Test fun `the old set is still hidden and ordinary letters are not`() {
        for (c in listOf(0x0, 0x1F, 0x7F, 0x9F, 0x202A, 0x202E, 0x2066, 0x2069)) assertTrue("U+%04X".format(c), isHiddenControl(c.toChar()))
        for (c in "aZ 9é஀கｶ".toList() + listOf('‧', '‰', '؛', '؝')) assertFalse("U+%04X".format(c.code), isHiddenControl(c))
    }

    @Test fun `text dictated into another app keeps the joiners that scripts and emoji need`() {
        val tamil = "க‍ஷ"; val persian = "می‌خواهم"
        assertEquals(tamil, sanitizeInsertedText(tamil)); assertEquals(persian, sanitizeInsertedText(persian))
        assertEquals("ab", sanitizeInsertedText("a\u0007b"))
    }

    @Test fun `the joiners stay in provider words, so Tamil, Persian and emoji sequences pass through unchanged`() {
        assertFalse(isHiddenControl('\u200C')); assertFalse(isHiddenControl('\u200D'))
        val words = listOf("க\u200Dஷ", "க\u200Cஷ", "می\u200Cخواهم", "\uD83D\uDC69\u200D\uD83D\uDCBB", "\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08")
        for (w in words) {
            assertEquals(w, w.filterNot { isHiddenControl(it) })
            val answer = """{"words":[{"text":"$w","start":0,"end":1,"speaker_id":"a"}]}"""
            assertEquals(w, ScribeAnswer.parse(answer.byteInputStream(), 10_000).words!!.single().text)
        }
    }
}
