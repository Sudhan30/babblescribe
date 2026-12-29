package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AGENTS.md invariant 4: nothing the user reads may single out one language. This scans every string literal in the main Kotlin
 * sources and every values resource file for "Tamil". Comments and identifiers are ignored. A literal that is not user facing (a model
 * prompt, for instance) opts out with `language-neutral-ok` in a comment on its own line or the line above.
 */
class LanguageNeutralWordingTest {
    private val marker = "language-neutral-ok"

    /** (line, text, marked) of every string literal outside comments. Handles comments, "..." and """...""" literals. [marked] is true when `language-neutral-ok` sits on the literal's line or the line above. */
    internal fun literals(source: String): List<Triple<Int, String, Boolean>> {
        val lines = source.lines()
        val found = mutableListOf<Triple<Int, String, Boolean>>()
        var i = 0
        var line = 1
        fun allowed(at: Int) = lines.getOrNull(at - 1)?.contains(marker) == true || lines.getOrNull(at - 2)?.contains(marker) == true
        fun add(text: String, startLine: Int) { found += Triple(startLine, text, allowed(startLine)) }
        while (i < source.length) {
            val ch = source[i]
            when {
                ch == '\n' -> { line++; i++ }
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                    line += source.substring(i, end).count { it == '\n' }
                    i = end
                }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it }
                    val body = source.substring(i + 3, end)
                    add(body, line)
                    line += body.count { it == '\n' }
                    i = minOf(end + 3, source.length)
                }
                ch == '"' -> {
                    var j = i + 1
                    while (j < source.length && source[j] != '"' && source[j] != '\n') j += if (source[j] == '\\') 2 else 1
                    add(source.substring(i + 1, minOf(j, source.length)), line)
                    i = j + 1
                }
                ch == '\'' -> { // a char literal such as '"' must not open a string
                    i += if (source.startsWith("'\\", i)) 4 else 3
                }
                else -> i++
            }
        }
        return found
    }

    /** (line, text) of each string literal that names Tamil and is not marked. */
    internal fun offendingLiterals(source: String): List<Pair<Int, String>> =
        literals(source).filter { (_, text, marked) -> text.contains("tamil", ignoreCase = true) && !marked }.map { it.first to it.second.trim().take(80) }

    @Test fun noUserVisibleStringSinglesOutOneLanguage() {
        val bad = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            offendingLiterals(f.readText()).map { "${f.name}:${it.first} ${it.second}" }
        }.toList() + File("src/main/res").walkTopDown().filter { it.isFile && it.parentFile.name.startsWith("values") && it.extension == "xml" }.flatMap { f ->
            f.readLines().withIndex().filter { (_, l) -> l.contains("tamil", ignoreCase = true) && !l.contains(marker) }.map { "${f.parentFile.name}/${f.name}:${it.index + 1}" }
        }.toList()
        assertTrue("Language neutral wording broken:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun theScannerFlagsLiteralsAndIgnoresCommentsIdentifiersAndMarkedPrompts() {
        val src = """
            // a Tamil comment is fine
            /** Tamil in a doc comment is fine */
            val hasTamil = true
            val a = "Choose Tamil alone"
            val c = '"'
            val b = "fine"
            // language-neutral-ok: prompt
            const val P = ${"\"\"\""}Tamil stays in script
            second line${"\"\"\""}
            val d = ${"\"\"\""}raw Tamil, not marked${"\"\"\""}
        """.trimIndent()
        assertEquals(listOf(4, 10), offendingLiterals(src).map { it.first })
    }

    // ---- Resource wording guards (design settings-and-routing, Part 6) ----

    private val legacyMarker = "brand-legacy"

    /** The `forbidden=` pattern from scripts/check-listing.sh, so the listing and the app share one list. */
    private fun forbiddenPattern(): Regex {
        val line = File("../scripts/check-listing.sh").readLines().first { it.startsWith("forbidden='") }
        return Regex(line.removePrefix("forbidden='").removeSuffix("'"), RegexOption.IGNORE_CASE)
    }

    /** Stems of the word for turning text into another language, in the app's locales. Spelled as escapes so this file stays clean. */
    private val localeStems = Regex("traduc|\u043f\u0435\u0440\u0435\u0432|\u7ffb\u8bd1|\u7ffb\u8a33|\u00e7evir", RegexOption.IGNORE_CASE)

    /** An em dash, en dash, horizontal bar, figure dash, or a spaced or doubled hyphen used as a separator. */
    private val separatorDash = Regex("[\u2012\u2013\u2014\u2015]|\\s-{1,2}\\s|--")

    private fun resourceFiles(): List<File> = File("src/main/res").walkTopDown()
        .filter { it.isFile && it.parentFile.name.startsWith("values") && it.name in setOf("strings.xml", "plurals.xml") }
        .sortedBy { it.path }.toList()

    internal fun wordingProblems(file: String, lines: List<String>, forbidden: Regex): List<String> {
        val out = mutableListOf<String>()
        lines.forEachIndexed { index, text ->
            if (text.contains(legacyMarker) || text.contains(marker)) return@forEachIndexed
            val at = "$file:${index + 1}"
            // The attribute that keeps a developer only string out of the locales is not wording.
            val shown = text.replace(" translatable=\"false\"", "")
            forbidden.find(shown)?.let { out += "$at forbidden term \"${it.value}\"" }
            localeStems.find(shown)?.let { out += "$at locale stem \"${it.value}\"" }
            // Only prose between tags counts; an XML comment or a resource name is not shown to the user.
            val prose = text.substringAfter('>', "").substringBeforeLast('<', "")
            separatorDash.find(prose)?.let { out += "$at dash used as a separator" }
        }
        return out
    }

    @Test fun noStringOrPluralResourceUsesForbiddenWordsLocaleStemsOrSeparatorDashes() {
        val forbidden = forbiddenPattern()
        val files = resourceFiles()
        assertTrue("Expected 9 strings.xml and 9 plurals.xml, found ${files.size}", files.size == 18)
        val bad = files.flatMap { f -> wordingProblems("${f.parentFile.name}/${f.name}", f.readLines(), forbidden) }
        assertTrue("Wording rules broken:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun theWordingScannerFlagsEachRuleAndSkipsMarkedLines() {
        val forbidden = forbiddenPattern()
        fun hits(line: String) = wordingProblems("t.xml", listOf(line), forbidden)
        assertEquals(0, hits("<string name=\"a\" translatable=\"false\">Debug build only</string>").size)
        assertEquals(1, hits("<string name=\"a\" translatable=\"false\">Learn languages fast</string>").size)
        assertEquals(1, hits("<string name=\"a\">Learn languages fast</string>").size)
        assertEquals(1, hits("<string name=\"a\">Try the lesson</string>").size)
        assertEquals(1, hits("<string name=\"a\">Se ha traducido</string>").size)
        assertEquals(1, hits("<string name=\"a\">\u7ffb\u8bd1\u3057\u307e\u3059</string>").size)
        assertEquals(1, hits("<string name=\"a\">Slow \u2014 but steady</string>").size)
        assertEquals(1, hits("<string name=\"a\">Slow - but steady</string>").size)
        assertEquals(0, hits("<string name=\"a\">Offline-first, no account</string>").size)
        assertEquals(0, hits("<string name=\"a\">Plain words</string>").size)
        assertEquals(0, hits("<string name=\"a\">kural-voice-v1 <!-- brand-legacy --></string>").size)
    }

    // ---- Polished in a chosen language: polishing, written in a language, never a conversion between languages ----

    private val polishedInKeys = listOf(
        "tt_fmt_polished_in", "tt_fmt_polished_in_hint", "polish_add_language", "polish_offer_run",
        "polish_tab_description", "polish_result_line", "polish_result_line_by",
    )

    /** What the seven strings said before: "in another language" and the locale forms of "in <language>" with no word for writing. Spelled as escapes so this file stays clean. */
    private val retiredPolishedInWording = Regex(
        "in another language|Polish in %|Polished in %|Polish, written|The same note|" + // en
            "en otro idioma|La misma nota|Pulir en %|Pulido en %|" + // es
            "dans une autre langue|La m\u00eame note|Retoucher en %|Retouch\u00e9 en %|" + // fr
            "in un.{1,2}altra lingua|La stessa nota|Rifinisci in %|Rifinito in %|" + // it
            "\u5225\u306e\u8a00\u8a9e\u3067|\u540c\u3058\u30ce\u30fc\u30c8|%1\\$.{0,2}\u3067\u6574\u5f62|" + // ja
            "em outro idioma|A mesma nota|Refinar em %|Refinado em %|" + // pt-BR
            "\u043d\u0430 \u0434\u0440\u0443\u0433\u043e\u043c \u044f\u0437\u044b\u043a\u0435|\u0422\u0430 \u0436\u0435 \u0437\u0430\u043c\u0435\u0442\u043a\u0430|\u0423\u043b\u0443\u0447\u0448\u0435\u043d\u043e \u043d\u0430 \u044f\u0437\u044b\u043a\u0435|\u0423\u043b\u0443\u0447\u0448\u0438\u0442\u044c \u0442\u0435\u043a\u0441\u0442: %|" + // ru
            "Ba\u015fka bir dilde|Ayn\u0131 not|dilinde d\u00fczenle|dilinde %2|" + // tr
            "\u7528\u53e6\u4e00\u79cd\u8bed\u8a00|\u540c\u4e00\u6761\u7b14\u8bb0|\u7528\u5176\u4ed6\u8bed\u8a00|\u7528%1\\$.\u6da6\u8272|\u5df2\u7528%1",
    )

    /** The word for "write" or "written" each locale uses now, so a string that fell back to "in <language>" is caught. */
    private val writtenStem = mapOf(
        "values" to "writ", "values-es" to "escri", "values-fr" to "r\u00e9dig", "values-it" to "scri", "values-ja" to "\u8a18\u8ff0",
        "values-pt-rBR" to "escr", "values-ru" to "\u043d\u0430\u043f\u0438\u0441", "values-tr" to "yaz", "values-zh-rCN" to "\u5199\u6210",
    )

    /** The seven strings as they stood before the rewording, copied from the raw XML (an Italian apostrophe is two characters there), in the order of [polishedInKeys]. Every one must still be caught. */
    private val retiredPolishedInStrings = mapOf(
        "values" to listOf(
            "Polished in another language",
            "The same note, written out in a language you choose.",
            "Polish in another language",
            "Polish in %1\$s",
            "Polished in %1\$s",
            "Polished in %1\$s.",
            "Polished in %1\$s by %2\$s.",
        ),
        "values-es" to listOf(
            "Pulida en otro idioma",
            "La misma nota, escrita en un idioma que elijas.",
            "Pulir en otro idioma",
            "Pulir en %1\$s",
            "Pulido en %1\$s",
            "Pulido en %1\$s.",
            "Pulido en %1\$s por %2\$s.",
        ),
        "values-fr" to listOf(
            "Retouch\u00e9e dans une autre langue",
            "La m\u00eame note, r\u00e9dig\u00e9e dans la langue de votre choix.",
            "Retoucher dans une autre langue",
            "Retoucher en %1\$s",
            "Retouch\u00e9 en %1\$s",
            "Retouch\u00e9 en %1\$s.",
            "Retouch\u00e9 en %1\$s par %2\$s.",
        ),
        "values-it" to listOf(
            "Rifinita in un\\'altra lingua",
            "La stessa nota, scritta in una lingua a tua scelta.",
            "Rifinisci in un\\'altra lingua",
            "Rifinisci in %1\$s",
            "Rifinito in %1\$s",
            "Rifinito in %1\$s.",
            "Rifinito in %1\$s da %2\$s.",
        ),
        "values-ja" to listOf(
            "\u5225\u306e\u8a00\u8a9e\u3067\u6574\u3048\u308b",
            "\u540c\u3058\u30ce\u30fc\u30c8\u3092\u3001\u9078\u3093\u3060\u8a00\u8a9e\u3067\u66f8\u304d\u76f4\u3057\u307e\u3059\u3002",
            "\u5225\u306e\u8a00\u8a9e\u3067\u6574\u5f62",
            "%1\$s \u3067\u6574\u5f62",
            "%1\$s\u3067\u6574\u5f62\u6e08\u307f",
            "%1\$s\u3067\u6574\u5f62\u6e08\u307f\u3002",
            "%1\$s\u3067\u6574\u5f62\u6e08\u307f\u3001%2\$s\u306b\u3088\u308b\u3002",
        ),
        "values-pt-rBR" to listOf(
            "Refinada em outro idioma",
            "A mesma nota, escrita em um idioma de sua escolha.",
            "Refinar em outro idioma",
            "Refinar em %1\$s",
            "Refinado em %1\$s",
            "Refinado em %1\$s.",
            "Refinado em %1\$s por %2\$s.",
        ),
        "values-ru" to listOf(
            "\u0423\u043b\u0443\u0447\u0448\u0435\u043d\u043e \u043d\u0430 \u0434\u0440\u0443\u0433\u043e\u043c \u044f\u0437\u044b\u043a\u0435",
            "\u0422\u0430 \u0436\u0435 \u0437\u0430\u043c\u0435\u0442\u043a\u0430, \u043d\u0430\u043f\u0438\u0441\u0430\u043d\u043d\u0430\u044f \u043d\u0430 \u0432\u044b\u0431\u0440\u0430\u043d\u043d\u043e\u043c \u0432\u0430\u043c\u0438 \u044f\u0437\u044b\u043a\u0435.",
            "\u0423\u043b\u0443\u0447\u0448\u0438\u0442\u044c \u0442\u0435\u043a\u0441\u0442 \u043d\u0430 \u0434\u0440\u0443\u0433\u043e\u043c \u044f\u0437\u044b\u043a\u0435",
            "\u0423\u043b\u0443\u0447\u0448\u0438\u0442\u044c \u0442\u0435\u043a\u0441\u0442: %1\$s",
            "\u0423\u043b\u0443\u0447\u0448\u0435\u043d\u043e \u043d\u0430 \u044f\u0437\u044b\u043a\u0435: %1\$s",
            "\u0423\u043b\u0443\u0447\u0448\u0435\u043d\u043e \u043d\u0430 \u044f\u0437\u044b\u043a\u0435: %1\$s.",
            "\u0423\u043b\u0443\u0447\u0448\u0435\u043d\u043e \u043d\u0430 \u044f\u0437\u044b\u043a\u0435: %1\$s. \u0412\u044b\u043f\u043e\u043b\u043d\u0438\u043b: %2\$s.",
        ),
        "values-tr" to listOf(
            "Ba\u015fka bir dilde d\u00fczenlenmi\u015f",
            "Ayn\u0131 not, se\u00e7ti\u011finiz bir dilde yaz\u0131lm\u0131\u015f.",
            "Ba\u015fka bir dilde d\u00fczenle",
            "%1\$s dilinde d\u00fczenle",
            "%1\$s dilinde d\u00fczenlendi",
            "%1\$s dilinde d\u00fczenlendi.",
            "%1\$s dilinde %2\$s ile d\u00fczenlendi.",
        ),
        "values-zh-rCN" to listOf(
            "\u7528\u53e6\u4e00\u79cd\u8bed\u8a00\u6da6\u8272",
            "\u540c\u4e00\u6761\u7b14\u8bb0,\u7528\u4f60\u9009\u62e9\u7684\u8bed\u8a00\u5199\u51fa\u3002",
            "\u7528\u5176\u4ed6\u8bed\u8a00\u6da6\u8272",
            "\u7528%1\$s\u6da6\u8272",
            "\u5df2\u7528%1\$s\u6da6\u8272",
            "\u5df2\u7528%1\$s\u6da6\u8272\u3002",
            "\u5df2\u7528%1\$s\u6da6\u8272\uff0c\u7531%2\$s\u5b8c\u6210\u3002",
        ),
)

    private fun stringValue(text: String, key: String): String? =
        Regex("<string name=\"$key\">(.*?)</string>").find(text)?.groupValues?.get(1)

    internal fun polishedInProblems(locale: String, xml: String): List<String> = polishedInKeys.mapNotNull { key ->
        val value = stringValue(xml, key) ?: return@mapNotNull "$locale/$key is missing"
        when {
            retiredPolishedInWording.containsMatchIn(value) -> "$locale/$key reads as converting between languages: $value"
            !value.contains(writtenStem.getValue(locale), ignoreCase = true) -> "$locale/$key does not say the result is written in the language: $value"
            else -> null
        }
    }

    @Test fun polishedInStringsSayWrittenInALanguageInEveryLocale() {
        val bad = writtenStem.keys.flatMap { locale -> polishedInProblems(locale, File("src/main/res/$locale/strings.xml").readText()) }
        assertTrue("Polished in wording broken:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun everyRetiredPolishedInStringIsStillCaughtInItsLocale() {
        assertEquals(writtenStem.keys, retiredPolishedInStrings.keys)
        retiredPolishedInStrings.forEach { (locale, values) ->
            assertEquals(polishedInKeys.size, values.size)
            // The pattern itself must match, not only the check for the word for writing.
            values.forEachIndexed { i, value ->
                assertTrue("$locale/${polishedInKeys[i]} escapes the retired pattern: $value", retiredPolishedInWording.containsMatchIn(value))
            }
            val xml = polishedInKeys.mapIndexed { i, key -> "<string name=\"$key\">${values[i]}</string>" }.joinToString("\n")
            assertEquals("$locale: every old string is a problem", polishedInKeys.size, polishedInProblems(locale, xml).size)
        }
    }

    @Test fun theItalianPatternReadsTheEscapedApostropheOfTheRawXml() {
        val ok = polishedInKeys.joinToString("\n") { "<string name=\"$it\">Rifinito, scritto in %1\$s</string>" }
        assertEquals(emptyList<String>(), polishedInProblems("values-it", ok))
        // The resource file holds un\'altra with a backslash, so the gap is two characters. "scri" is present, so only the pattern can catch it.
        val retired = "Rifinisci in un\\'altra lingua, scrivendo"
        val oneKey = ok.lines().mapIndexed { i, l -> if (i == 2) "<string name=\"polish_add_language\">$retired</string>" else l }.joinToString("\n")
        assertEquals(1, polishedInProblems("values-it", oneKey).size)
        // An unescaped apostrophe is caught too.
        assertEquals(1, polishedInProblems("values-it", oneKey.replace("un\\'altra", "un'altra")).size)
    }

    @Test fun thePolishedInScannerFailsOnTheOldWordingAndPassesTheNewWording() {
        val oldEn = polishedInKeys.joinToString("\n") { "<string name=\"$it\">Polished in another language</string>" }
        assertEquals(polishedInKeys.size, polishedInProblems("values", oldEn).size)
        val oldInline = polishedInKeys.joinToString("\n") { "<string name=\"$it\">Polished in %1\$s, written</string>" }
        assertEquals(polishedInKeys.size, polishedInProblems("values", oldInline).size)
        val oldEs = polishedInKeys.joinToString("\n") { "<string name=\"$it\">Pulido en %1\$s</string>" }
        assertEquals(polishedInKeys.size, polishedInProblems("values-es", oldEs).size)
        val newText = mapOf("polish_add_language" to "Polish and write in a language you choose", "polish_offer_run" to "Polish and write in %1\$s")
        val newEn = polishedInKeys.joinToString("\n") { "<string name=\"$it\">${newText[it] ?: "Polished, written in %1\$s"}</string>" }
        assertEquals(emptyList<String>(), polishedInProblems("values", newEn))
        assertEquals(1, polishedInProblems("values", newEn.replace(">Polish and write in %1\$s<", ">Polish %1\$s<")).size)
        assertEquals(1, polishedInProblems("values", newEn.lines().drop(1).joinToString("\n")).size)
        // The first rewrite of the two verb forms read as the Polish language written in another language.
        assertEquals(1, polishedInProblems("values", newEn.replace(">Polish and write in %1\$s<", ">Polish, written in %1\$s<")).size)
        assertEquals(1, polishedInProblems("values", newEn.replace(">Polish and write in a language you choose<", ">Polish, written in a language you choose<")).size)
        // The old hint said "written" but opened with "The same note", which reads as turning one note into another language.
        val hintTag = "<string name=\"tt_fmt_polished_in_hint\">"
        assertEquals(1, polishedInProblems("values", newEn.replace("${hintTag}Polished, written in %1\$s<", "${hintTag}The same note, written out in a language you choose.<")).size)
        val esAll = polishedInKeys.joinToString("\n") { "<string name=\"$it\">Pulido, escrito en %1\$s</string>" }
        assertEquals(emptyList<String>(), polishedInProblems("values-es", esAll))
        assertEquals(1, polishedInProblems("values-es", esAll.replace("${hintTag}Pulido, escrito en %1\$s<", "${hintTag}La misma nota, escrita en un idioma que elijas.<")).size)
    }

    /**
     * Hardcoded English literals in the Kotlin sources, per file: text passed to `Text(`, `title =`, `contentDescription =`, as the first argument to the
     * app's own components (`Section`, `NavRow`, `ListRow`, `SwitchRow`, `AppTopBar`, the dialogs, the buttons, `FormField`, `EmptyState` and the like), and
     * as `confirmText`, `dismissText`, `confirmLabel`, `dismissLabel`, `supporting` or `message`. Every user facing string belongs in a resource in all nine
     * languages. A file that is not listed has a ceiling of 0. A count may fall, never grow, and the files the finished look design touches must reach 0
     * in the PR that touches them (design finished look, G5). The numbers are the true counts on the day this list was reset (2026-11-25, lowered after the Settings and pickers milestones merged, and again when the flow screens, Insights, the Tools sheet and the model list reached 0).
     */
    private val literalCeiling = emptyMap<String, Int>()
    private val components = listOf(
        "Section", "NavRow", "ListRow", "SwitchRow", "NoteSwitchRow", "AppTopBar", "QuietDialog", "EditorialDialog", "ChoiceListDialog", "ModelPickerDialog",
        "PrimaryButton", "SecondaryButton", "QuietButton", "FormField", "EmptyState", "InlineStatus", "DialogText", "LearnMoreSettings", "LearnMore", "DisclosureRow",
    ).joinToString("|")
    private val literalPattern = Regex(
        """\bText\(\s*(?:text\s*=\s*)?"|\btitle\s*=\s*"|\bcontentDescription\s*=\s*"|\b(?:$components)\(\s*"|\b(?:confirmText|dismissText|confirmLabel|dismissLabel|supporting|message)\s*=\s*"""",
    )

    internal fun countLiterals(source: String) = literalPattern.findAll(source).count()

    @Test fun hardcodedLiteralCountsDoNotGrow() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.groupBy { it.name }
        val counts = sources.mapValues { (_, files) -> files.sumOf { countLiterals(it.readText()) } }
        val grown = counts.mapNotNull { (name, count) ->
            val ceiling = literalCeiling[name] ?: 0
            if (count > ceiling) "$name has $count hardcoded literals, the ceiling is $ceiling (use a string resource)" else null
        }.sorted()
        assertTrue("Hardcoded literals grew:\n" + grown.joinToString("\n"), grown.isEmpty())
        val stale = literalCeiling.keys.filter { it !in sources }
        assertTrue("The ceiling list names files that no longer exist (delete the entries): $stale", stale.isEmpty())
        // A ceiling above the true count hides a later regrowth: lower it when a file improves.
        val slack = literalCeiling.filter { (name, ceiling) -> (counts[name] ?: 0) < ceiling }.map { (name, ceiling) -> "$name: ceiling $ceiling, true count ${counts[name]}" }.sorted()
        assertTrue("Lower these ceilings to the true count:\n" + slack.joinToString("\n"), slack.isEmpty())
    }

    @Test fun theLiteralCounterCountsEveryFormAndIgnoresResources() {
        val src = "Text(\"a\")\nText(text = \"b\")\nText(stringResource(R.string.x))\nIcon(contentDescription = \"c\")\nfoo(title = \"d\")\nfoo(title = t)\n" +
            "Section(\"e\")\nNavRow(\"f\", null, {})\nListRow(\"g\")\nSwitchRow(\"h\", null, true, {})\nAppTopBar(\"i\")\nQuietDialog(\"j\", {}, \"k\") {}\n" +
            "EditorialDialog(\"l\", {}, \"m\", {}) {}\nChoiceListDialog(\"n\", emptyList(), \"\", {}, {})\nPrimaryButton(\"o\", {})\nSecondaryButton(\"p\", {})\nQuietButton(\"u\", {})\n" +
            "x(confirmText = \"q\", dismissText = \"r\")\nEmptyState(\"s\")\nSection(stringResource(R.string.x))\nNavRow(c.getString(R.string.y), null, {})\nFormField(\"t\", \"\", {})"
        // 4 earlier forms, 5 rows and bars, 4 dialogs, 3 buttons, confirmText and dismissText, EmptyState, FormField. The resource forms add nothing.
        assertEquals(19, countLiterals(src))
    }

    // ---- English sentences hiding in constants and helpers (Neon E-005) ----

    /**
     * Matches a literal that reads as an English sentence: after `${x}` and `$x` are blanked, two words of three or more letters in a row, with a space
     * between. Ids, test tags, pref keys and log tags have no such pair. A raw multi line literal (a model prompt) is skipped.
     */
    private val sentencePair = Regex("[A-Za-z]{3,}\\s+[A-Za-z]{3,}")
    private val interpolation = Regex("""\$\{[^}]*\}|\$[A-Za-z_][A-Za-z0-9_]*""")

    internal fun englishSentences(source: String): List<Pair<Int, String>> = literals(source).filter { (_, text, marked) ->
        !marked && !text.contains('\n') && sentencePair.containsMatchIn(text.replace(interpolation, "\u00a7"))
    }.map { it.first to it.second.trim().take(60) }

    /**
     * The screens, sheets and helpers whose English lived in constants and helper functions, which the literal counter above cannot see. Each count may fall,
     * never grow: a new sentence goes into a string resource in all nine languages. What is left in these files is not shown as written: a fixed message that
     * code stores or compares (shown through `userText`), a log line, or an error message that never reaches a screen.
     */
    private val sentenceCeiling = mapOf(
        "PolishStyleScreen.kt" to 0,
        // The floating mic: every word on the pill, the HUD, the toasts and the error panel is a string resource. Log lines carry `language-neutral-ok`.
        "OverlayErrors.kt" to 0,
        "OverlayPill.kt" to 0,
        "DictationOverlayService.kt" to 0,
        "TranscribeAgainSheet.kt" to 0,
        "Connections.kt" to 39,
        "MeetingScreen.kt" to 2,
        "SnippetBackup.kt" to 0,
        "AutomaticCleanup.kt" to 34,
        // The fifth is RecordingMessages.SYNC_PENDING: a key the recording stores, shown through the string resource.
        "RecordingRows.kt" to 5,
        "VoicePlayback.kt" to 3,
        "NotePage.kt" to 0,
        "AudioOnlyDetail.kt" to 0,
        "PolishedInTabs.kt" to 0,
        "HomeScreen.kt" to 0,
        "HistoryScreen.kt" to 0,
        // What is left in TranscriptHistory.kt: SQL, exception and backup failure messages, and field name fragments the scanner reads as sentences. Not note screen text.
        "TranscriptHistory.kt" to 10,
    )

    @Test fun englishSentencesInTheLocalisedFilesDoNotGrow() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.associateBy { it.name }
        val missing = sentenceCeiling.keys.filter { it !in sources }
        assertTrue("These files no longer exist (delete the entries): $missing", missing.isEmpty())
        val counts = sentenceCeiling.keys.associateWith { englishSentences(sources.getValue(it).readText()).size }
        val grown = counts.filter { (name, count) -> count > sentenceCeiling.getValue(name) }.map { (name, count) -> "$name has $count English sentences, the ceiling is ${sentenceCeiling.getValue(name)} (use a string resource)" }.sorted()
        assertTrue("English sentences grew:\n" + grown.joinToString("\n"), grown.isEmpty())
        val slack = counts.filter { (name, count) -> count < sentenceCeiling.getValue(name) }.map { (name, count) -> "$name: ceiling ${sentenceCeiling.getValue(name)}, true count $count" }.sorted()
        assertTrue("Lower these ceilings to the true count:\n" + slack.joinToString("\n"), slack.isEmpty())
    }

    /** `ChoiceListRows(...)` and `ChoiceListDialog(...)` take (id to label) pairs: the label is never a literal. */
    internal fun choiceLabelLiterals(source: String): Int =
        Regex("""\bChoiceList(?:Rows|Dialog)\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)""").findAll(source).sumOf { call -> Regex("""\bto\s+"[A-Za-z]""").findAll(call.value).count() }

    @Test fun choiceListLabelsAreNeverLiterals() {
        val bad = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.map { it.name to choiceLabelLiterals(it.readText()) }.filter { it.second > 0 }.map { "${it.first}: ${it.second}" }.toList()
        assertTrue("Literal labels passed to ChoiceListRows or ChoiceListDialog (use a string resource):\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun theSentenceScannerFindsSentencesAndSkipsIdsTagsAndMarkedPrompts() {
        val src = """
            const val A = "Turn on Save history to keep versions"
            val b = "sample-refusal"
            val c = "${'$'}{n} min kept"
            val d = "${'$'}seconds s"
            // language-neutral-ok: prompt
            val e = "Rewrite this note in plain words"
            val f = "demo-voice-v1"
            val g = "Goes to your server (${'$'}host)."
        """.trimIndent()
        assertEquals(listOf(1, 3, 8), englishSentences(src).map { it.first })
        assertEquals(1, choiceLabelLiterals("ChoiceListRows(listOf(\"now\" to \"As now\", \"off\" to label(c)), \"\") {}"))
        assertEquals(0, choiceLabelLiterals("ChoiceListRows(listOf(\"now\" to label(c)), \"\") {}"))
    }
}
