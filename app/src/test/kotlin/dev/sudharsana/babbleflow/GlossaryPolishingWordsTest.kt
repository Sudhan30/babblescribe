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
        "values-fr" to Regex("mise en forme|peaufin|polissage|\\blissage|affin", RegexOption.IGNORE_CASE),
        "values-pt-rBR" to Regex("polimento|\\bpolir\\b|aprimor|\\bpolid|\\bpoli(u|ndo)\\b", RegexOption.IGNORE_CASE),
        "values-ru" to Regex("доработ|шлифов|полиров|редактур", RegexOption.IGNORE_CASE),
        "values-tr" to Regex("\\bcila|metin(i)? düzenleme|düzeltme akışı", RegexOption.IGNORE_CASE),
    )

    /** The glossary word every text about polishing must carry. Japanese keeps the everyday verb and the finishing word too. */
    private val polishWord = mapOf(
        "values-es" to Regex("\\bpul(?!s)", RegexOption.IGNORE_CASE),
        "values-fr" to Regex("retouch", RegexOption.IGNORE_CASE),
        "values-it" to Regex("rifin", RegexOption.IGNORE_CASE),
        "values-ja" to Regex("整形|整え|仕上げ"),
        "values-pt-rBR" to Regex("refin", RegexOption.IGNORE_CASE),
        "values-ru" to Regex("улучш", RegexOption.IGNORE_CASE),
        "values-tr" to Regex("iyileştir", RegexOption.IGNORE_CASE),
        "values-zh-rCN" to Regex("润色"),
    )

    /** Texts that rightly lack the word: a style name that is the same everywhere, a sentence that names the step another way. */
    private val lacksTheWord = mapOf(
        "values-fr" to setOf("settings_polishing_style_polished", "l10n_fin_c_style_polished"),
        "values-zh-rCN" to setOf("settings_polishing_style_polished", "l10n_fin_c_style_polished"),
        "values-ru" to setOf("l10n_fin_a_polishing_punct"),
    )

    private fun file(res: String, name: String): File {
        val src = listOf("src", "app/src").map(::File).first { it.isDirectory }
        return File(src, "main/res/$res/$name.xml")
    }

    /** Every `<string>` as name to text, and every plural `<item>` as `name:quantity` to text. */
    private fun texts(res: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val strings = builder.parse(file(res, "strings")).getElementsByTagName("string")
        for (i in 0 until strings.length) { val e = strings.item(i) as Element; out[e.getAttribute("name")] = e.textContent }
        val plurals = builder.parse(file(res, "plurals")).getElementsByTagName("plurals")
        for (i in 0 until plurals.length) {
            val p = plurals.item(i) as Element
            val items = p.getElementsByTagName("item")
            for (j in 0 until items.length) { val item = items.item(j) as Element; out["${p.getAttribute("name")}:${item.getAttribute("quantity")}"] = item.textContent }
        }
        return out
    }

    internal fun offenders(strings: Map<String, String>, pattern: Regex): List<String> =
        strings.filterValues { pattern.containsMatchIn(it) }.map { (key, value) -> "$key: ${pattern.find(value)!!.value}" }

    /** Local keys whose English text (or, for a plural form English lacks such as ru few, the English `other`) says polish but whose own text lacks the glossary word. */
    internal fun missingTheWord(english: Map<String, String>, local: Map<String, String>, word: Regex, allowed: Set<String>): List<String> =
        local.keys.filter { key ->
            val name = key.substringBefore(':')
            val source = english[key] ?: if (':' in key) english["$name:other"] else null
            source != null && source.contains("polish", ignoreCase = true) && name !in allowed && !word.containsMatchIn(local.getValue(key))
        }

    @Test fun thePolishActionDiffersFromEditInEveryLocale() {
        locales.forEach { res ->
            val s = texts(res)
            assertNotEquals("$res: na_polish and corr_edit are the same word", s.getValue("corr_edit"), s.getValue("na_polish"))
        }
    }

    @Test fun noLocaleKeepsItsRetiredWords() {
        retired.forEach { (res, pattern) -> assertEquals(res, emptyList<String>(), offenders(texts(res), pattern)) }
    }

    @Test fun everyTextThatNamesPolishingCarriesTheGlossaryWord() {
        val english = texts("values")
        polishWord.forEach { (res, word) ->
            assertEquals(res, emptyList<String>(), missingTheWord(english, texts(res), word, lacksTheWord[res].orEmpty()))
        }
    }

    @Test fun theScansFindWhatTheyShould() {
        val fr = retired.getValue("values-fr")
        assertEquals(listOf("a: mise en forme", "b: lissage", "d: Affin"), offenders(mapOf("a" to "La mise en forme", "b" to "Le lissage", "c" to "Les mots de remplissage", "d" to "Affiner avec"), fr))
        assertTrue(offenders(mapOf("a" to "Retouche"), fr).isEmpty())
        val english = mapOf("polish_with" to "Polish with %1\$s", "x:one" to "Polished %1\$d section", "x:other" to "Polished %1\$d sections", "other" to "Nothing")
        val tr = polishWord.getValue("values-tr")
        assertEquals(listOf("polish_with", "x:one"), missingTheWord(english, mapOf("polish_with" to "ile düzelt", "x:one" to "bölüm düzenlendi", "other" to "x"), tr, emptySet()))
        assertTrue(missingTheWord(english, mapOf("polish_with" to "ile düzelt", "x:one" to "bölüm iyileştirildi"), tr, setOf("polish_with")).isEmpty())
        val ru = polishWord.getValue("values-ru")
        assertEquals(listOf("x:few"), missingTheWord(english, mapOf("x:one" to "Улучшен раздел", "x:few" to "Отредактировано раздела"), ru, emptySet()))
        val es = polishWord.getValue("values-es")
        assertEquals(listOf("polish_with"), missingTheWord(english, mapOf("polish_with" to "Pulsa con %1\$s"), es, emptySet()))
        assertTrue(missingTheWord(english, mapOf("polish_with" to "ile iyileştir", "x:one" to "bölüm iyileştirildi"), tr, emptySet()).isEmpty())
    }
}
