package dev.sudharsana.babbleflow

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Security audit fixes for the Gemini speech step: flow writes after an address edit, private takes, the port and the private address trap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeminiAuditFixesTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val p get() = c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private val google = Connection("gem1", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, allowNoKey = true)
    private val phone = FlowStep(PHONE_TARGET, addedAt = 0)
    private fun gemStep(id: String = "s-gem", model: String = "gemini-2.5-flash") = FlowStep("gem1", addedAt = 1, id = id, model = model)
    private fun seed(vararg steps: FlowStep) = p.edit().putString(SpeechFlows.KEY, SpeechFlow(2, steps.toList()).json(2).toString()).commit()

    @Before fun reset() { p.edit().clear().putBoolean("provider_profiles_migrated", true).commit(); Connections.save(c, google, "") }
    @After fun off() { GeminiSpeechEngine.loopbackForTests = false }

    // M1
    @Test fun `moving a Gemini connection off Google removes its speech steps in the same commit and later flow writes still work`() {
        seed(phone, gemStep())
        Connections.save(c, google.copy(baseUrl = "https://proxy.example.com/v1beta"), "")
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        SpeechFlows.save(c, SpeechFlows.load(c)) // used to throw "is not a speech connection"
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `a flow with only the moved Gemini step falls back to the phone`() {
        seed(gemStep())
        Connections.save(c, google.copy(baseUrl = "https://proxy.example.com/v1beta"), "")
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `an edit that keeps the Google address keeps the step`() {
        seed(phone, gemStep())
        Connections.save(c, google.copy(name = "Gemini again"), "")
        assertEquals(listOf(PHONE_TARGET, "gem1"), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `saving a flow drops steps whose connection can no longer do speech instead of throwing`() {
        Connections.save(c, google.copy(baseUrl = "https://proxy.example.com/v1beta"), "")
        assertFalse(Connections.get(c, "gem1")!!.supports(Task.SPEECH))
        SpeechFlows.save(c, SpeechFlow(2, listOf(phone, gemStep())))
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        SpeechFlows.save(c, SpeechFlow(2, listOf(gemStep()))) // nothing runnable left: the phone
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `a step whose connection is gone still fails loudly`() {
        assertThrows(IllegalArgumentException::class.java) { SpeechFlows.save(c, SpeechFlow(2, listOf(phone, FlowStep("gone", addedAt = 1, id = "s-gone", model = "m")))) }
    }

    // M2
    @Test fun `a new Gemini step skips private takes and other kinds keep the default`() {
        val gemini = SpeechFlows.freshStep(google, "gem1", "m", "auto", 5)
        assertTrue(gemini.skipInPrivate)
        val openAi = Connection("o1", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1")
        assertFalse(SpeechFlows.freshStep(openAi, "o1", "m", "auto", 5).skipInPrivate)
        assertFalse(SpeechFlows.freshStep(null, "x", "m", "auto", 5).skipInPrivate)
        assertFalse(SpeechFlows.freshStep(Connection("d1", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL), "d1", "m", "auto", 5).skipInPrivate)
    }

    @Test fun `a Gemini step with the private take flag is skipped for a private take and the flag can be switched off`() {
        val engine = GeminiSpeechEngine(ServerConfig(GeminiSpeechEngine.DEFAULT_URL, "m", "auto", false, true), "k")
        val step = RouteStep(SpeechFlows.freshStep(google, "gem1", "m", "auto", 5), "Google Gemini", "m", engine)
        val privateRoute = StudioRoute(false, "m", "p", steps = listOf(step), privateTake = true)
        assertEquals("private_take", StepFilters.skip(step, privateRoute, emptySet(), false))
        val flow = SpeechFlow(2, listOf(step.step)).withSkipInPrivate(0, false)
        assertFalse(flow.steps.single().skipInPrivate)
        assertNull(StepFilters.skip(RouteStep(flow.steps.single(), "Google Gemini", "m", engine), privateRoute, emptySet(), false))
    }

    // L1
    @Test fun `the Gemini address must use port 443`() {
        for (base in listOf("https://generativelanguage.googleapis.com:8443/v1beta", "https://generativelanguage.googleapis.com:444")) {
            assertFalse(base, GeminiSpeechEngine.hostAllowed(base))
            assertThrows(base, IllegalArgumentException::class.java) { GeminiSpeechEngine.endpoint(base, "gemini-2.5-flash") }
        }
        assertTrue(GeminiSpeechEngine.hostAllowed("https://generativelanguage.googleapis.com:443/v1beta"))
        assertTrue(GeminiSpeechEngine.endpoint("https://generativelanguage.googleapis.com:443/v1beta", "gemini-2.5-flash").startsWith("https://generativelanguage.googleapis.com/"))
    }

    // L4
    @Test fun `Gemini is a fixed provider so a private address never makes it private`() {
        assertTrue(ConnectionKind.GEMINI.fixedProvider)
        val proxy = Connection("g2", "Proxy", ConnectionKind.GEMINI, "http://192.168.1.5:8080/v1beta", allowHttp = true, allowNoKey = true)
        assertFalse(proxy.isPrivate())
        assertFalse(proxy.asProfile(Task.POLISH, "m").isPrivateStep())
        assertFalse(google.asProfile(Task.SPEECH, "m").isPrivateStep())
        assertTrue(SpeechSample.isCloud(proxy))
    }

    @Test fun `the plain http private branch exists only behind the test seam`() {
        assertFalse(GeminiSpeechEngine.hostAllowed("http://127.0.0.1:8080/v1beta", allowHttp = true))
        assertFalse(Connection("g3", "Local", ConnectionKind.GEMINI, "http://127.0.0.1:8080/v1beta", allowHttp = true, allowNoKey = true).supports(Task.SPEECH))
        GeminiSpeechEngine.loopbackForTests = true
        assertTrue(GeminiSpeechEngine.hostAllowed("http://127.0.0.1:8080/v1beta", allowHttp = true))
        assertFalse(GeminiSpeechEngine.hostAllowed("http://127.0.0.1:8080/v1beta", allowHttp = false))
        assertFalse(GeminiSpeechEngine.hostAllowed("http://example.com/v1beta", allowHttp = true))
    }
}
