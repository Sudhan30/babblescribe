package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** On this phone only reaches Deepgram's two network paths: the transcription call (shared speech client) and the model list (gated discovery client). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeepgramPhoneOnlyTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val key = "deepgram-secret-key-123"
    private val answer = """{"metadata":{"duration":1.0},"results":{"channels":[{"alternatives":[{"transcript":"hi"}]}]}}"""

    @Before fun bind() { PhoneOnly.install(c); c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }
    @After fun off() { PhoneOnly.reset(); bindPhoneOnlyOff() }

    private fun engine(server: MockWebServer) = DeepgramSpeechEngine(ServerConfig(server.url("/v1").toString(), "nova-3", "auto", true, true), key)
    private val request = SpeechRequest(ByteArray(3200) { if (it % 2 == 0) 0 else 8 }, emptySet(), emptyList())

    @Test fun `a transcription call sends nothing while on and works when off`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(answer)); server.start()
            PhoneOnly.set(c, true)
            val refused = runBlocking { engine(server).transcribe(request, StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertTrue(refused.addressRefused); assertEquals(PhoneOnly.REFUSED, refused.note); assertEquals(0, server.requestCount)
            PhoneOnly.set(c, false)
            assertEquals("hi", (runBlocking { engine(server).transcribe(request, StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text).text)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `the model list is refused while on and works when off`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"stt":[{"canonical_name":"nova-3","batch":true}]}""")); server.start()
            val profile = ProviderProfile("d", "Deepgram", "speech", "deepgram", server.url("/v1").toString(), "nova-3", allowHttp = true)
            PhoneOnly.set(c, true)
            assertThrows(Exception::class.java) { runBlocking { discoverModels(profile, key) } }
            assertEquals(0, server.requestCount)
            PhoneOnly.set(c, false)
            assertEquals(listOf("nova-3"), runBlocking { discoverModels(profile, key) }.map { it.id }); assertEquals(1, server.requestCount)
        }
    }

    @Test fun `engine creation for a Deepgram step is refused while on`() {
        val connection = Connection("dg", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, preset = "Deepgram")
        PhoneOnly.set(c, true)
        assertThrows(PhoneOnlyRefused::class.java) { SpeechFlows.routeStep(c, FlowStep("dg", addedAt = 1, model = "nova-3"), listOf(connection)) }
    }
}
