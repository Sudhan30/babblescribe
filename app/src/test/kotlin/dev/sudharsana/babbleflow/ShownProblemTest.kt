package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.runBlocking

/** What a screen may show for a failure, and the input limits that keep long or unusual text harmless. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShownProblemTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val oldCall = RewriteRun.call
    @After fun restore() { RewriteRun.call = oldCall }

    private val address = "Failed to connect to /192.168.1.20:8000"

    @Test fun `exception text from the network or a server never reaches the screen`() {
        for (e in listOf(ConnectException(address), IOException(address), IllegalStateException("Server says: private words"), RuntimeException(address))) {
            val shown = e.shownProblem(c)
            assertFalse(shown, shown.contains("192.168") || shown.contains("private words"))
        }
    }

    @Test fun `the app's own sentences are still shown`() {
        assertEquals("Text response too large", UserFacing("Text response too large").shownProblem(c))
        assertEquals(TranscriptRewrite.NOT_SHORTER, IllegalArgumentException(TranscriptRewrite.NOT_SHORTER).shownProblem(c))
        assertEquals(PolishedIn.CHANGED_NUMBER, IllegalArgumentException(PolishedIn.CHANGED_NUMBER).shownProblem(c))
        assertEquals(userText(c, PhoneOnly.REWRITE_PAUSED), IllegalStateException(PhoneOnly.REWRITE_PAUSED).shownProblem(c))
    }

    @Test fun `the server screen shows the app's own words and never exception text`() {
        for (e in listOf(ConnectException(address), IOException(address), IllegalStateException("Unterminated string: private words"))) {
            val shown = pairedProblem(c, e, R.string.l10n_srv_cannot_reach)
            assertFalse(shown, shown.contains("192.168") || shown.contains("private words"))
        }
        val own = IllegalArgumentException("Enter a model name")
        assertEquals("Enter a model name", pairedProblem(c, own, R.string.l10n_srv_check_details))
    }

    @Test fun `server text loses invisible tag characters wherever it is cleaned`() {
        val hidden = "he" + tag("secret") + "llo"
        assertEquals("Server says: hello", serverSays(hidden))
        assertEquals("Server says: " + flag + tag("gbsct") + cancel, serverSays(flag + tag("gbsct") + cancel))
        val body = JSONObject().put("text", "x").put("words", org.json.JSONArray().put(JSONObject().put("word", hidden).put("start", 0).put("end", 1)))
            .put("segments", org.json.JSONArray().put(JSONObject().put("text", hidden).put("start", 0).put("end", 1))).toString()
        val parsed = TimedSpeechParser.parse(body, 30_000)
        assertEquals("hello", parsed.words!!.single().text)
        assertEquals("hello", parsed.segments!!.single().text)
        val scribe = JSONObject().put("words", org.json.JSONArray().put(JSONObject().put("type", "word").put("text", hidden).put("start", 0).put("end", 1))).toString()
        assertEquals("hello", ScribeAnswer.parse(scribe.byteInputStream(), 30_000).words!!.single().text)
        val labels = JSONObject().put("notes", org.json.JSONArray()).put("model", hidden).toString()
        assertEquals("hello", LabelsClient.parse(labels, emptySet()).model)
    }

    @Test fun `a note action that fails on the network does not show the address`() {
        c.appPrefs().edit().clear().commit()
        val own = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
        c.saveConnection(own, ""); c.activateText(own, true)
        RewriteRun.call = { _, _, _, _, _ -> throw ConnectException(address) }
        val line = runBlocking { RewriteRun.run(c, "summary", "a long rambling note about the plan", false) }.line
        assertEquals(c.getString(R.string.problem_network), line)
    }

    @Test fun `a parser failure never quotes the answer`() {
        for (body in listOf("\"private words\"", "private words", "{\"choices\":\"private words\"}")) {
            val speech = TranscriberClient.parseResponse(body).error.orEmpty()
            val text = PostProcessor.parseResponse(body).error.orEmpty()
            assertFalse(speech, speech.contains("private"))
            assertFalse(text, text.contains("private"))
        }
    }

    private fun millis(block: () -> Unit): Long {
        val start = System.nanoTime(); block(); return (System.nanoTime() - start) / 1_000_000
    }

    @Test(timeout = 60_000) fun `tag detection stays quick on a long run of open brackets`() {
        for (open in listOf("[", "(", "*", "[(", "[music ")) {
            val text = open.repeat(100_000)
            val took = millis { NonSpeechTags.isOnlyTags(text) }
            assertTrue("$open took $took ms", took < 2_000)
        }
        assertTrue(NonSpeechTags.isOnlyTags("[Music] (silence) ".repeat(1_000)))
        assertFalse(NonSpeechTags.isOnlyTags("[ [music] hello"))
        assertTrue(NonSpeechTags.isOnlyTags("*upbeat music*"))
    }

    @Test(timeout = 60_000) fun `a draft made of line breaks is checked quickly`() {
        val original = "a note ".repeat(3_000)
        for (brk in listOf("\n", "\r\n")) {
            val took = millis { TranscriptRewrite.validate(original, "a" + brk.repeat(80_000 / brk.length) + "b") }
            assertTrue("took $took ms", took < 3_000)
        }
        // A list number is still not an invented number.
        TranscriptRewrite.validate("milk and eggs", "  1. milk\n\t2) eggs")
    }

    private fun tag(s: String) = s.map { String(Character.toChars(0xE0000 + it.code)) }.joinToString("")
    private val flag = String(Character.toChars(0x1F3F4))
    private val cancel = String(Character.toChars(0xE007F))

    @Test fun `invisible tag characters are dropped and the three real flags stay`() {
        assertEquals("ab", sanitizeInsertedText("a" + tag("hidden") + "b" + cancel))
        for (region in listOf("gbeng", "gbsct", "gbwls")) {
            val real = flag + tag(region) + cancel
            assertEquals("go $real now", sanitizeInsertedText("go $real now"))
        }
        assertEquals(flag, sanitizeInsertedText(flag + tag("secret") + cancel))
        assertEquals("👨‍👩‍👧 தமிழ்", sanitizeInsertedText("👨‍👩‍👧 தமிழ்"))
    }

    @Test fun `one pass is final even when a removal would join two halves`() {
        val joined = "\uDB40\uDB40\uDC41\uDC41"
        assertEquals("", sanitizeInsertedText(joined))
        assertEquals("ab", sanitizeInsertedText("a\uD83Cb\uDFF4"))
        val real = "😀 " + flag + tag("gbsct") + cancel + " 🇬🇧 𠮷"
        assertEquals(real, sanitizeInsertedText(real))
        for (text in listOf(joined, real, "x" + joined + "y", "\uDB40\u0001\uDC41")) {
            val once = sanitizeInsertedText(text)
            assertEquals(once, sanitizeInsertedText(once))
        }
    }
}
