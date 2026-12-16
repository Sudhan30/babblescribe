package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * D-014 and D-018 of the design review. A screen never builds a user visible English literal: it reads strings.xml, so every
 * locale gets the words. This scans every .kt file under main, oss and play and fails on a new English phrase unless it is a
 * mapped key in [UserText.known], [RecordingMessages.known], [DownloadMessages.known], or [FinalText.known], or listed in the
 * explicit allowlist resource for model prompts, log tags, stored keys, diagnostics, and developer invariants.
 */
class UserVisibleLiteralsGuardTest {
    private val srcRoot = listOf("src", "app/src").map(::File).first { it.isDirectory }
    private val dir = File(srcRoot, "main/kotlin/dev/sudharsana/babbleflow")

    private val known: Set<String> by lazy {
        UserText.known + RecordingMessages.known + DownloadMessages.known + FinalText.known
    }

    private val allowed: Set<String> by lazy {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("user-visible-literals-allowlist.txt")) {
            "Missing user-visible-literals-allowlist.txt"
        }
        stream.bufferedReader().readLines()
            .map { it.trimEnd('\r', '\n') }
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .map { it.substringBefore(" # brand-legacy").replace("\\n", "\n") }
            .toSet()
    }

    private val phrase = Regex("""^[A-Z][a-z]+(?:[ ,.'’:…→A-Za-z0-9${'$'}{}%()-]*)$""")

    internal fun findOffenders(source: String, fileName: String): List<String> {
        val lines = source.lines()
        return LanguageNeutralWordingTest().literals(source).filter { (line, text, _) ->
            val code = lines[line - 1]
            phrase.matches(text) && text !in known && text !in allowed && !text.startsWith("BabbleScribe") &&
                listOf("testTag(", "Regex(", "getString(", "stringResource(", "Log.", "Shape(").none { it in code } &&
                !code.trimStart().startsWith("import ") && !code.contains("prefs") && !code.contains("Prefs") &&
                !Regex("""\bto R\.string""").containsMatchIn(code)
        }.map { (line, text, _) -> "$fileName:$line \"$text\"" }
    }

    @Test fun `no unmapped user visible English literal sits in main, oss or play`() {
        val roots = listOf("main/kotlin", "oss/kotlin", "play/kotlin").map { File(srcRoot, it) }.filter { it.isDirectory }
        val offenders = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.flatMap { file ->
                findOffenders(file.readText(), file.relativeTo(srcRoot).path)
            }.toList()
        }
        assertEquals("Move these literals to strings.xml in all 9 locales (or allowlist non-UI literals):\n" + offenders.joinToString("\n"), emptyList<String>(), offenders)
    }

    @Test fun `the scan itself catches an English literal`() {
        val sample = "Text(\"Retry transcription\")\nTextButton(onClick) { Text(\"Cancel\") }"
        val hits = LanguageNeutralWordingTest().literals(sample).filter { phrase.matches(it.second) }.map { it.second }
        assertEquals(listOf("Retry transcription", "Cancel"), hits)
    }

    @Test fun `the guard catches require and unmapped const val`() {
        val sample = """
            require(x) { "Enter a name" }
            const val UNMAPPED = "Unmapped error"
            const val MAPPED = "${UserText.POLISH_CHOICE_NEEDED}"
        """.trimIndent()
        val hits = findOffenders(sample, "Sample.kt")
        assertEquals(2, hits.size)
        assertTrue(hits[0].contains("Enter a name"))
        assertTrue(hits[1].contains("Unmapped error"))
    }

    // D-018: one name for the paired server in every label, in every locale.

    private val locales = listOf("values", "values-es", "values-fr", "values-it", "values-ja", "values-pt-rBR", "values-ru", "values-tr", "values-zh-rCN")
    private val stem = mapOf(
        "values" to "my gpu server", "values-es" to "mi servidor gpu", "values-fr" to "mon serveur gpu", "values-it" to "mio server gpu", "values-ja" to "自分のgpuサーバー",
        "values-pt-rBR" to "meu servidor gpu", "values-ru" to "gpu", "values-tr" to "gpu sunucum", "values-zh-rCN" to "我的 gpu 服务器",
    )
    private val labelKeys = listOf(
        "settings_speech_choice_server", "settings_writing_paired_summary", "settings_writing_paired_server", "settings_more_server_title", "routes_title_server", "routes_back_server",
        "share_sheet_dest_server", "share_sheet_dest_both", "l10n_fin_b_your_server", "l10n_fin_b_k_gpu_server", "flowscr_paired_note", "lo_use_paired_server", "lo_route_server", "l10n_su_w_paired_later",
        "tt_server_paired", "server_save_and_use", "delete_note_also_server", "l10n_st_lr_pair_first", "l10n_set_cmd_uses_text_model", "settings_typing_commands_on",
    )

    private fun readStrings(res: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(dir.parentFile.parentFile.parentFile.parentFile, "res/$res/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i -> val e = nodes.item(i) as Element; e.getAttribute("name") to e.textContent.replace("\\'", "'") }
    }

    @Test fun `the paired server is called My GPU server in every label and locale`() {
        locales.forEach { res ->
            val strings = readStrings(res)
            labelKeys.forEach { key ->
                val value = strings.getValue(key).lowercase()
                assertTrue("$res/$key should name the paired server \"${stem.getValue(res)}\": $value", value.contains(stem.getValue(res)))
                if (res == "values-ru") assertTrue("$res/$key should say \"мой\": $value", value.contains("мо"))
            }
        }
        val english = readStrings("values")
        listOf("Paired server", "paired server", "My server", "my server").forEach { old ->
            labelKeys.forEach { key -> assertTrue("$key still says $old", !english.getValue(key).contains(old) || english.getValue(key).contains("GPU")) }
        }
        assertEquals("My GPU server", english.getValue("settings_more_server_title"))
    }
}
