package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** A polishing step picked for one re-run (Transcribe again, Retry polishing) is sent, and stops only when its connection, key or a privacy switch changes. */
class ChosenPolishStepHttpTest : PolishStylesFixture() {
    private val server = MockWebServer()
    private val echo = Echo { "Hello there." }
    @Before fun start() {
        FakeAndroidKeyStore.install()
        server.dispatcher = echo
        val speech = ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(speech, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w"))))
        assertTrue(SpeechFlows.setCloudAllowed(c, true))
        for (id in listOf("one", "two", "other")) c.saveConnection(connection(id), "key-$id")
        flow(true)
    }
    @After fun stop() { PhoneOnly.set(c, false); server.shutdown(); FakeAndroidKeyStore.remove() }

    private fun connection(id: String, path: String = "/v1") = profile(server).copy(id = id, name = "Text $id", baseUrl = server.url(path).toString(), allowNoKey = false)
    private fun flow(enabled: Boolean) = PolishFlows.save(c, PolishFlow(1, enabled, listOf("one", "two").map { FlowStep(it, addedAt = 1, model = "fixture-model", id = "step-$it") }))
    private fun choose(target: String, cloudAllowed: Boolean = true) = CleanupRouting.captureChoice(c, target, "fixture-model", 5L, cloudAllowed)
    private fun assertPolished(route: DictationCleanupRoute) {
        val result = clean(route)
        assertEquals(result.warning, "cleaned", result.outcome); assertEquals("Hello there.", result.text)
    }
    private fun assertStopped(route: DictationCleanupRoute, sent: Int = 0) {
        val result = clean(route)
        assertEquals("raw_fallback", result.outcome); assertEquals(PolishNotices.SETTINGS_CHANGED, result.warning)
        assertEquals("hello there", result.text); assertEquals(sent, echo.bodies.size)
    }

    @Test fun `the first step of the flow polishes`() = assertPolished(choose("one"))
    @Test fun `a later step of the flow polishes`() = assertPolished(choose("two"))
    @Test fun `a connection outside the flow polishes`() = assertPolished(choose("other"))
    @Test fun `a chosen step polishes with the flow switched off`() { flow(false); assertPolished(choose("two")) }
    @Test fun `Remove fillers only runs with the flow switched off`() {
        flow(false); style(PolishStyles.FILLERS)
        assertEquals("cleaned", clean(choose("one"), "um hello there").outcome)
    }
    @Test fun `the paired server polishes when chosen`() {
        server.dispatcher = Paired(oldCaps) { ok("Hello there.") }
        pair(server); flow(true)
        assertPolished(choose(PAIRED_SERVER_ID))
    }
    @Test fun `a changed key sends nothing`() {
        val route = choose("two"); c.saveConnection(connection("two"), "another-key")
        assertStopped(route)
    }
    @Test fun `a changed address sends nothing`() {
        val route = choose("two"); c.saveConnection(connection("two", "/v2"), "key-two")
        assertStopped(route)
    }
    @Test fun `On this phone only switched on after the choice sends nothing`() {
        val route = choose("two"); PhoneOnly.set(c, true)
        assertStopped(route)
    }
    @Test fun `the cloud switch going off mid run stops a step that was not held to the own network`() {
        server.dispatcher = Echo { SpeechFlows.setCloudAllowed(c, false); "Hello there." }
        val result = clean(choose("two"))
        assertEquals("raw_fallback", result.outcome); assertEquals(PolishNotices.SETTINGS_CHANGED, result.warning)
    }
    @Test fun `a step chosen with the cloud switch off is held to the own network and runs`() {
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val route = choose("two", cloudAllowed = false)
        assertTrue(route.ownNetworkOnly)
        assertPolished(route)
    }
    @Test fun `a chosen cloud step is current until the cloud switch goes off`() {
        c.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        val route = choose("or")
        assertTrue(CleanupRouting.current(c, route))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse(CleanupRouting.current(c, route))
    }
}
