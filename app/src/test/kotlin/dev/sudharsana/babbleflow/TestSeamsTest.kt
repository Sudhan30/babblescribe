package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Test seams must not be set by app code (ADR-006 audit L1). */
class TestSeamsTest {
    private val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()

    @Test fun `no main source assigns a test seam or calls a test only function`() {
        val assigned = Regex("""(TextUsage\.sinkFor|TextUsage\.pricesFor|TextCall\.built|\bsinkFor|\bpricesFor)\s*=[^=]""")
        val called = Regex("""\b(createForTest|resetForTest)\(""")
        assertTrue("main sources found", sources.size > 50)
        val offenders = sources.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//")
                val declaration = code.contains("fun createForTest") || code.contains("fun resetForTest") ||
                    Regex("""var (sinkFor|pricesFor|built)\b""").containsMatchIn(code)
                if (!declaration && (assigned.containsMatchIn(code) || called.containsMatchIn(code))) "${f.name}:${i + 1}" else null
            }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test fun `every seam is marked VisibleForTesting`() {
        val text = sources.associate { it.name to it.readText() }
        for ((file, name) in listOf("TextCall.kt" to "var built", "TextCall.kt" to "var sinkFor", "TextCall.kt" to "var pricesFor",
            "SpeechUsage.kt" to "fun resetForTest", "TranscriptHistory.kt" to "fun createForTest", "TranscriptHistory.kt" to "fun resetForTest")) {
            val line = text[file]!!.lines().first { it.contains(name) }
            assertTrue("$file $name", line.contains("@VisibleForTesting"))
        }
        assertFalse(text["TranscriptHistory.kt"]!!.contains("cipherFactory"))
    }
}
