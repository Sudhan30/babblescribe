package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** A text client must come from [TextCall], so no caller can quietly build one with looser rules (ADR-006 section 4). */
class TextCallAdoptionTest {
    private fun source(name: String) = File("src/main/kotlin/dev/sudharsana/babbleflow/$name").readText()

    @Test fun `text callers build no client of their own`() {
        for (name in listOf("AutomaticCleanup.kt", "TranscriptRewrite.kt", "CommandProcessor.kt", "LabelsClient.kt"))
            assertFalse("$name builds its own OkHttpClient", source(name).contains("OkHttpClient.Builder()"))
    }

    @Test fun `the paired rewrite is sent through TextCall`() {
        val text = source("VoiceServerClient.kt")
        val rewrite = text.substring(text.indexOf("suspend fun rewrite("), text.indexOf("suspend fun downloadSpeech("))
        assertTrue(rewrite.contains("TextCall.send(")); assertFalse(rewrite.contains("client.newCall"))
    }
}
