package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationResourceTest {
    /** The 8 non-default locales every user facing string must exist in (AGENTS.md invariant 4). */
    private val locales = listOf("es", "fr", "it", "ja", "pt-rBR", "ru", "tr", "zh-rCN")

    @Test fun `the locale list matches the values directories on disk`() {
        val onDisk = File("src/main/res").listFiles().orEmpty()
            .filter { it.isDirectory && File(it, "strings.xml").exists() && it.name != "values" }
            .map { it.name.removePrefix("values-") }.sorted()
        assertEquals("A locale directory was added or removed; update this test and docs/GLOSSARY.md", locales.sorted(), onDisk)
    }

    @Test fun `every locale has the same string keys and format arguments as English`() {
        val english = readValues("values/strings.xml", "string", translatableOnly = true)
        locales.forEach { locale ->
            val translated = readValues("values-$locale/strings.xml", "string")
            assertEquals("English and $locale string keys differ", english.keys, translated.keys)
            english.forEach { (name, value) ->
                assertEquals("Format arguments differ for $locale/$name", formatArguments(value), formatArguments(translated.getValue(name)))
            }
        }
    }

    @Test fun `every locale has the same plural keys, the needed quantities and the same format arguments as English`() {
        val english = readPlurals("values/plurals.xml")
        locales.forEach { locale ->
            val translated = readPlurals("values-$locale/plurals.xml")
            assertEquals("English and $locale plural keys differ", english.keys, translated.keys)
            english.forEach { (name, quantities) ->
                val own = translated.getValue(name)
                // A locale may need more quantities than English (Russian has few and many), never fewer.
                assertTrue("$locale/$name lacks a quantity English has", own.keys.containsAll(quantities.keys))
                own.forEach { (quantity, value) ->
                    val reference = quantities[quantity] ?: quantities.getValue("other")
                    assertEquals("Format arguments differ for $locale/$name/$quantity", formatArguments(reference), formatArguments(value))
                }
            }
        }
    }

    private fun readValues(relativePath: String, tagName: String, translatableOnly: Boolean = false): Map<String, String> {
        val elements = parse(relativePath).getElementsByTagName(tagName)
        val values = linkedMapOf<String, String>()
        for (index in 0 until elements.length) {
            val element = elements.item(index) as Element
            // A developer only key is marked translatable="false" and lives in values/ alone.
            if (translatableOnly && element.getAttribute("translatable") == "false") continue
            val name = element.getAttribute("name")
            require(name !in values) { "Duplicate $tagName resource: $name ($relativePath)" }
            values[name] = element.textContent
        }
        return values
    }

    private fun readPlurals(relativePath: String): Map<String, Map<String, String>> {
        val elements = parse(relativePath).getElementsByTagName("plurals")
        val plurals = linkedMapOf<String, Map<String, String>>()
        for (index in 0 until elements.length) {
            val element = elements.item(index) as Element
            val name = element.getAttribute("name")
            require(name !in plurals) { "Duplicate plural resource: $name ($relativePath)" }
            val quantities = linkedMapOf<String, String>()
            val items = element.getElementsByTagName("item")
            for (itemIndex in 0 until items.length) {
                val item = items.item(itemIndex) as Element
                val quantity = item.getAttribute("quantity")
                require(quantity !in quantities) { "Duplicate quantity $name/$quantity ($relativePath)" }
                quantities[quantity] = item.textContent
            }
            plurals[name] = quantities
        }
        return plurals
    }

    private fun parse(relativePath: String) = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }.newDocumentBuilder().parse(File("src/main/res", relativePath))

    private fun formatArguments(value: String): List<String> =
        Regex("%(?:[1-9][0-9]*\\$)?[a-zA-Z]").findAll(value).map { it.value }.sorted().toList()
}
