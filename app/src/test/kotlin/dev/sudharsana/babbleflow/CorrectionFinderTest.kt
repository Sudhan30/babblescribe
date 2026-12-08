package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** ADR-010 BW-007 H12: which fixes become dictionary offers. Pure. */
class CorrectionFinderTest {
    private fun find(before: String, after: String, existing: List<Dictionary.Entry> = emptyList()) = CorrectionFinder.find(before, after, existing).map { it.heard to it.term }

    @Test fun `a misheard name fixed to a capitalised spelling is offered with what was heard`() {
        assertEquals(listOf("Sudarsana" to "Sudharsana"), find("Tell Sudarsana the build is blocked.", "Tell Sudharsana the build is blocked."))
    }
    @Test fun `a capital that only starts a sentence is not offered`() {
        assertEquals(emptyList<Pair<String, String>>(), find("hello there. sure thing", "hello there. Sure thing"))
        assertEquals(emptyList<Pair<String, String>>(), find("we met yesterday", "Wee met yesterday"))
    }
    @Test fun `a case only change counts only with an inner capital or an all capitals word`() {
        assertEquals(listOf("iphone" to "iPhone"), find("I bought an iphone today", "I bought an iPhone today"))
        assertEquals(listOf("nasa" to "NASA"), find("ask nasa about it", "ask NASA about it"))
        assertEquals(emptyList<Pair<String, String>>(), find("I flew to paris today", "I flew to Paris today"))
    }
    @Test fun `a word with a digit or an inner symbol is offered`() {
        assertEquals(listOf("wifi" to "Wi-Fi"), find("the wifi is down", "the Wi-Fi is down"))
        assertEquals(listOf("model three" to "model3"), find("the model three car", "the model3 car"))
    }
    @Test fun `a Tamil word replaced by a Tamil word is offered whole and never split`() {
        val r = find("அவர் சுதர்சனா வந்தார்", "அவர் சுதர்ஷனா வந்தார்")
        assertEquals(listOf("சுதர்சனா" to "சுதர்ஷனா"), r)
        // Vowel signs and the virama stay inside the words.
        assertEquals(listOf("கட்டளை" to "கட்டளைகள்"), find("இது கட்டளை ஆகும்", "இது கட்டளைகள் ஆகும்"))
    }
    @Test fun `a URL or an email address is skipped`() {
        assertEquals(emptyList<Pair<String, String>>(), find("see example.com now", "see example.org now"))
        assertEquals(emptyList<Pair<String, String>>(), find("mail sam@example.com please", "mail Sam@example.org please"))
        assertEquals(emptyList<Pair<String, String>>(), find("go to http://a.test/x1 now", "go to https://a.test/X2 now"))
    }
    @Test fun `a spelling already in the dictionary is not offered again`() {
        assertEquals(emptyList<Pair<String, String>>(), find("Tell Sudarsana", "Tell Sudharsana", listOf(Dictionary.Entry("Sudharsana", emptyList()))))
        assertEquals(1, find("Tell Sudarsana", "Tell Sudharsana", listOf(Dictionary.Entry("sudharsana", emptyList()))).size)
    }
    @Test fun `more than three blocks is an edit and gives none`() {
        assertEquals(emptyList<Pair<String, String>>(), find("alpha aa beta bb gamma cc delta dd epsilon", "alpha Aa1 beta Bb2 gamma Cc3 delta Dd4 epsilon"))
        assertEquals(3, find("alpha aa beta bb gamma cc delta", "alpha Aa1 beta Bb2 gamma Cc3 delta").size)
    }
    @Test fun `a block over four words is not a pair`() {
        assertEquals(emptyList<Pair<String, String>>(), find("start a b c d e end", "start Aa1 Bb2 Cc3 Dd4 Ee5 end"))
        assertEquals(1, find("start a b c d end", "start Aa1 Bb2 Cc3 Dd4 end").size)
    }
    @Test fun `over 400 words in a middle gives none and a pure insertion or deletion gives none`() {
        val long = (1..401).joinToString(" ") { "w$it" }
        assertEquals(emptyList<Pair<String, String>>(), find("x $long y", "x ${long.replace("w", "W")} y"))
        assertEquals(emptyList<Pair<String, String>>(), find("hello world", "hello Sudharsana world"))
        assertEquals(emptyList<Pair<String, String>>(), find("hello Sudharsana world", "hello world"))
        assertEquals(emptyList<Pair<String, String>>(), find("same text", "same text"))
    }
    @Test fun `at most three suggestions and in the order they appear`() {
        val r = find("a1x then b1x then c1x", "A1X then B2Y then C3Z")
        assertEquals(3, r.size);assertEquals(listOf("A1X", "B2Y", "C3Z"), r.map { it.second })
    }
    @Test fun `the finder is fast on the largest allowed edit`() {
        val before = (1..400).joinToString(" ") { "word$it" }
        val after = (1..400).joinToString(" ") { "other$it" }
        // Median of 5 runs of this thread's CPU time after one untimed run: class loading, the first interpreted pass and GC pauses are not the finder's cost.
        val (_, ms) = cpuMillisOf(warmUps = 1, runs = 5) { CorrectionFinder.find(before, after) }
        assertTrue("took $ms ms of CPU", ms < 500)
    }
    @Test fun `a correction never prints its words`() {
        assertEquals("Correction()", CorrectionFinder.Correction("secret", "Secret1").toString())
    }
    @Test fun `a pair that adds or removes a negation is a different statement and is never offered`() {
        assertEquals(emptyList<Pair<String, String>>(), find("the file is ready", "the file isn't ready"))
        assertEquals(emptyList<Pair<String, String>>(), find("please do come", "please don't come"))
        assertEquals(emptyList<Pair<String, String>>(), find("the file isn't ready", "the file is ready"))
        assertEquals(emptyList<Pair<String, String>>(), find("நான் நாளை வருவேன்", "நான் நாளை வரமாட்டேன்"))
        assertEquals(emptyList<Pair<String, String>>(), find("இது ஆம் என்றார்", "இது இல்லை என்றார்"))
    }
    @Test fun `a contraction fix is grammar and is never offered`() {
        assertEquals(emptyList<Pair<String, String>>(), find("I think its fine", "I think it's fine"))
        assertEquals(emptyList<Pair<String, String>>(), find("they dont know", "they don't know"))
        assertEquals(emptyList<Pair<String, String>>(), find("we are here and thats all", "we are here and that's all"))
        // An apostrophe in a name still qualifies when something else does.
        assertEquals(listOf("obrien" to "O'Brien"), find("ask obrien today", "ask O'Brien today"))
    }
    @Test fun `a 401 word middle that differs only by one word at each end gives none, and 400 still works`() {
        val middle = (1..399).joinToString(" ") { "w$it" }
        assertEquals(emptyList<Pair<String, String>>(), find("alpha $middle omega", "Alp1 $middle Ome2").also { assertEquals(0, it.size) })
        val shorter = (1..398).joinToString(" ") { "w$it" }
        assertEquals(2, find("alpha $shorter omega", "Alp1 $shorter Ome2").size)
    }
    @Test fun `an email address with capitalised words inside is skipped`() {
        assertEquals(emptyList<Pair<String, String>>(), find("contact john@example.com today", "contact John@Example.com today"))
    }
    @Test fun `a Tamil or Hindi pair that changes the meaning is never offered`() {
        val table = listOf(
            "வந்தேன்" to "வரவில்லை", "முடியும்" to "இயலாது", "இருக்கிறது" to "கிடையாது", "வந்து" to "வராமல்", "வருவான்" to "வராது",
            "வருவேன்" to "வரமாட்டேன்", "हाँ" to "नहीं", "करो" to "मत", "ठीक" to "ना", "होगा" to "न", "আছে" to "নেই", "ఉంది" to "లేదు", "ఉంది" to "కాదు",
            "ಇದೆ" to "ಇಲ್ಲ", "ഉണ്ട്" to "ഇല്ല", "ഇത്" to "അല്ല", "ہاں" to "نہیں",
        )
        for ((a, b) in table) {
            assertEquals("$a to $b", emptyList<Pair<String, String>>(), find("நான் $a இன்று", "நான் $b இன்று"))
            assertEquals("$b to $a", emptyList<Pair<String, String>>(), find("நான் $b இன்று", "நான் $a இன்று"))
        }
    }
    @Test fun `outside Latin script only a near spelling is a fix of the same word`() {
        // Misheard names: same first letter, small edit distance.
        assertEquals(1, find("मिलो सुदर्शन से", "मिलो सुदर्शना से").size)
        assertEquals(1, find("அவர் கட்டளை ஆகும்", "அவர் கட்டளைகள் ஆகும்").size)
        // A different word is not, even with no negation in it.
        assertEquals(emptyList<Pair<String, String>>(), find("அவர் போனார் இன்று", "அவர் சென்றார் இன்று"))
        assertEquals(emptyList<Pair<String, String>>(), find("मिलो राम से", "मिलो सीता से"))
    }
    @Test fun `a capitalised contraction in the middle of a sentence is not a term`() {
        assertEquals(emptyList<Pair<String, String>>(), find("well x dont stop", "well x Don't stop"))
        assertEquals(emptyList<Pair<String, String>>(), find("well x its fine", "well x It's fine"))
        assertEquals(emptyList<Pair<String, String>>(), find("well x theyre here", "well x They're here"))
    }
    @Test fun `colloquial and other script negations are never offered`() {
        val table = listOf(
            "தெரியும்" to "தெரியல", "முடியும்" to "முடியல", "வேணும்" to "வேணாம்",
            "ดีมาก" to "ดีไม่มาก", "ඉන්නවා" to "නැහැ", "ඕනේ" to "එපා",
            "نعم" to "لا", "سأذهب" to "لن", "فعلت" to "لم", "هذا جيد" to "هذا ليس جيد",
            "वह कल आया" to "वह न आया",
        )
        for ((a, b) in table) {
            assertEquals("$a to $b", emptyList<Pair<String, String>>(), find("x $a y", "x $b y"))
            assertEquals("$b to $a", emptyList<Pair<String, String>>(), find("x $b y", "x $a y"))
        }
        assertEquals(emptyList<Pair<String, String>>(), find("naan varuven", "naan Varamatten"))
        assertEquals(emptyList<Pair<String, String>>(), find("naan varuven", "naan Varavillai illai"))
    }
    @Test fun `between a third and the full length is a different word, and one letter off still passes`() {
        // 4 of 8 code points differ: not a spelling of the same word.
        assertEquals(emptyList<Pair<String, String>>(), find("அவர் போனார் இன்று", "அவர் போகிறார் இன்று"))
        assertEquals(1, find("அவர் சுதர்சனா இன்று", "அவர் சுதர்ஷனா இன்று").size)
        assertEquals(1, find("मिलो सुदर्शन से", "मिलो सुदर्शना से").size)
    }
    @Test fun `a term that is the heard word with a negating prefix is a different statement`() {
        assertEquals(emptyList<Pair<String, String>>(), find("buy model3 today", "buy nonmodel3 today"))
        assertEquals(emptyList<Pair<String, String>>(), find("buy Nonmodel3 today", "buy model3 today"))
        assertEquals(emptyList<Pair<String, String>>(), find("see ix2 today", "see Unix2 today"))
    }
    @Test fun `Telugu negations are never offered`() {
        assertEquals(emptyList<Pair<String, String>>(), find("x తెలుసు y", "x తెలీదు y"))
        assertEquals(emptyList<Pair<String, String>>(), find("x తెలీదు y", "x తెలుసు y"))
        assertEquals(emptyList<Pair<String, String>>(), find("x ఉంటుంది y", "x ఉండదు y"))
    }
    // Pairs that are the same first letter and a near spelling, so only the fragment or the whole word can stop them.
    @Test fun `a fragment alone is enough to see a negation, with the spelling already close`() {
        for ((a, b) in listOf("ไม" to "ไม่", "นอน" to "นอนไม่", "නෑහැ" to "නැහැ", "එපැ" to "එපා", "తెలీ" to "తెలీదు", "ஆகும" to "ஆகாது")) {
            assertTrue("$a to $b", CorrectionFinder.changesMeaning(a, b));assertTrue("$b to $a", CorrectionFinder.changesMeaning(b, a))
        }
    }
    @Test fun `a short whole word alone is enough to see a negation, with the spelling already close`() {
        val pairs = listOf(
            "هذا جيد" to "هذا لا جيد", "هذا جيد" to "هذا ليس جيد", "هذا جيد" to "هذا لن جيد", "هذا جيد" to "هذا لم جيد",
            "यह बात बिल्कुल सही है" to "यह बात बिल्कुल न सही है", "यह बात बिल्कुल सही है" to "यह बात बिल्कुल ना सही है", "यह बात बिल्कुल सही है" to "यह बात बिल्कुल मत सही है",
        )
        for ((a, b) in pairs) assertTrue("$a to $b", CorrectionFinder.changesMeaning(a, b))
        // The same words as part of a longer word are not a negation: मतलब, ना inside नाम.
        assertFalse(CorrectionFinder.changesMeaning("यह नाम सही", "यह नामा सही"))
    }
    @Test fun `case is folded before the script lists are checked`() {
        assertTrue(CorrectionFinder.changesMeaning("aan varuven", "aan VARUMATTEN"))
        assertTrue(CorrectionFinder.changesMeaning("aan seri", "aan Seri ILLAI"))
        assertTrue(CorrectionFinder.changesMeaning("aan seri", "aan Seri NAHI"))
    }
}
