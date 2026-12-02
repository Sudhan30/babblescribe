package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The shared strict JSON pre-check, and the audit payload that fooled the three old scans. */
class JsonGuardTest {
    private fun problem(text: String, depth: Int = 16) = JsonGuard.problem(text, depth)

    /** `{'q':'"','a':[[[...]]]}`: org.json reads `'"'` as a string, a scan that knows only double quotes reads it as the start of one. */
    private fun payload(levels: Int) = "{'q':'\"','a':" + "[".repeat(levels) + "]".repeat(levels) + "}"

    @Test fun `plain JSON passes at exactly the maximum depth and fails one past it`() {
        assertNull(problem("""{"a":[1,2,{"b":"x"}]}"""))
        assertNull(problem("[".repeat(16) + "]".repeat(16)))
        assertEquals(JsonGuard.Problem.TOO_DEEP, problem("[".repeat(17) + "]".repeat(17)))
        assertNull(problem("[[1]]", 2)); assertEquals(JsonGuard.Problem.TOO_DEEP, problem("[[1]]", 1))
    }
    @Test fun `brackets inside double quoted strings do not count and escapes are honoured`() {
        assertNull(problem("""{"a":"[[[[[[[[[[[[[[[[[[[[[[ { { {","b":"quote \" and ' and # and / inside"}"""))
        assertNull(problem("""{"a":"back\\"}"""))
    }
    @Test fun `single quotes comments and hash are refused outside strings`() {
        for (text in listOf("{'a':1}", "{\"a\":1} // note", "{\"a\":1} /* note */", "{\"a\":1} # note", "{\"a\":'x'}", "/**/{}", "{\"a\":1}/")) {
            assertEquals(text, JsonGuard.Problem.UNSUPPORTED, problem(text))
        }
    }
    @Test fun `unbalanced input is refused and the depth never goes below zero`() {
        for (text in listOf("}{", "]", "{}}", "{\"a\":[1}{", "{", "[[]", "{\"a\":\"unterminated}")) {
            assertEquals(text, JsonGuard.Problem.UNBALANCED, problem(text))
        }
        assertNull(problem(""))
    }
    @Test fun `the audit payload is refused by the guard`() {
        assertEquals(JsonGuard.Problem.UNSUPPORTED, problem(payload(30_000)))
        assertEquals(JsonGuard.Problem.UNSUPPORTED, problem(payload(3)))
    }

    @Test fun `a file backup with the audit payload is refused without a stack overflow`() {
        for (levels in listOf(3, 30_000)) {
            val error = assertThrows(IllegalArgumentException::class.java) { BackupArchive.parseDocument(payload(levels).toByteArray()) }
            assertTrue(error.message, error.message.orEmpty().contains("Unsupported backup JSON"))
        }
        // Comments and single quotes in an otherwise valid document are refused too.
        val valid = String(BackupArchive.encodeDocument(BackupSnapshot(1_700_000_000_000, listOf(TranscriptEntry(id = "n", createdAt = 1_700_000_000_000, text = "hello")))))
        assertNotNull(BackupArchive.parseDocument(valid.toByteArray()))
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.parseDocument(("$valid // x").toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.parseDocument(valid.replace("\"format\"", "'format'").toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { BackupArchive.parseDocument(("[".repeat(17) + "]".repeat(17)).toByteArray()) }
    }
    @Test fun `a labels reply with the audit payload is refused without a stack overflow`() {
        for (levels in listOf(3, 30_000)) {
            val raw = payload(levels).take(LabelsClient.MAX_BODY.toInt())
            assertThrows(LabelMalformed::class.java) { LabelsClient.parse(raw, setOf(1)) }
        }
        assertThrows(LabelMalformed::class.java) { LabelsClient.parse("{\"notes\":[[[[[[[[[[1]]]]]]]]]]}", setOf(1)) }
    }

    @Test fun `guarded decoders refuse deeply nested unused members before recursive parsing`() {
        val deep = "{\"unused\":" + "[".repeat(10000) + "0" + "]".repeat(10000) + "}"
        val justTooDeep = "{\"unused\":" + "[".repeat(JsonGuard.MAX_DEPTH) + "0" + "]".repeat(JsonGuard.MAX_DEPTH) + "}"
        assertThrows(org.json.JSONException::class.java) { JsonGuard.objectValue(justTooDeep) }
        assertThrows(org.json.JSONException::class.java) { JsonGuard.objectValue(deep) }
        assertThrows(org.json.JSONException::class.java) { JsonGuard.arrayValue("[".repeat(10000) + "]".repeat(10000)) }
        assertEquals("fine", JsonGuard.objectValue("{\"text\":\"fine\"}").getString("text"))
        assertEquals(2, JsonGuard.arrayValue("[1,2]").length())
        assertNull(PostProcessor.parseResponse(deep).text)
        assertNull(TranscriberClient.parseResponse(deep).text)
    }

    @Test fun `only the guarded parser may decode a string into a JSON object`() {
        val pattern = Regex("(?<![A-Za-z0-9_])(?:org\\.json\\.)?JSONObject\\(\\s*([^\\s)])")
        val offenders = mutableListOf<String>()
        for (folder in listOf("src/main/kotlin", "src/play/kotlin", "src/oss/kotlin")) {
            java.io.File(folder).walkTopDown().filter { it.extension == "kt" && it.name != "JsonGuard.kt" }.forEach { file ->
                val text = file.readText()
                pattern.findAll(text).forEach { match ->
                    if (!text.substring(match.range.first).startsWith("JSONObject(plan.aliases)"))
                        offenders += "${file.name}:${text.take(match.range.first).count { it == '\n' } + 1}"
                }
            }
        }
        assertEquals("New untrusted JSON must use JsonGuard", emptyList<String>(), offenders)
    }

    @Test fun `actual parser depth is bounded even when unquoted literals hide brackets from the preflight`() {
        for (depth in listOf(50, 10000)) {
            val bypass = "{a:x\",b:" + "[".repeat(depth) + "0" + "]".repeat(depth) + ",c:y\"}"
            assertNull("The old lexical preflight alone misses this lenient syntax", JsonGuard.problem(bypass, 32))
            assertThrows(org.json.JSONException::class.java) { JsonGuard.objectValue(bypass) }
            assertThrows(org.json.JSONException::class.java) { JsonGuard.lenientObjectValue(bypass) }
        }
        val deepValid = "{\"n\":" + "[".repeat(64) + "0" + "]".repeat(64) + "}"
        assertThrows(org.json.JSONException::class.java) { JsonGuard.lenientObjectValue(deepValid) }
        assertEquals("Buy milk.", JsonGuard.lenientObjectValue("{'text': 'Buy milk.'}").getString("text"))
    }
}
