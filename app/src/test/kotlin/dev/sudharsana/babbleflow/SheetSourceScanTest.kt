package dev.sudharsana.babbleflow

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A pick one list belongs in an [dev.sudharsana.babbleflow.ui.components.AppSheet], never in a raw `ModalBottomSheet` and never in a centred
 * dialog (finished look design, G7 and PR 11). The scan reads the main sources and fails on either:
 *  1. a `ModalBottomSheet` call or import anywhere except `AppSheet.kt`;
 *  2. a centred dialog (`QuietDialog`, `EditorialDialog`, `AdaptiveAlertDialog`, `AlertDialog`, `Dialog`) whose own arguments or body hold the rows of a
 *     picker (`RadioButton(`, `ChoiceListRows(`, `ModelPickerBody(`, `ChoiceListDialog(`).
 * Confirmations, consent screens, result reviews and info pages stay centred dialogs: they hold text and buttons, not option rows.
 * [allowed] may only shrink: it names a file and the dialog it may keep until its milestone moves it onto a sheet. It starts empty.
 */
class SheetSourceScanTest {
    private val allowed = emptySet<String>()
    private val dialogNames = listOf("QuietDialog", "EditorialDialog", "AdaptiveAlertDialog", "AlertDialog", "Dialog")
    private val pickerRows = listOf("RadioButton(", "ChoiceListRows(", "ModelPickerBody(", "ChoiceListDialog(")

    private fun stripComments(source: String): String {
        val out = StringBuilder(); var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> i = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }

    /** The index just past the bracket that closes the one opened at [open] (strings and chars are skipped), or the end of [s]. */
    private fun closing(s: String, open: Int): Int {
        var depth = 0; var i = open
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '"' -> { i++; while (i < s.length && s[i] != '"') { if (s[i] == '\\') i++; i++ } }
                ch == '(' || ch == '{' -> depth++
                ch == ')' || ch == '}' -> { depth--; if (depth == 0) return i + 1 }
            }
            i++
        }
        return s.length
    }

    /** Every problem in one source file, as "file: what". [file] is the file name; AppSheet.kt is the one place a raw sheet is allowed. */
    internal fun problems(file: String, raw: String): List<String> {
        val source = stripComments(raw)
        val out = mutableListOf<String>()
        if (file != "AppSheet.kt" && Regex("""(?<![\w])ModalBottomSheet\s*\(|import\s+androidx\.compose\.material3\.ModalBottomSheet\b""").containsMatchIn(source)) {
            out += "$file: a raw ModalBottomSheet (use AppSheet)"
        }
        for (name in dialogNames) {
            Regex("""(?<!\w)${name}\s*\(""").findAll(source).forEach { call ->
                // Skip a declaration of the dialog itself (`fun EditorialDialog(`): the scan is about uses.
                if (source.substring(0, call.range.first).trimEnd().endsWith("fun")) return@forEach
                val argsOpen = call.range.last
                var end = closing(source, argsOpen)
                // A trailing lambda is the dialog's body.
                val rest = source.substring(end)
                val lambda = Regex("""^\s*\{""").find(rest)
                if (lambda != null) end = closing(source, end + lambda.range.last)
                val span = source.substring(call.range.first, end)
                pickerRows.firstOrNull { span.contains(it) }?.let { row ->
                    val key = "$file:$name"
                    if (key !in allowed) out += "$file: a centred $name holds picker rows ($row); open it in an AppSheet"
                }
            }
        }
        return out
    }

    @Test fun `no raw ModalBottomSheet and no centred picker dialog exists outside AppSheet`() {
        val files = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("the scan found no sources, so it is broken", files.size > 100 && files.any { it.name == "AppSheet.kt" })
        val bad = files.flatMap { problems(it.name, it.readText()) }
        assertTrue("Pickers belong in AppSheet:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun `the scanner flags a raw sheet and a picker dialog, and leaves confirmations and AppSheet alone`() {
        assertEquals(1, problems("X.kt", "import androidx.compose.material3.ModalBottomSheet\n").size)
        assertEquals(1, problems("X.kt", "fun a() { ModalBottomSheet(onDismissRequest = {}) { } }").size)
        assertEquals(0, problems("AppSheet.kt", "fun a() { ModalBottomSheet(onDismissRequest = {}) { } }").size)
        assertEquals(1, problems("X.kt", "fun a() { EditorialDialog(\"t\", {}, \"ok\", {}) { RadioButton(true, null) } }").size)
        assertEquals(1, problems("X.kt", "fun a() { AdaptiveAlertDialog(onDismissRequest = {}, text = { ChoiceListRows(l, \"\", {}) }, confirmButton = {}) }").size)
        assertEquals(1, problems("X.kt", "fun a() { QuietDialog(\"t\", {}, \"ok\", {}) {\n Column { ModelPickerBody(m, \"\", {}) } } }").size)
        assertEquals(1, problems("X.kt", "fun a() { dev.sudharsana.babbleflow.ui.components.EditorialDialog(\"t\", {}, \"ok\", {}) { RadioButton(true, null) } }").size)
        assertEquals(0, problems("X.kt", "fun a() { EditorialDialog(\"Delete?\", {}, \"Delete\", {}) { DialogText(\"Sure?\") } }").size)
        assertEquals(0, problems("X.kt", "fun a() { AppSheet({}) { ChoiceListRows(l, \"\", {}) } }").size)
        assertEquals(0, problems("X.kt", "@Composable internal fun EditorialDialog(\n title: String,\n) {\n QuietDialog(title) { Text(\"x\") }\n}").size)
        assertEquals(0, problems("X.kt", "// ModalBottomSheet( RadioButton(\n/* EditorialDialog(\"t\") { RadioButton( } */ fun a() {}").size)
    }
}
