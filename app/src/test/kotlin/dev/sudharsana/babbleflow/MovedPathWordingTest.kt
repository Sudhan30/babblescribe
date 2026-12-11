package dev.sudharsana.babbleflow

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * In each of the nine languages, no string names a moved screen by its old path ("Settings, (screen)"),
 * and the rewritten path strings name Advanced.
 */
class MovedPathWordingTest {
    private val resDir = listOf("src/main/res", "app/src/main/res").map(::File).first { it.isDirectory }
    private val locales = listOf("values", "values-es", "values-fr", "values-it", "values-ja", "values-pt-rBR", "values-ru", "values-tr", "values-zh-rCN")

    private val movedTitleKeys = listOf(
        "routes_title_writing",
        "routes_title_personal_voice",
        "settings_more_server_title",
        "settings_more_connections_title",
        "settings_more_usage_title",
        "settings_speech_speakers_title",
        "settings_speech_flow_title",
        "settings_speech_models_title",
        "settings_polishing_flow_title",
    )

    private fun readStrings(locale: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(resDir, "$locale/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val e = nodes.item(i) as Element
            e.getAttribute("name") to e.textContent.replace("\\'", "'")
        }
    }

    @Test fun `no string in any language names a moved screen by its old Settings path`() {
        val offenders = checkStrings { readStrings(it) }
        assertTrue("Found old Settings path in strings.xml:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }

    internal fun checkStrings(load: (String) -> Map<String, String>): List<String> {
        val offenders = mutableListOf<String>()
        for (locale in locales) {
            val strings = load(locale)
            val settings = strings.getValue("routes_title_settings")
            val advanced = strings.getValue("settings_more_advanced_title")
            val movedTitles = movedTitleKeys.map { strings.getValue(it) }
            for ((key, value) in strings) {
                val scrubbed = value.replace(advanced, "__ADVANCED__")
                for (title in movedTitles) {
                    val oldPatterns = listOf(
                        "$settings, $title",
                        "$settings、$title",
                        "“$settings”的“$title”",
                    )
                    if (oldPatterns.any { scrubbed.contains(it, ignoreCase = false) }) {
                        offenders += "$locale/$key still names old path for $title: $value"
                    }
                }
            }
            for (key in listOf("setup_polish_no_writing", "personal_voice_sample_empty", "personal_voice_queued", "speakerscr_gate_on", "speakerscr_gate_off")) {
                val value = strings.getValue(key)
                if (!value.contains(advanced, ignoreCase = false)) {
                    offenders += "$locale/$key must name $advanced: $value"
                }
            }
        }
        return offenders
    }
}
