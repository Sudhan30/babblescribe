package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The listing rules (ADR-007) forbid translation wording anywhere in the product, so no user-facing string may carry it. */
class BrandStyleTest {
    private val resDir = File("src/main/res")

    @Test fun `no user facing string mentions translation`() {
        val files = resDir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!.map { File(it, "strings.xml") }.filter { it.exists() }
        assertTrue("expected the 9 locale files", files.size >= 9)
        val hits = files.flatMap { f ->
            f.readLines().withIndex().filter { (_, line) -> line.replace(" translatable=\"false\"", "").contains("translat", ignoreCase = true) && !line.contains("do not translate", ignoreCase = true) }
                .map { "${f.parentFile.name}/${f.name}:${it.index + 1}" }
        }
        assertEquals("translation wording in user facing strings", emptyList<String>(), hits)
    }

    @Test fun `the command prompt offers four operations and no translation`() {
        val offending = CommandProcessor.COMMAND_PROMPT.lines().filter { it.contains("translat", ignoreCase = true) && !it.contains("do not translate", ignoreCase = true) }
        assertEquals(emptyList<String>(), offending)
    }
}
