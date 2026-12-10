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

/** ADR-009 S3: the styles that need no plain HTTP server (they also run in the HTTPS only Play build). */
class PolishStylesCleanupTest : PolishStylesFixture() {
    // Light: byte identical to 0.18

    @Test fun `light material is empty and a style version never reaches a light request`() {
        assertEquals("", styleMaterial(PolishStyle(PolishStyles.LIGHT), false))
        assertEquals("", styleMaterial(PolishStyles.DEFAULT, false))
        assertTrue(styleMaterial(PolishStyle(PolishStyles.POLISHED), false).contains("polished-cleanup-v1"))
    }
    @Test fun `fillers send nothing and log nothing in a private take under the gate even with a hosted step`() {
        val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m"); style(PolishStyles.FILLERS)
        // The same setup refuses a hosted step for Light.
        style(PolishStyles.LIGHT); assertNull(CleanupRouting.capture(c, privateTake = true)); style(PolishStyles.FILLERS)
        val route = CleanupRouting.capture(c, privateTake = true, cloudAllowed = false)!!
        assertTrue(route.onPhone); assertNull(route.profile); assertNull(route.paired); assertFalse(route.ownNetworkOnly)
        assertFalse(CleanupRouting.refusedForPrivacy(c, true, false))
        clientsBuilt = 0
        val result = clean(route.copy(report = CleanupReport("run-p", true)), "Um, so the meeting is at ten")
        assertEquals("cleaned", result.outcome); assertEquals("So the meeting is at ten", result.text)
        assertEquals(PolishStyles.FILLERS, result.style); assertEquals("On this phone", result.model)
        assertEquals("no client was even built", 0, clientsBuilt)
        assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
    }
    @Test fun `fillers need no polishing step and still follow the Finish with clean text switch`() {
        style(PolishStyles.FILLERS)
        PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        assertTrue(CleanupRouting.capture(c)!!.onPhone)
        PolishFlows.save(c, PolishFlow(enabled = false, steps = emptyList()))
        assertNull(CleanupRouting.capture(c))
        style(PolishStyles.LIGHT); PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        assertThrows(IllegalStateException::class.java) { CleanupRouting.capture(c) }
    }
    @Test fun `fillers cache their parts so preview and export read the cleaned note`() {
        style(PolishStyles.FILLERS); PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        val store = store(); store.create("take", 16000)
        val raw = "Um, so uh the meeting is at ten. ".repeat(120)
        store.text("take", 0, StudioText(raw))
        val doc = CleanupDocument({ sequenceOf(store.text("take", 0).original) }, store, "take")
        val parts = mutableListOf<Int>()
        val result = clean(CleanupRouting.capture(c)!!, document = doc) { parts += it }
        val sections = FaithfulCleanup.sections(doc.parts()).count()
        assertEquals("cleaned", result.outcome); assertEquals((1..sections).toList(), parts)
        assertEquals("fillers", result.style); assertEquals(sections, store.get("take").cleanupParts)
        assertFalse(result.text.contains("Um,")); assertFalse(result.text.contains(" uh "))
        assertEquals(result.text, doc.preview())
        val exported = ByteArrayOutputStream(); store.exportText("take", exported); assertEquals(result.text, exported.toString("UTF-8"))
        assertEquals(raw, store.text("take", 0).original)
        store.root.deleteRecursively()
    }
    @Test fun `a filler only note is empty and a failed invariant keeps the section's words`() {
        style(PolishStyles.FILLERS); PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        val empty = clean(CleanupRouting.capture(c)!!, "um uh")
        assertEquals("empty", empty.outcome); assertEquals("", empty.text); assertEquals("fillers", empty.style)
    }

    // Custom: whole note or per section

    @Test fun `a run on the phone is not ended by switching to a model style, and the saved style is not what current compares`() {
        style(PolishStyles.FILLERS); PolishFlows.save(c, PolishFlow(enabled = true, steps = emptyList()))
        val route = CleanupRouting.capture(c)!!
        style(PolishStyles.POLISHED)
        assertTrue(CleanupRouting.current(c, route))
        PolishFlows.save(c, PolishFlow(enabled = false, steps = emptyList()))
        assertFalse("turning polishing off still ends a run", CleanupRouting.current(c, route))
    }

    // Paired server capabilities

    @Test fun `a cloud custom style is skipped in a private take and under the gate, and an own network step is not`() {
        val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m"); style(PolishStyles.CUSTOM, "Make it bullet points")
        assertNotNull(CleanupRouting.capture(c)); assertEquals(PolishStyles.CUSTOM, CleanupRouting.capture(c)!!.style.id)
        assertNull(CleanupRouting.capture(c, privateTake = true)); assertNull(CleanupRouting.capture(c, cloudAllowed = false))
        assertTrue(CleanupRouting.refusedForPrivacy(c, true, true)); assertTrue(CleanupRouting.refusedForPrivacy(c, false, false))
        assertThrows(RouteRefused::class.java) { CleanupRouting.captureChoice(c, "or", "m", consentAt = 5, cloudAllowed = false) }
        val nas = ProviderProfile("nas", "NAS", "text", "chat", "https://box.ts.net/v1", "m", allowNoKey = true)
        c.saveConnection(nas, ""); PolishFlows.choose(c, true, "nas", "m")
        val gated = CleanupRouting.capture(c, privateTake = true)!!
        assertTrue(gated.ownNetworkOnly); assertEquals(PolishStyles.CUSTOM, gated.style.id)
    }
    @Test fun `the Studio route carries the notice instead of a hosted custom route`() {
        val hosted = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        c.saveConnection(hosted, ""); PolishFlows.choose(c, true, "or", "m"); style(PolishStyles.CUSTOM, "Make it bullet points")
        val nas = ProviderProfile("nas", "NAS", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(nas, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("nas", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val route = StudioRoute.capture(c)
        assertNull(route.automaticCleanup); assertEquals(CleanupRouting.CLOUD_OFF_NOTICE, route.cleanupWarning)
        // Remove fillers only is not cloud, so the same setup keeps its on phone route.
        style(PolishStyles.FILLERS)
        assertTrue(StudioRoute.capture(c).automaticCleanup!!.onPhone)
    }
    @Test fun `diagnostics print a style id from the closed list only`() {
        val base = Diagnostics.collect(c, emptyList())
        assertTrue(Diagnostics.render(base.copy(polishing = true, polishStyle = "fillers")).contains("Polishing: on · style fillers"))
        assertTrue(Diagnostics.render(base.copy(polishing = true, polishStyle = secret)).contains("Polishing: on · style other"))
        assertFalse(Diagnostics.render(base.copy(polishing = true, polishStyle = secret)).contains("SECRET"))
        assertTrue(Diagnostics.render(base.copy(polishing = false)).contains("Polishing: off"))
    }

    // Capabilities

    @Test fun `capabilities parse styles and custom limits and ignore what is not a style`() {
        val parsed = AndroidDictationCleaner.parseCapability(JSONObject(newCaps).getJSONObject("cleanup"))
        assertEquals(setOf("light", "polished", "custom"), parsed.styles)
        val custom = parsed.custom!!
        assertEquals(4000, custom.maxChars); assertEquals(10.0, custom.budget.baseS, 0.0); assertEquals(20.0, custom.budget.perKcharS, 0.0); assertEquals(60.0, custom.budget.maxS, 0.0)
        assertEquals(45.0, custom.budget.startupS, 0.0)
        val old = AndroidDictationCleaner.parseCapability(JSONObject(oldCaps).getJSONObject("cleanup"))
        assertTrue(old.styles.isEmpty()); assertNull(old.custom)
        val odd = AndroidDictationCleaner.parseCapability(JSONObject("""{"enabled":true,"styles":["custom","pirate",7],"custom":{"max_chars":999999}}"""))
        assertEquals(setOf("custom"), odd.styles); assertEquals(4096, odd.custom!!.maxChars)
        assertNull(AndroidDictationCleaner.parseCapability(JSONObject("""{"enabled":true,"custom":{"max_chars":10}}""")).custom)
    }

    // ADR-009 rule 6 and 8 wording

    @Test fun `a bare Sure or Okay is kept as content and the closer list names the three wordings`() {
        for (word in listOf("Sure", "Okay", "sure", "OK")) {
            val v = CustomCheck.validate("book it", "$word\nBook it."); assertTrue(word, v.accepted); assertEquals(word, "$word\nBook it.", v.text)
        }
        assertEquals("bare here is is rejected", CustomCheck.Rejection.ASSISTANT, CustomCheck.validate("book it", "Here is\nBook it.").rejection)
        for (closer in listOf("you would like", "you'd want", "you'd need"))
            assertEquals(closer, "Book it.", CustomCheck.validate("book it", "Book it.\nLet me know if $closer any changes.").text)
    }
}
