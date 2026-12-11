package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The function is plain Kotlin (design, "The Speech choice function", "Where it lives"): it imports nothing from `android` or `androidx`, reads no
 * preference and no file, and names none of the keys the function must never read.
 */
class SpeechChoicePurityTest {
    // Unit tests run in the app folder.
    private val source = File("src/main/kotlin/dev/sudharsana/babbleflow/SpeechChoice.kt")
    private val code get() = source.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }

    @Test fun `the file exists where the design puts it`() = assertTrue(source.absolutePath, source.exists())

    @Test fun `SpeechChoice kt imports nothing from android or androidx`() {
        val imports = code.filter { it.trimStart().startsWith("import ") }
        assertEquals("the function needs no import at all", emptyList<String>(), imports)
        assertTrue(code.none { Regex("""\bandroidx?\.""").containsMatchIn(it) })
    }

    @Test fun `SpeechChoice kt reads no preference and no file`() {
        val text = code.joinToString("\n")
        for (word in listOf("SharedPreferences", "appPrefs", "Context", "File(", "speech_choice", "use_local", "selected_speech_profile", "nativeAvailable", "SecureKeyStorage")) {
            assertTrue("SpeechChoice.kt must not mention $word", !text.contains(word))
        }
    }

    @Test fun `no new type is named SpeechChoice`() {
        val text = code.joinToString("\n")
        assertTrue(!Regex("""(class|object|interface|enum class|typealias)\s+SpeechChoice\b""").containsMatchIn(text))
    }
}
