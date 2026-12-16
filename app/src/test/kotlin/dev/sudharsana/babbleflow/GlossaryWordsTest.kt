package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** docs/GLOSSARY.md: the retired words stay out of the English strings. Consent text is the one exception, because a changed disclosure asks people to agree again. */
class GlossaryWordsTest {
    private val banned = listOf("private take", "text connection", "speech route", "paired server", "private server")
    private val disclosureKeys = setOf("a11y_disc_p4")

    internal fun offenders(strings: Map<String, String>, exceptions: Set<String> = disclosureKeys): List<String> =
        strings.filterKeys { it !in exceptions }.flatMap { (key, value) ->
            banned.filter { value.lowercase().contains(it) }.map { "$key: $it" }
        }

    private fun strings(res: String): Map<String, String> {
        val src = listOf("src", "app/src").map(::File).first { it.isDirectory }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(src, "main/res/$res/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i -> val e = nodes.item(i) as Element; e.getAttribute("name") to e.textContent }
    }

    @Test fun retiredWordsStayOutOfTheEnglishStrings() {
        assertEquals(emptyList<String>(), offenders(strings("values")))
    }

    @Test fun theWritingConnectionNoticeNamesSettingsAdvancedWritingInEveryLocale() {
        listOf("values", "values-es", "values-fr", "values-it", "values-ja", "values-pt-rBR", "values-ru", "values-tr", "values-zh-rCN").forEach { res ->
            val s = strings(res)
            val text = s.getValue("command_choose_writing_connection")
            val path = listOf("routes_title_settings", "settings_more_advanced_title", "routes_title_writing").map { s.getValue(it) }
            assertTrue("$res: $text", path.all { text.contains(it) } && path == path.sortedBy { text.indexOf(it) })
        }
    }

    @Test fun theScanFailsOnARetiredWordAndSkipsOnlyTheDisclosure() {
        val sample = mapOf("a" to "Finish the Private Take first", "b" to "Uses your paired server", "a11y_disc_p4" to "goes to your paired server", "c" to "Fine")
        assertEquals(listOf("a: private take", "b: paired server"), offenders(sample))
        assertTrue(offenders(mapOf("a11y_disc_p4" to "your paired server")).isEmpty())
    }
}
