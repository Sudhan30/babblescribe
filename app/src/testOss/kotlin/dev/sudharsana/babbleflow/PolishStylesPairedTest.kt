package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** ADR-009 S3: requests, revisions, whole note mode and the paired contract, against mock servers on plain HTTP (the oss build). */
class PolishStylesPairedTest : PolishStylesFixture() {
    // Light: byte identical to 0.18

    @Test fun `a light route sends the request 0_18 sent and files parts under the 0_18 revision`() {
        MockWebServer().use { server ->
            val echo = Echo { "Hello there." }; server.dispatcher = echo
            val route = route(server)
            assertEquals(PolishStyles.DEFAULT, route.style); assertFalse(route.onPhone)
            assertEquals("cleaned", clean(route).outcome)
            val data = JSONObject().put("target", "hello there").put("before_context", "").put("after_context", "").put("language", "en")
                .put("dictionary", JSONArray().put("BabbleScribe")).toString()
            val expected = textModelRequest(FaithfulCleanup.PROMPT, data, route.key, route.profile!!.cleanupConfig(), CloudPolishPlan.outputTokens("hello there"))
            val buffer = okio.Buffer().also { expected.body!!.writeTo(it) }
            assertEquals(buffer.readUtf8(), echo.bodies.single())
            // The system prompt is today's constant and the envelope has today's five fields in today's order.
            assertEquals(FaithfulCleanup.PROMPT, echo.system(0))
            assertEquals(listOf("target", "before_context", "after_context", "language", "dictionary"), echo.user(0).keys().asSequence().toList())
            assertFalse(echo.bodies.single().contains("style")); assertFalse(echo.bodies.single().contains("custom_prompt"))
        }
    }
    @Test fun `a light revision digest is the digest 0_18 computed`() {
        MockWebServer().use { server ->
            val route = route(server)
            val doc = CleanupDocument({ sequenceOf("um hello", "there") })
            val digest = MessageDigest.getInstance("SHA-256")
            sequenceOf("um hello", "there").forEach { digest.update(it.toByteArray()); digest.update(0.toByte()) }
            digest.update(("faithful-cleanup-v2" + "/s1500" + route.identity() + "en" + listOf("BabbleScribe", "Priya").joinToString("\u0000")).toByteArray())
            val legacy = digest.digest().joinToString("") { "%02x".format(it) }
            assertEquals(legacy, doc.fingerprint(route, "en", listOf("BabbleScribe", "Priya")))
            // Any style but Light changes the digest, and a custom prompt or a whole note request changes it again.
            val other = listOf(PolishStyle(PolishStyles.POLISHED), PolishStyle(PolishStyles.FILLERS), PolishStyle(PolishStyles.CUSTOM, "bullets"), PolishStyle(PolishStyles.CUSTOM, "bullet"))
                .map { doc.fingerprint(route, "en", listOf("BabbleScribe", "Priya"), it) }
            assertEquals(other.size, (other + legacy).toSet().size - 1)
            assertNotEquals(other[2], doc.fingerprint(route, "en", listOf("BabbleScribe", "Priya"), PolishStyle(PolishStyles.CUSTOM, "bullets"), whole = true))
        }
    }
    @Test fun `a light paired request is the 0_18 body and a light answer needs no echo`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(newCaps) { ok("Hello there.") }; server.dispatcher = paired
            val route = CleanupRouting.capture(c)!!
            val result = clean(route)
            assertEquals("cleaned", result.outcome); assertEquals(PolishStyles.LIGHT, result.style)
            assertEquals("""{"target":"hello there","before_context":"","after_context":"","language":"en","dictionary":["BabbleScribe"],"text":"hello there"}""", paired.cleanup.single().toString())
        }
    }

    // Remove fillers only

    @Test fun `a custom note is one request, one usage row and one cached part`() {
        MockWebServer().use { server ->
            val echo = Echo { "- $it" }; server.dispatcher = echo
            style(PolishStyles.CUSTOM, "Make it bullet points"); val route = route(server)
            val store = store(); store.create("take", 16000)
            val raw = words(5000); store.text("take", 0, StudioText(raw))
            val doc = CleanupDocument({ sequenceOf(store.text("take", 0).original) }, store, "take")
            val parts = mutableListOf<Int>()
            val result = clean(route, document = doc) { parts += it }
            assertEquals("cleaned", result.outcome); assertEquals(1, echo.bodies.size); assertEquals(1, sink.rows.size)
            assertEquals(listOf(0), parts); assertEquals(1, store.get("take").cleanupParts); assertEquals(FaithfulCleanup.sections(sequenceOf(raw)).count(), result.totalSections)
            assertNull(result.warning); assertEquals(PolishStyles.CUSTOM, result.style)
            assertEquals(PolishPrompts.custom("Make it bullet points"), echo.system(0))
            assertEquals("", echo.user(0).getString("before_context")); assertEquals(raw, echo.user(0).getString("target"))
            // Preview and export read the one part, exactly like any other cleaned note.
            assertEquals("- $raw", doc.preview()); val out = ByteArrayOutputStream(); store.exportText("take", out); assertEquals("- $raw", out.toString("UTF-8"))
            assertEquals(raw, store.text("take", 0).original)
            store.root.deleteRecursively()
        }
    }
    @Test fun `a custom note goes whole past 6000 code points and splits only when one answer cannot hold it`() {
        MockWebServer().use { server ->
            val echo = Echo(); server.dispatcher = echo
            style(PolishStyles.CUSTOM, "Make it bullet points"); val route = route(server)
            assertEquals("cleaned", clean(route, words(6000)).outcome); assertEquals(1, echo.bodies.size)
            assertNull(clean(route, words(6001)).warning); assertEquals(2, echo.bodies.size)
            val split = words(40_000)
            val sections = FaithfulCleanup.sections(sequenceOf(split)).count()
            val parts = mutableListOf<Int>()
            val result = clean(route, split) { parts += it }
            assertEquals("cleaned", result.outcome); assertEquals(4, echo.bodies.size)
            assertEquals("Long note · your style ran on each part separately", result.warning); assertEquals(2, parts.size); assertEquals(1, parts[0])
            assertEquals(sections, result.totalSections); assertEquals(4, sink.rows.size)
            // Each part says it is one part of a longer note: read-only context is filled.
            assertTrue(echo.user(2).getString("after_context").isNotEmpty()); assertTrue(echo.user(3).getString("before_context").isNotEmpty())
        }
    }
    @Test fun `a paired custom note goes whole up to the smaller of the server limit and 6000 less the prompt`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(newCaps) { ok(it.getString("text"), "custom") }; server.dispatcher = paired
            style(PolishStyles.CUSTOM, "Make it bullet points"); val route = CleanupRouting.capture(c)!!
            assertEquals("cleaned", clean(route, words(4000)).outcome); assertEquals(1, paired.cleanup.size)
            val sent = paired.cleanup.single()
            assertEquals("custom", sent.getString("style")); assertEquals("Make it bullet points", sent.getString("custom_prompt"))
            val split = clean(route, words(4001))
            assertEquals("cleaned", split.outcome); assertTrue(paired.cleanup.size > 2); assertEquals("Long note · your style ran on each part separately", split.warning)
        }
    }
    @Test fun `a long prompt lowers the paired whole note limit`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(newCaps) { ok(it.getString("text"), "custom") }; server.dispatcher = paired
            val prompt = "Make bullets. ".repeat(250).trim() // 3,499 code points, so the limit is 2,501
            style(PolishStyles.CUSTOM, prompt); val route = CleanupRouting.capture(c)!!
            assertEquals("cleaned", clean(route, words(2501)).outcome); assertEquals(1, paired.cleanup.size)
            clean(route, words(2502)); assertTrue(paired.cleanup.size > 2)
        }
    }

    // Style changes during a run

    @Test fun `changing the style or the custom prompt mid run does not abort the run or change its requests`() {
        MockWebServer().use { server ->
            val echo = object : Dispatcher() {
                val inner = Echo(); var first = true
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (first) { first = false; style(PolishStyles.CUSTOM, "A different prompt") }
                    return inner.dispatch(request)
                }
                val bodies get() = inner.bodies
            }
            server.dispatcher = echo
            val route = route(server)
            val raw = words(40_000)
            val result = clean(route, raw)
            assertEquals("cleaned", result.outcome); assertEquals(2, echo.bodies.size)
            assertTrue("every request kept the captured Light prompt", echo.bodies.all { JSONObject(it).getJSONArray("messages").getJSONObject(0).getString("content") == FaithfulCleanup.PROMPT })
            assertEquals(PolishStyles.LIGHT, result.style)
            // The next take reads the new style.
            assertEquals(PolishStyles.CUSTOM, CleanupRouting.capture(c)!!.style.id)
        }
    }
    @Test fun `on an old server Polished runs Light cleanup, sends no style and records light`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(oldCaps) { ok("Hello there.") }; server.dispatcher = paired
            style(PolishStyles.POLISHED); val route = CleanupRouting.capture(c)!!
            val result = clean(route)
            assertEquals("cleaned", result.outcome); assertEquals(PolishStyles.LIGHT, result.style)
            val body = paired.cleanup.single(); assertFalse(body.has("style")); assertFalse(body.has("custom_prompt"))
            assertNull("the note records nothing for Light", StudioText("x", cleanupStyle = result.style?.takeIf { it != PolishStyles.LIGHT }).cleanupStyle)
        }
    }
    @Test fun `on an old server Custom sends no cleanup request and shows its notice`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(oldCaps) { ok("never") }; server.dispatcher = paired
            style(PolishStyles.CUSTOM, secret); val route = CleanupRouting.capture(c)!!
            val result = clean(route, "buy milk")
            assertEquals("raw_fallback", result.outcome); assertEquals("buy milk", result.text); assertNull(result.style)
            assertEquals("Your server cannot follow a custom style yet · original words kept", result.warning)
            assertTrue(paired.cleanup.isEmpty()); assertEquals(1, server.requestCount)
            assertTrue(sink.rows.isEmpty())
        }
    }
    @Test fun `an updated server gets the style fields and its echo is recorded`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(newCaps) { ok("Hello there.", it.optString("style")) }; server.dispatcher = paired
            style(PolishStyles.POLISHED); val route = CleanupRouting.capture(c)!!
            val result = clean(route)
            assertEquals(PolishStyles.POLISHED, result.style)
            val body = paired.cleanup.single(); assertEquals("polished", body.getString("style")); assertFalse(body.has("custom_prompt"))
        }
    }
    @Test fun `an answer without the style echo is recorded as light and held to the strict check`() {
        MockWebServer().use { server ->
            pair(server)
            val paired = Paired(newCaps) { ok("Hello there.") }; server.dispatcher = paired
            style(PolishStyles.POLISHED)
            assertEquals(PolishStyles.LIGHT, clean(CleanupRouting.capture(c)!!).style)
            style(PolishStyles.CUSTOM, "Make it bullet points")
            assertEquals("custom missing its echo is light too", PolishStyles.LIGHT, clean(CleanupRouting.capture(c)!!).style)
            // A custom answer that only the loose check would pass is not accepted once the server did not confirm the style.
            val reshaped = Paired(newCaps) { ok("- one\n- two\n- three, and a much longer line that adds more than the strict check allows") }; server.dispatcher = reshaped
            val strict = clean(CleanupRouting.capture(c)!!, "one two three")
            assertEquals("raw_fallback", strict.outcome)
        }
    }
    @Test fun `every paired custom answer is checked here again, including one the server's strict parser accepts`() {
        MockWebServer().use { server ->
            pair(server)
            style(PolishStyles.CUSTOM, "Make it bullet points")
            // Single quotes: the server's strict JSON parser sees plain text and accepts. org.json is lenient and reads an envelope with an array answer.
            val quoted = Paired(newCaps) { ok("{'target': ['buy milk']}", "custom") }; server.dispatcher = quoted
            val result = clean(CleanupRouting.capture(c)!!, "buy milk")
            assertEquals("raw_fallback", result.outcome); assertEquals("buy milk", result.text); assertTrue(result.editStyleHint)
            assertEquals("Your custom style answered like a chat reply · original words kept", result.warning)
            // A refusal the server let through.
            server.dispatcher = Paired(newCaps) { ok("I'm sorry, but I can't help with that.", "custom") }
            assertEquals("raw_fallback", clean(CleanupRouting.capture(c)!!, "buy milk").outcome)
            // The stored text is the checked text, not the server's: a single quoted string envelope is unwrapped like any other.
            server.dispatcher = Paired(newCaps) { ok("{'text': 'Buy milk.'}", "custom") }
            val unwrapped = clean(CleanupRouting.capture(c)!!, "buy milk")
            assertEquals("cleaned", unwrapped.outcome); assertEquals("Buy milk.", unwrapped.text)
            // A preamble is stripped, and a chat reply that wraps nothing is not.
            server.dispatcher = Paired(newCaps) { ok("Sure!\n- Buy milk", "custom") }
            assertEquals("- Buy milk", clean(CleanupRouting.capture(c)!!, "buy milk").text)
        }
    }
    @Test fun `server 422 kinds map to their notices and the hint to edit the style`() {
        val expected = mapOf(
            "empty" to "Your custom style gave back nothing · original words kept",
            "too_long" to "Your custom style made it much longer · original words kept",
            "assistant" to "Your custom style answered like a chat reply · original words kept",
            "script" to "Your custom style changed the script of your words · original words kept",
            "overflow" to "Your custom style and note were too long for one request · original words kept",
            "prompt" to "Your server did not accept your custom style · original words kept",
        )
        for ((kind, notice) in expected) MockWebServer().use { server ->
            pair(server); server.dispatcher = Paired(newCaps) { rejected(kind) }
            style(PolishStyles.CUSTOM, "Make it bullet points")
            val result = clean(CleanupRouting.capture(c)!!, "buy milk")
            assertEquals(kind, "raw_fallback", result.outcome); assertEquals(kind, notice, result.warning); assertTrue(result.editStyleHint)
            assertEquals(FailureKind.REJECTED, result.failures.single().kind)
        }
        // Other styles keep today's notice, and an unknown kind falls back to a general custom notice.
        MockWebServer().use { server ->
            pair(server); server.dispatcher = Paired(newCaps) { rejected("assistant") }
            style(PolishStyles.POLISHED)
            val result = clean(CleanupRouting.capture(c)!!, "buy milk")
            assertEquals("Polishing changed too much, so your original words were kept", result.warning); assertFalse(result.editStyleHint)
            server.dispatcher = Paired(newCaps) { MockResponse().setResponseCode(422).setBody("""{"error":{"message":{"outcome":"rejected","reason":"x"}}}""") }
            style(PolishStyles.CUSTOM, "Make bullets")
            assertEquals("Your custom style could not be applied · original words kept", clean(CleanupRouting.capture(c)!!, "buy milk").warning)
        }
    }

    // Cloud connections

    @Test fun `a cloud custom rejection is logged as rejected and keeps the original words`() {
        MockWebServer().use { server ->
            val echo = Echo { "I'm sorry, but I can't do that." }; server.dispatcher = echo
            style(PolishStyles.CUSTOM, "Make it bullet points"); val route = route(server)
            val result = clean(route, "buy milk")
            assertEquals("raw_fallback", result.outcome); assertEquals("buy milk", result.text)
            assertEquals("Your custom style answered like a chat reply · original words kept", result.warning)
            assertEquals("rejected", sink.rows.single().status); assertEquals("polish", sink.rows.single().feature)
        }
    }
    @Test fun `the custom output budget grows with the note`() {
        MockWebServer().use { server ->
            val echo = Echo(); server.dispatcher = echo
            style(PolishStyles.CUSTOM, "Make it bullet points"); val route = route(server)
            clean(route, words(6000))
            val max = JSONObject(echo.bodies.single()).let { it.optInt("max_tokens", it.optInt("max_completion_tokens", -1)) }
            assertEquals("capped at 4,096 for models that refuse more", 4096, max)
            echo.bodies.clear(); clean(route, words(5000))
            assertEquals(Math.ceil((2.0 * 5000 + 200) / 2.5).toInt(), JSONObject(echo.bodies.single()).let { it.optInt("max_tokens", it.optInt("max_completion_tokens", -1)) })
        }
    }

    // The prompt stays out of everything

    @Test fun `the custom prompt appears in no usage row, string form, notice or diagnostics file`() {
        MockWebServer().use { server ->
            server.dispatcher = Echo { "I'm sorry, but I can't do that." }
            style(PolishStyles.CUSTOM, secret); val route = route(server)
            val result = clean(route, "buy milk")
            val everything = listOf(sink.rows.toString(), sink.privates.toString(), route.toString(), route.style.toString(), result.toString(), result.warning.orEmpty(),
                result.failures.toString(), StudioText("x", cleanupStyle = "custom").toString(),
                Diagnostics.render(Diagnostics.collect(c, emptyList())))
            everything.forEach { assertFalse(it, it.contains("SECRET-STYLE-TEXT")) }
            assertTrue(Diagnostics.render(Diagnostics.collect(c, emptyList())).contains("Polishing: on · style custom"))
            // The prompt does reach the one place it must: the system message of the request.
            assertTrue(PolishPrompts.forStyle(route.style).contains("SECRET-STYLE-TEXT"))
        }
    }

    @Test fun `sections the server did not confirm are never filed under the requested revision and the run records light`() {
        MockWebServer().use { server ->
            pair(server); style(PolishStyles.POLISHED)
            val route = CleanupRouting.capture(c)!!.copy(report = null)
            val store = store(); store.create("take", 16000); val raw = words(4000); store.text("take", 0, StudioText(raw))
            val doc = CleanupDocument({ sequenceOf(store.text("take", 0).original) }, store, "take")
            val sections = FaithfulCleanup.sections(doc.parts()).count(); assertTrue(sections > 2)
            var n = 0
            server.dispatcher = Paired(newCaps) { ok(it.getString("text"), if (n++ == 0) "polished" else null) }
            val first = clean(route, document = doc)
            val base = doc.fingerprint(route, "en", listOf("BabbleScribe"), PolishStyle(PolishStyles.POLISHED))
            assertEquals("cleaned", first.outcome); assertEquals("a mixed run is light", PolishStyles.LIGHT, first.style)
            assertNotEquals(base, store.get("take").cleanupRevision); assertEquals(first.text, doc.preview())
            assertTrue(store.clean("take", base, 0).isNotEmpty()); assertThrows(Exception::class.java) { store.clean("take", base, 1) }
            // The retry asks again only for the sections that were not confirmed, and now records the requested style.
            val again = Paired(newCaps) { ok(it.getString("text"), "polished") }; server.dispatcher = again
            val retry = clean(route, document = doc)
            assertEquals(sections - 1, again.cleanup.size); assertEquals(PolishStyles.POLISHED, retry.style)
            assertEquals(base, store.get("take").cleanupRevision); assertEquals(retry.text, doc.preview())
            store.root.deleteRecursively()
        }
    }
    @Test fun `a refused prompt or a note that overflows stops sending the prompt for the rest of the run`() {
        for (kind in listOf("prompt", "overflow")) MockWebServer().use { server ->
            pair(server); style(PolishStyles.CUSTOM, "Make it bullet points")
            val paired = Paired(newCaps) { rejected(kind) }; server.dispatcher = paired
            val result = clean(CleanupRouting.capture(c)!!, words(4001))
            assertTrue(FaithfulCleanup.sections(sequenceOf(words(4001))).count() > 2)
            assertEquals(kind, 1, paired.cleanup.size); assertEquals("raw_fallback", result.outcome)
            assertEquals(if (kind == "prompt") "Your server did not accept your custom style · original words kept"
                else "Your custom style and note were too long for one request · original words kept", result.warning)
        }
        // Overflow after a success keeps going: one big section does not condemn the others.
        MockWebServer().use { server ->
            pair(server); style(PolishStyles.CUSTOM, "Make it bullet points"); var n = 0
            val paired = Paired(newCaps) { if (n++ == 0) ok(it.getString("text"), "custom") else rejected("overflow") }; server.dispatcher = paired
            clean(CleanupRouting.capture(c)!!, words(4001)); assertTrue(paired.cleanup.size > 2)
        }
    }
    @Test fun `fillers use the device language as a hint when none is known and never read auto as English`() {
        val saved = java.util.Locale.getDefault()
        try {
            style(PolishStyles.FILLERS); PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
            val route = CleanupRouting.capture(c)!!
            fun run(language: String, text: String) = runBlocking { AndroidDictationCleaner(c).clean(CleanupDocument({ sequenceOf(text) }), route, language, emptyList()) {} }.text
            java.util.Locale.setDefault(java.util.Locale.GERMAN)
            assertEquals("um zehn Uhr", run("auto", "um zehn Uhr")); assertEquals("a b", run("auto", "uh a uhm b"))
            assertEquals("zehn Uhr", run("en", "um zehn Uhr"))
            java.util.Locale.setDefault(java.util.Locale.US)
            assertEquals("zehn Uhr", run("auto", "um zehn Uhr")); assertEquals("um zehn Uhr", run("de", "um zehn Uhr"))
        } finally { java.util.Locale.setDefault(saved) }
    }
}
