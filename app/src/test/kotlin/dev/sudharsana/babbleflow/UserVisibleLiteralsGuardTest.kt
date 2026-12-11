package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * D-014 and D-018 of the design review. A screen never builds a user visible English literal: it reads strings.xml, so every
 * locale gets the words. This scans the screens that once did and fails on a new English phrase. A literal that is a stored key or an
 * internal id goes in [allowed]; anything else belongs in all 9 strings.xml files. The paired server also has one name in every label.
 */
class UserVisibleLiteralsGuardTest {
    private val dir = listOf("src/main/kotlin/dev/sudharsana/babbleflow", "app/src/main/kotlin/dev/sudharsana/babbleflow").map(::File).first { it.isDirectory }

    private val scanned = listOf(
        "PreferenceDialogs.kt", "StudioScreen.kt", "ModelsScreen.kt", "ModelsPolishing.kt", "QuickRecord.kt", "StepSheet.kt", "UsageScreen.kt", "BabbleFlowApp.kt",
        "SetupScreen.kt", "FirstRun.kt", "PolishingSettingsScreen.kt", "TextTools.kt", "BackupScreen.kt", "GuidedSetup.kt", "AdvancedSettingsScreen.kt",
    )

    /** Literals that are keys, ids or file names, never shown as written. Filter keys are mapped to resources where they are drawn. */
    private val allowed = setOf(
        "All", "Downloaded", "Fits my languages", "Light", "Polished", "Custom", "Cleaned", "My GPU server", "GPU server", "On my phone", "My cloud key",
        "BabbleScribe-transcript.txt", "This note was removed from history",
        "Balance not available with this key", "Could not check the balance",
    )

    private val phrase = Regex("""^[A-Z][a-z]+(?:[ ,.'’:…→A-Za-z0-9${'$'}{}%()-]*)$""")

    @Test fun `no user visible English literal sits in the screens that were moved to resources`() {
        val offenders = scanned.flatMap { name ->
            val file = File(dir, name)
            val source = file.readText()
            val lines = source.lines()
            LanguageNeutralWordingTest().literals(source).filter { (line, text, _) ->
                val code = lines[line - 1]
                phrase.matches(text) && text !in allowed && !text.startsWith("BabbleScribe") &&
                    listOf("testTag(", "Regex(", "const val", "getString(", "stringResource(", "error(", "check(", "require(", "Log.", "Shape(").none { it in code } &&
                    !code.trimStart().startsWith("import ") && !code.contains("prefs") && !code.contains("Prefs") && !Regex("""\bto R\.string""").containsMatchIn(code)
            }.map { (line, text, _) -> "$name:$line \"$text\"" }
        }
        assertEquals("Move these literals to strings.xml in all 9 locales:\n" + offenders.joinToString("\n"), emptyList<String>(), offenders)
    }

    @Test fun `the scan itself catches an English literal`() {
        val sample = "Text(\"Retry transcription\")\nTextButton(onClick) { Text(\"Cancel\") }"
        val hits = LanguageNeutralWordingTest().literals(sample).filter { phrase.matches(it.second) }.map { it.second }
        assertEquals(listOf("Retry transcription", "Cancel"), hits)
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
        "tt_server_paired", "server_save_and_use", "delete_note_also_server",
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
