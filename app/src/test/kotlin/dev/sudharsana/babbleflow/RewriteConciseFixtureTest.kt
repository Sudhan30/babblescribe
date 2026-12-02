package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/**
 * The paired server's fixture for Make concise and Summarize, copied byte for byte from the paired server repository (tests/fixtures). Every case
 * must agree with the app's checks, so the phone and the server never disagree about what a rewrite may drop.
 */
class RewriteConciseFixtureTest {
    private val bytes = javaClass.classLoader!!.getResourceAsStream("rewrite-concise-cases.json")!!.readBytes()

    @Test fun `the fixture is the pinned copy of the server's`() {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("5816fd2be27f8fc47eabd3749adb1a2d0c67d9c7eed60680ae933233d1f8cee5", sha)
    }
    @Test fun `every case agrees with the app's rewrite checks`() {
        val cases = JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("cases")
        assertTrue(cases.length() >= 40)
        val wrong = mutableListOf<String>()
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val format = case.getString("format"); val input = case.getString("input"); val output = case.getString("output")
            val accepted = runCatching { TranscriptRewrite.validate(input, output); TranscriptRewrite.validateShape(format, input, output) }.isSuccess
            if (accepted != case.getBoolean("accepted")) wrong += case.getString("name")
        }
        assertEquals("cases the app judges differently from the server", emptyList<String>(), wrong)
    }
}
