package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Guards for the things the fixture tests cannot see: the JVM tests run java.util.regex, but a device runs ICU, which rejects `(?U)`. A class that
 * fails to initialise there is an Error, not an Exception, so every caller crashes.
 */
class NegationRulesTest {
    /** Every shipped source set (main, oss, play, ...): all of app/src except the test source sets. */
    private fun mainSources():List<File> {
        val root=listOf(File("src"),File("app/src")).first {it.isDirectory && File(it,"main").isDirectory}
        val shipped=root.listFiles().orEmpty().filter {it.isDirectory && it.name != "test" && it.name != "androidTest" && !it.name.startsWith("test") && !it.name.startsWith("androidTest")}
        assertTrue(shipped.any {it.name=="main"})
        return shipped.flatMap {dir->dir.walkTopDown().filter {it.isFile && (it.extension=="kt" || it.extension=="java")}.toList()}
    }

    /** An inline flag group such as `(?U)`, `(?iU)` or `(?i-U)` that switches on the Unicode character classes. */
    private val inlineU=Regex("""\(\?[a-zA-Z-]*U[a-zA-Z-]*[:)]""")

    @Test fun `no source file asks for Unicode character classes, which ICU rejects`() {
        val sources=mainSources()
        assertTrue(sources.size>50)
        val bad=sources.flatMap {f->f.readLines().mapIndexedNotNull {i,l->if(inlineU.containsMatchIn(l)||"UNICODE_CHARACTER_CLASS" in l)"${f.name}:${i+1}: ${l.trim()}" else null}}
        assertEquals("ICU rejects (?U); spell the class out instead",emptyList<String>(),bad)
    }

    @Test fun `the scan itself sees the forbidden forms`() {
        for(s in listOf("(?U)x","(?iU)x","(?Ui)x","(?i-U)x","(?U:x)"))assertTrue(s,inlineU.containsMatchIn(s))
        for(s in listOf("(?i)x","(?<gap>x)","(?:x)"))assertFalse(s,inlineU.containsMatchIn(s))
    }

    @Test fun `casefold agrees with the server for sharp s`() {
        assertFalse(NegationRules.hasNegation("5 straße, no, 6 STRASSE"))
        assertFalse(NegationRules.hasNegation("5 STRASSE, no, 6 straße"))
        assertTrue(NegationRules.hasNegation("5 straße, no, 6 other"))
    }

    @Test fun `casefold agrees with the server for dotless i, capital sharp s and kilos`() {
        assertTrue(NegationRules.hasNegation("5 kalın kitap, no, 6 KALIN kitap"))
        assertTrue(NegationRules.hasNegation("5 KILOS of rice, no, 6 kılos of rice"))
        assertFalse(NegationRules.hasNegation("5 STRAẞE, no, 6 strasse"))
        assertFalse(NegationRules.hasNegation("5 strasse, no, 6 STRAẞE"))
    }

    @Test fun `casefold table matches Python's str casefold`() {
        // Expected values were produced by Python 3.12 `str.casefold()`; Cherokee folds to capitals there, so it is compared by equivalence.
        val table=mapOf("ß" to "ss","ẞ" to "ss","ı" to "ı","İ" to "i\u0307","ς" to "σ","Σ" to "σ","ſ" to "s","ﬁ" to "fi","ﬃ" to "ffi","ǅ" to "ǆ","ᾳ" to "αι",
            "ᾼ" to "αι","Ω" to "ω","K" to "k","\u1C89" to "\u1C8A","\uA7CB" to "\u0264","\uA7DC" to "\u019B","\uD803\uDD50" to "\uD803\uDD70","Straße" to "strasse")
        for((input,expected) in table)assertEquals(input,expected,NegationRules.casefold(input))
        assertEquals(NegationRules.casefold("\u13A0"),NegationRules.casefold("\uAB70"))
        assertEquals(NegationRules.casefold("\u13F0"),NegationRules.casefold("\u13F8"))
        assertNotEquals(NegationRules.casefold("ı"),NegationRules.casefold("i"))
    }

    @Test fun `Unicode whitespace and digits count as in Python`() {
        assertTrue(NegationRules.hasNegation("Wednesday,\u001cno,\u001cThursday")) // the day fix allows only space and tab around its commas
        assertFalse(NegationRules.hasNegation("five, no no, six"))
        assertFalse(NegationRules.hasNegation("٣ kilos, no, ٤ kilos"))
    }

    /**
     * CPU time of this thread, not wall time. The budgets below catch a rule that turns quadratic; a wall clock also counts every moment the thread
     * waited for a core, and on a loaded machine that failed the 1 second budget at 1.1 seconds (4 of 30 runs with every core busy).
     */
    private fun cpuNanos():Long=java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime

    @Test fun `many corrections stay fast`() {
        NegationRules.hasNegation("warm up")
        val text="five, no, ".repeat(2400)+"six"
        val started=cpuNanos()
        assertTrue(NegationRules.hasNegation(text)) // the server's verdict
        val ms=(cpuNanos()-started)/1_000_000
        assertTrue("took $ms ms",ms<3000)
    }

    @Test fun `a long run of leading no words does not overflow the stack`() {
        assertFalse(NegationRules.hasNegation("no ".repeat(20000)+"send it"))
        assertTrue(NegationRules.hasNegation("no ".repeat(20000)+"."))
    }

    @Test fun `long unpunctuated text with many corrections is linear`() {
        NegationRules.hasNegation("warm up")
        val text="5 kg rice no no 6 kg rice ".repeat(132_000/26)
        val started=cpuNanos()
        NegationRules.hasNegation(text)
        val ms=(cpuNanos()-started)/1_000_000
        assertTrue("took $ms ms",ms<1000)
    }
}
