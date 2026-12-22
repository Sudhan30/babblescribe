package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What makes an answer unusable, and which failures of a large part asking for its sections can cure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AnswerGuardsTest {
    private fun chat(finish: String, extra: String = "") = """{$extra"choices":[{"finish_reason":$finish,"message":{"content":"hello"}}]}"""

    @Test fun `a filter or a fault is refused in every format, whatever text came with it`() {
        for (body in listOf(chat("\"content_filter\""), chat("\"error\""),
            """{"stop_reason":"content_filter","content":[{"type":"text","text":"hello"}]}""",
            """{"stop_reason":"error","content":[{"type":"text","text":"hello"}]}""",
            """{"status":"incomplete","incomplete_details":{"reason":"content_filter"},"output":[{"content":[{"type":"output_text","text":"hello"}]}]}""",
            """{"status":"failed","output":[{"content":[{"type":"output_text","text":"hello"}]}]}""",
            """{"candidates":[{"finishReason":"SAFETY","content":{"parts":[{"text":"hello"}]}}]}""",
            chat("\"stop\"", """"error":{"message":"overloaded"},"""))) {
            val result = PostProcessor.parseResponse(body)
            assertNull(body, result.text); assertFalse(body, result.truncated)
        }
    }

    @Test fun `finish reasons are read in any case, and a safety or recitation stop is refused`() {
        for (reason in listOf("safety", "SAFETY", "recitation", "Content_Filter", "content_filtered", "ERROR", "Refusal")) {
            assertNull(reason, PostProcessor.parseResponse(chat("\"$reason\"")).text)
            assertNull(reason, PostProcessor.parseResponse("""{"stop_reason":"$reason","content":[{"type":"text","text":"hello"}]}""").text)
        }
        for (reason in listOf("LENGTH", "Max_Tokens")) assertTrue(reason, PostProcessor.parseResponse(chat("\"$reason\"")).truncated)
        assertTrue(PostProcessor.parseResponse("""{"stop_reason":"MAX_TOKENS","content":[{"type":"text","text":"hello"}]}""").truncated)
        assertEquals("hello", PostProcessor.parseResponse(chat("\"STOP\"")).text)
    }

    @Test fun `a think tag left in an answer is refused unless the speaker's text held it`() {
        val said = "we should think about the garden and the fence this week"
        for (answer in listOf("<think> We should think about the garden and the fence this week.", "We should think about the garden </THINK> and the fence this week.")) {
            assertTrue(answer, runCatching { FaithfulCleanup.validate(said, answer, false) }.isFailure)
        }
        FaithfulCleanup.validate(said, "We should think about the garden and the fence this week.", false)
        val written = "the tag <think> opens the reasoning of the model we tried"
        assertEquals("The tag <think> opens the reasoning of the model we tried.", FaithfulCleanup.validate(written, "The tag <think> opens the reasoning of the model we tried.", false))
    }

    @Test fun `a null error and a null finish reason are not a failure`() {
        for (body in listOf(chat("null"), chat("\"stop\"", """"error":null,"""),
            """{"error":null,"status":"completed","output":[{"content":[{"type":"output_text","text":"hello"}]}]}""",
            """{"candidates":[{"finishReason":null,"content":{"parts":[{"text":"hello"}]}}]}""")) {
            assertEquals(body, "hello", PostProcessor.parseResponse(body).text)
        }
    }

    @Test fun `an answer past the limit is refused unread`() {
        assertNull(PostProcessor.parseResponse(chat("\"stop\""), 4).text)
        assertEquals("hello", PostProcessor.parseResponse(chat("\"stop\""), 5).text)
    }

    @Test(timeout = 60_000) fun `think blocks are removed in one pass, however many never close`() {
        assertEquals("a b  c <think> d", ThinkingText.withoutBlocks("a <think>x</think>b <think></think> c <think> d"))
        assertEquals("", ThinkingText.withoutBlocks("<THINK>x</Think>"))
        assertEquals("hello", PostProcessor.sanitizeResponse("<THINK>x</THINK>hello"))
        assertFalse(CustomCheck.validate("hello", "<THINK>x</THINK>{\"text\":[\"hello\"]}").accepted)
        val open = "<think>".repeat(150_000) // over 1 MB
        for (text in listOf(open, "</think>".repeat(130_000) + open, "<think></think>".repeat(70_000))) {
            val started = System.nanoTime()
            PostProcessor.sanitizeResponse(text); ThinkingText.strip(text); CustomCheck.validate("hello", text)
            val millis = (System.nanoTime() - started) / 1_000_000
            println("1 MB of think tags: $millis ms")
            assertTrue("$millis ms", millis < 5_000)
        }
    }

    private fun http(code: Int, tooLarge: Boolean = code == 413, refused: Boolean = false) =
        CleanupHttpException(code, "", "", null, modelRefused = refused, tooLarge = tooLarge)

    @Test fun `only a failure that asking in sections can cure splits a part`() {
        val timedOut = runBlocking { runCatching { withTimeout(1) { kotlinx.coroutines.delay(1_000) } }.exceptionOrNull()!! }
        val tooBig = listOf(TruncatedAnswer(), timedOut, java.net.SocketTimeoutException("timeout"), java.io.InterruptedIOException("timeout"),
            http(413), http(504), http(408), http(524), http(400, tooLarge = true), http(429, tooLarge = true))
        tooBig.forEach { assertTrue(it.toString(), splitsPart(it) && tooBigForOneRequest(it)) }
        UnusableAnswer().let { assertTrue(splitsPart(it)); assertFalse(tooBigForOneRequest(it)) }
        // A connection that was never made says nothing about the size of the request.
        val no = listOf(java.net.SocketTimeoutException("failed to connect to /10.0.0.1 (port 80) after 10000ms"), java.net.SocketTimeoutException("Connect timed out"),
            java.net.ConnectException("refused"), http(413, refused = true), http(429), http(500), http(401), IllegalStateException("x"))
        no.forEach { assertFalse(it.toString(), splitsPart(it) || tooBigForOneRequest(it)) }
    }

    @Test fun `a large part has at most three minutes`() {
        assertEquals(12, CloudPolishPlan.seconds(""))
        assertEquals(180, CloudPolishPlan.seconds("a".repeat(100_000)))
        assertEquals(12 + CloudPolishPlan.estimateTokens("a".repeat(10_000)) / 40L, CloudPolishPlan.seconds("a".repeat(10_000)))
    }
}
