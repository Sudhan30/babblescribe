package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Every request names the app in one way: the shared [USER_AGENT], with no app version (an exact version tells a provider which build a person runs).
 * This scans the sources, so a new request cannot bring its own text, and an old version string cannot come back.
 */
class UserAgentTest {
    private val roots = listOf("src", "app/src").map(::File).first { it.isDirectory }
        .let { src ->
            // Every source set that can ship, so a new one (debug, spike, a flavor) is covered without editing this test. Test sets are skipped.
            src.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith("test") && !it.name.startsWith("androidTest") }
                .flatMap { setOf(File(it, "kotlin"), File(it, "java")) }.filter { it.isDirectory }
        }

    private val sharedHeader = Regex("""(?:header|addHeader)\("User-Agent",\s*USER_AGENT\)""")

    /** Lines that set a User-Agent in any way but the shared constant, or that spell an app version. */
    internal fun offenders(file: String, source: String): List<String> = source.lines().withIndex().flatMap { (index, line) ->
        val code = line.trimStart()
        val comment = code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")
        buildList {
            if (!comment && line.contains("User-Agent", ignoreCase = true) && !sharedHeader.containsMatchIn(line)) add("$file:${index + 1} sets User-Agent to something else: ${line.trim()}")
            if (Regex("""BabbleScribe/\d""").containsMatchIn(line)) add("$file:${index + 1} has an app version in a User-Agent text: ${line.trim()}")
            if (!comment && file != "HttpIdentity.kt" && line.contains("\"BabbleScribe Android\"")) add("$file:${index + 1} repeats the User-Agent text instead of using USER_AGENT")
        }
    }

    @Test fun `the shared User-Agent names the app and the platform and no version`() = assertEquals("BabbleScribe Android", USER_AGENT)

    @Test fun `no source sets another User-Agent or spells an app version`() {
        val files = roots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertEquals("the sources are found", true, files.size > 100)
        assertEquals("a flavor source set is scanned too", true, roots.any { it.parentFile?.name == "oss" })
        val found = files.flatMap { offenders(it.name, it.readText()) }
        assertEquals("Use USER_AGENT from HttpIdentity.kt:\n" + found.joinToString("\n"), emptyList<String>(), found)
    }

    @Test fun `the scan itself catches a stale version, another literal and a copied text`() {
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe/0.1.1 Android")""").count { it.contains("sets User-Agent") })
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe/0.1.1 Android")""").count { it.contains("app version") })
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "curl/8")""").size)
        assertEquals(1, offenders("A.kt", """.header("User-Agent", "BabbleScribe Android")""").count { it.contains("repeats") })
        assertEquals(emptyList<String>(), offenders("A.kt", """.header("User-Agent", USER_AGENT)"""))
        assertEquals(emptyList<String>(), offenders("A.kt", """val request = Request.Builder().url(u).get().header("User-Agent", USER_AGENT).apply {"""))
    }
}
