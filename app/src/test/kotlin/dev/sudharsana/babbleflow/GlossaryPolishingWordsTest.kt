package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** docs/GLOSSARY.md: one word for polishing in each locale, and the Polish action never shares a word with Edit. */
class GlossaryPolishingWordsTest {
    private val locales = listOf("values", "values-es", "values-fr", "values-it", "values-ja", "values-pt-rBR", "values-ru", "values-tr", "values-zh-rCN")

    /** The words each locale retired for polishing, or for the Spanish writing connection. */
    private val retired = mapOf(
        "values-es" to Regex("conexi[oó]n(es)? de escritura|instrucciones de escritura", RegexOption.IGNORE_CASE),
        "values-fr" to Regex("mise en forme|peaufin|polissage|\\blissage", RegexOption.IGNORE_CASE),
        "values-pt-rBR" to Regex("polimento|\\bpolir\\b|aprimor|\\bpolid", RegexOption.IGNORE_CASE),
        "values-ru" to Regex("доработ|шлифов", RegexOption.IGNORE_CASE),
        "values-tr" to Regex("\\bcila|metin(i)? düzenleme|düzeltme akışı", RegexOption.IGNORE_CASE),
    )

    private fun strings(res: String): Map<String, String> {
        val src = listOf("src", "app/src").map(::File).first { it.isDirectory }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(src, "main/res/$res/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i -> val e = nodes.item(i) as Element; e.getAttribute("name") to e.textContent }
    }

    internal fun offenders(strings: Map<String, String>, pattern: Regex): List<String> =
        strings.filterValues { pattern.containsMatchIn(it) }.map { (key, value) -> "$key: ${pattern.find(value)!!.value}" }

    @Test fun thePolishActionDiffersFromEditInEveryLocale() {
        locales.forEach { res ->
            val s = strings(res)
            assertNotEquals("$res: na_polish and corr_edit are the same word", s.getValue("corr_edit"), s.getValue("na_polish"))
        }
    }

    @Test fun noLocaleKeepsItsRetiredWords() {
        retired.forEach { (res, pattern) -> assertEquals(res, emptyList<String>(), offenders(strings(res), pattern)) }
    }

    @Test fun theScanFindsARetiredWord() {
        val fr = retired.getValue("values-fr")
        assertEquals(listOf("a: mise en forme", "b: lissage"), offenders(mapOf("a" to "La mise en forme", "b" to "Le lissage", "c" to "Les mots de remplissage"), fr))
        assertTrue(offenders(mapOf("a" to "Retouche"), fr).isEmpty())
    }
}
