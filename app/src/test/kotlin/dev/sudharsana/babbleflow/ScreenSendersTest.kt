package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Scans the app source for every literal `screen` name a sender can put in an Intent or pass to `navigate`,
 * and fails when one is unknown. An unknown name opens Home silently, so this is the only place a typo shows.
 */
class ScreenSendersTest {
    private val sourceDir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow")
        .map(::File).first { it.isDirectory }
    private val files = sourceDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private val literal = """"([^"\\$]*)""""
    private val quoted = Regex(literal)
    /** The text between the parentheses of a navigate call, allowing one level of nested parentheses. */
    private val navigateCalls = Regex("""\bnavigate\(([^()]*(?:\([^()]*\)[^()]*)*)\)""")
    private val senders = listOf(
        // navigate("x") inside screens, and openApp("x") from the voice keyboard
        Regex("""\bopenApp\($literal"""),
        // an Intent extra: putExtra("screen", "x") and the widget and tile helper openIntent(c, "x")
        Regex("""putExtra\("screen",\s*$literal"""), Regex("""openIntent\([^,()]+,\s*$literal"""),
        // pill and overlay fields that carry a screen name
        Regex("""\b(?:openApp|openScreen|settingsScreen)\s*=\s*(?:if\s*\([^)]*\)\s*)?$literal"""),
        // the wrapper activities in MainActivity.kt, ProviderSettingsActivity and ServerSettingsActivity
        Regex("""BabbleFlowActivity\($literal"""),
    )

    private fun found(): List<Pair<String, String>> = files.flatMap { f ->
        val text = f.readText()
        senders.flatMap { re -> re.findAll(text).map { f.name to it.groupValues[1] }.toList() } +
            // Every quoted name anywhere inside navigate( ... ), such as navigate(if (local) "models" else "providers").
            navigateCalls.findAll(text).flatMap { call -> quoted.findAll(call.groupValues[1]).map { f.name to it.groupValues[1] } }.toList()
    }

    @Test fun `the scan finds the senders it is meant to guard`() {
        val byFile = found().groupBy({ it.first }, { it.second })
        // QuickShortcuts.kt, MeetingRecording.kt and OverlayErrors.kt send Routes constants, which the compiler already checks.
        // Each file that must send is checked on its own, so adding a screen or a sender elsewhere never trips a global count.
        val expected = mapOf(
            "RecordingService.kt" to setOf("studio"),
            "HomeScreen.kt" to setOf("models", "providers", "setup", "studio"),
            "VoiceKeyboardPolicy.kt" to setOf("studio"),
            "MainActivity.kt" to setOf("typing"),
            "ProviderSettingsActivity.kt" to setOf("providers"),
            "ServerSettingsActivity.kt" to setOf("server"),
        )
        for ((name, names) in expected) {
            val sent = byFile[name].orEmpty().toSet()
            assertTrue("$name should send $names but sends $sent", sent.containsAll(names))
        }
    }

    @Test fun `the navigate scan sees every quoted name inside the call`() {
        val call = """navigate(if (local) "models" else "providers")"""
        val names = navigateCalls.findAll(call).flatMap { quoted.findAll(it.groupValues[1]).map { m -> m.groupValues[1] } }.toList()
        assertEquals(listOf("models", "providers"), names)
    }

    @Test fun `every screen name the app sends is known to the routing table`() {
        val unknown = found().filter { (_, name) -> !Routes.isKnown(name) }
        assertTrue("Unknown screen names would open Home: $unknown", unknown.isEmpty())
    }

    @Test fun `Routes constants sent by the overlay and the widget are known`() {
        for (route in listOf(Routes.STUDIO, Routes.MEETING, Routes.HISTORY, Routes.PERSONAL_VOICE, Routes.MODELS, Routes.PROVIDERS, Routes.SETTINGS))
            assertTrue(route, Routes.isKnown(route))
    }
}
