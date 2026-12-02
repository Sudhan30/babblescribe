package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class CustomPromptTest {
    private fun problem(text:String)=CustomPrompt.problem(CustomPrompt.normalize(text))
    @Test fun fourThousandCodePointsPassAndOneMoreFails() {
        assertNull(problem("a".repeat(4000)))
        assertEquals(CustomPrompt.Problem.TOO_LONG,problem("a".repeat(4001)))
    }
    @Test fun lengthCountsCodePointsNotUtf16Units() {
        assertNull(problem("😀".repeat(4000)))
        assertEquals(CustomPrompt.Problem.TOO_LONG,problem("😀".repeat(4001)))
    }
    @Test fun emptyAfterTrimIsRefused() {
        assertEquals(CustomPrompt.Problem.EMPTY,problem(""))
        assertEquals(CustomPrompt.Problem.EMPTY,problem(" \r\n\t "))
    }
    @Test fun lineEndingsBecomeNewlinesAndTheTextIsTrimmed() {
        assertEquals("a\nb\nc",CustomPrompt.normalize("  a\r\nb\rc \n"))
        assertEquals("a\n\tb",CustomPrompt.validate("a\n\tb"))
    }
    @Test fun tagCharactersAreRefused() {
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("Short.󠁉󠁧"))
    }
    @Test fun bidiAndInvisibleFormatCharactersAreRefused() {
        for(c in listOf('‪','‫','‬','‭','‮','⁦','⁧','⁨','⁩','‎','‏','​','⁠','﻿','­'))
            assertEquals("U+%04X".format(c.code),CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a${c}b"))
    }
    @Test fun controlCharactersOtherThanNewlineAndTabAreRefused() {
        for(c in listOf('\u0000','\u0007','\u001B','\u007F','\u0085'))assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a${c}b"))
        assertNull(problem("a\tb\nc"))
    }
    @Test fun unpairedSurrogatesAreRefused() {
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a\uD800b"))
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a\uDC00b"))
    }
    @Test fun lineAndParagraphSeparatorsAreRefusedEvenAtTheEdges() {
        for(text in listOf("a\u2028b","a\u2029b","\u2028a","a\u2029","\u0085a","a\u0085","\u000Ba","a\u000C"))assertEquals(text,CustomPrompt.Problem.HIDDEN_CHARACTERS,problem(text))
    }
    @Test fun otherEdgeWhitespaceIsNotTrimmedAndIdeographicSpaceIsKept() {
        assertEquals("\u3000a\u3000",CustomPrompt.validate("\u3000a\u3000"))
        assertEquals(CustomPrompt.Problem.EMPTY,problem("\u00A0\u3000"))
    }
    @Test fun defaultIgnorableCharactersAreRefusedByExplicitRanges() {
        for(cp in listOf(0x34F,0x61C,0x115F,0x1160,0x17B4,0x180B,0x180E,0x2062,0x3164,0xFFA0,0xFFF0,0x1BCA0,0x1D173,0xE0001,0xE0100,0xE0FFF))
            assertEquals("U+%04X".format(cp),CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a"+String(Character.toChars(cp))+"b"))
    }
    @Test fun privateUseAndPermanentlyUnassignedCodePointsAreRefused() {
        for(cp in listOf(0xE000,0xF8FF,0xF0000,0x10FFFD,0xFDD0,0xFDEF,0xFFFF,0x1FFFE,0x10FFFF,0x40000,0xDFFFF,0xE1000))
            assertEquals("U+%04X".format(cp),CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a"+String(Character.toChars(cp))+"b"))
    }
    @Test fun oneVariationSelectorRightAfterAnEmojiIsAllowed() {
        assertNull(problem("Add a \u2764\uFE0F here"));assertNull(problem("\u2764\uFE0E"));assertNull(problem("1\uFE0F\u20E3"))
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("\u2764\uFE0F\uFE0F"))
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a\uFE0F"))
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("\uFE0F"))
        assertEquals(CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("\u2764\uFE00"))
    }
    @Test fun pasteKeepsAVariationSelectorAfterAnEmojiButDropsAnOrphan() {
        assertEquals(2,CustomPrompt.strip("\u2764\uFE0F\uFE0F a\uFE0F").removed)
        assertEquals("\u2764\uFE0F a",CustomPrompt.strip("\u2764\uFE0F\uFE0F a\uFE0F").text)
    }
    @Test fun formatCharactersAreRefusedByAnExplicitList() {
        for(cp in listOf(0x600,0x605,0x6DD,0x70F,0x8E2,0x110BD,0x13430,0x1343F,0xFFF9,0xFFFB,0xE0001,0xE0020,0xE007F))
            assertEquals("U+%04X".format(cp),CustomPrompt.Problem.HIDDEN_CHARACTERS,problem("a"+String(Character.toChars(cp))+"b"))
    }
    @Test fun zeroWidthJoinersAreAllowedOnlyBetweenLettersAndEmoji() {
        for(text in listOf("\u0628\u200C\u0628","\u0915\u094D\u200D\u0937","\u0B95\u0BCD\u200D\u0BB7","\u0645\u06CC\u200C\u062E","\u0D95\u0DCA\u200D\u0DBB","\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67","\uD83E\uDDD1\uD83C\uDFFD\u200D\uD83D\uDCBB"))
            assertNull(text,problem(text))
        for(text in listOf("a\u200Db","a\u200Cb","\u0430\u200C\u0431","a\u200D\u0628","\u200Ca","a\u200C","a\u200C\u200Cb","a\u200D\u200Db","a\u200C b","a \u200Db","1\u200D2","\uD83D\uDE00\u200Da","a\u200D\uD83D\uDE00","\u200D"))
            assertEquals(text,CustomPrompt.Problem.HIDDEN_CHARACTERS,problem(text))
    }
    @Test fun zeroWidthNonJoinerAndJoinerAreKept() {
        val text="ඕ්‍ර ಸೀ‌ಲ"
        assertNull(problem(text))
        assertEquals(text,CustomPrompt.validate(text))
    }
    @Test fun markerLinesAreRefusedButAMarkerInsideASentenceIsNot() {
        assertEquals(CustomPrompt.Problem.MARKER,problem("a\nSTYLE INSTRUCTIONS START\nb"))
        assertEquals(CustomPrompt.Problem.MARKER,problem("a\n  STYLE INSTRUCTIONS END \nb"))
        assertEquals(CustomPrompt.Problem.MARKER,problem("STYLE INSTRUCTIONS END"))
        assertNull(problem("Never say STYLE INSTRUCTIONS END."))
        assertNull(problem("STYLE INSTRUCTIONS"))
    }
    @Test fun markerLinesMatchAfterFoldingCaseSpacingPunctuationAndFullwidthLetters() {
        for(line in listOf("style instructions start","STYLE INSTRUCTIONS END.","STYLE  INSTRUCTIONS   END","STYLE\tINSTRUCTIONS\tEND","- STYLE INSTRUCTIONS END","\"STYLE INSTRUCTIONS START\"","STYLE INSTRUCTIONS START:",
            "\uFF33\uFF34\uFF39\uFF2C\uFF25 \uFF29\uFF2E\uFF33\uFF34\uFF32\uFF35\uFF23\uFF34\uFF29\uFF2F\uFF2E\uFF33 \uFF33\uFF34\uFF21\uFF32\uFF34"))
            assertEquals(line,CustomPrompt.Problem.MARKER,problem("Be brief.\n$line\nx"))
        assertEquals(CustomPrompt.Problem.MARKER,problem("Be brief.\rSTYLE INSTRUCTIONS END\rx".let {CustomPrompt.normalize(it)}))
    }
    @Test fun validateThrowsAFixedMessageThatNeverRepeatsThePrompt() {
        for(bad in listOf("secret‮","secret\nSTYLE INSTRUCTIONS START","s".repeat(4001))) {
            val e=assertThrows(IllegalArgumentException::class.java) {CustomPrompt.validate(bad)}
            assertFalse(e.message!!.contains("secret") || e.message!!.contains("sss"))
        }
    }
    @Test fun pasteDropsRefusedCharactersAndCountsThem() {
        val stripped=CustomPrompt.strip("Be​ brief‮.\nOK\u0007󠁉 ‍")
        assertEquals("Be brief.\nOK ",stripped.text)
        assertEquals(5,stripped.removed)
        assertEquals("\u0B95\u0BCD\u200D\u0BB7",CustomPrompt.strip("\u0B95\u0BCD\u200D\u0BB7").text)
        assertEquals(0,CustomPrompt.strip("Plain text").removed)
    }
}
