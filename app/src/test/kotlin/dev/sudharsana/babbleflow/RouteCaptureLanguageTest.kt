package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Route capture for one language of the pair (design language-toggle sections 2 to 4). The fixture models are empty files in the model folder:
 * nothing loads, so the tests read the steps and engines the capture builds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RouteCaptureLanguageTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val support by lazy { BilingualTestState(c) }
    private val cloudA = ProviderProfile("cloud-a", "Cloud A", "speech", "transcription", "https://api.example-a.com/v1", "whisper-1", allowNoKey = true)
    private val cloudB = ProviderProfile("cloud-b", "Cloud B", "speech", "transcription", "https://api.example-b.com/v1", "whisper-1", allowNoKey = true)

    @Before fun setUp() = support.setUp()
    @After fun tearDown() = support.tearDown()

    private fun activeModel(archive: String) = c.appPrefs().edit().putString("model_name", archive).commit()
    private fun flow(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))
    private fun phone(model: String = "", id: String = "p") = FlowStep(PHONE_TARGET, addedAt = 0, id = id, model = model)
    private fun cloud(profile: ProviderProfile, id: String = "c-${profile.id}") = FlowStep(c.saveConnection(profile).id, addedAt = 5, id = id, model = "whisper-1")
    private fun phoneModels(route: StudioRoute) = route.steps.map { (it.engine as? PhoneEngine)?.model }

    @Test fun `capture with no language is today's capture, field by field`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_06B); activeModel(ModelFixtures.PARAKEET_06B)
        c.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "ta")).commit()
        val plain = StudioRoute.capture(c)
        val named = StudioRoute.capture(c, language = null)
        assertEquals(setOf("en", "ta"), plain.languages)
        assertNull(plain.pairLanguage)
        assertEquals(listOf("This phone"), plain.steps.map { it.name })
        assertEquals(listOf(ModelFixtures.PARAKEET_06B), phoneModels(plain))
        assertEquals(plain.fingerprint, named.fingerprint)
        assertEquals(plain.languages, named.languages); assertNull(named.pairLanguage)
        assertEquals(plain.steps.map { it.model }, named.steps.map { it.model })
        assertTrue(plain.cloudAllowed); assertEquals(OnEmpty.STOP, plain.onEmpty); assertFalse(plain.privateTake)
    }

    @Test fun `capture with a language holds just that language and records it`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_06B); activeModel(ModelFixtures.PARAKEET_06B)
        c.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "ta")).commit()
        val route = StudioRoute.capture(c, language = "en")
        assertEquals(setOf("en"), route.languages); assertEquals("en", route.pairLanguage)
        assertEquals("en", route.requestedLanguage())
    }

    @Test fun `a missing model gives the refusing step, not a throw`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel(ModelFixtures.PARAKEET_110M)
        val route = StudioRoute.capture(c, language = "ta")
        val step = route.steps.single()
        assertTrue(step.engine is NoLanguageModelEngine)
        assertEquals("This phone", step.name); assertEquals("", step.model)
        assertEquals(EngineNetwork.NONE, step.engine.caps.network)
        assertEquals("ta", route.pairLanguage)
        val outcome = kotlinx.coroutines.runBlocking { step.engine.transcribe(SpeechRequest(ByteArray(0), setOf("ta"), emptyList()), StepDeadline.SINGLE_STEP) }
        assertEquals(FailureKind.NO_LANGUAGE_MODEL, (outcome as SpeechOutcome.Failed).kind)
        assertEquals(Delivery.NOT_SENT, outcome.delivery)
    }

    @Test fun `cloud then phone captured for a language whose model exists keeps the phone step`() {
        ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.PARAKEET_110M)
        flow(cloud(cloudA), phone())
        val route = StudioRoute.capture(c, language = "ta")
        assertEquals(listOf("Cloud A", "This phone"), route.steps.map { it.name })
        assertEquals(listOf(null, ModelFixtures.INDIC_TA), phoneModels(route))
    }

    @Test fun `the last resort is added for a language whose model exists`() {
        ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.PARAKEET_110M)
        flow(cloud(cloudA), cloud(cloudB))
        val route = StudioRoute.capture(c, language = "ta")
        assertEquals(listOf("Cloud A", "Cloud B", "This phone"), route.steps.map { it.name })
        assertEquals(ModelFixtures.INDIC_TA, (route.steps.last().engine as PhoneEngine).model)
    }

    @Test fun `no last resort is added for a language with English only installed`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel(ModelFixtures.PARAKEET_110M)
        flow(cloud(cloudA), cloud(cloudB))
        val route = StudioRoute.capture(c, language = "ta")
        // Mutation check: a last resort that ignores the language adds a phone step here, and this fails.
        assertEquals(listOf("Cloud A", "Cloud B"), route.steps.map { it.name })
        assertTrue(route.steps.none { it.engine is PhoneEngine || it.engine is NoLanguageModelEngine })
    }

    @Test fun `a phone step with no model of its own never picks the English model for Tamil`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel(ModelFixtures.PARAKEET_110M)
        flow(phone())
        // Mutation check: a routeStep that ignores the language builds a PhoneEngine for the English model here, and this fails.
        val engine = StudioRoute.capture(c, language = "ta").steps.single().engine
        assertTrue(engine is NoLanguageModelEngine)
        assertFalse(engine is PhoneEngine)
    }

    @Test fun `Phone only, English start, Tamil capture with IndicConformer installed picks IndicConformer`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.PARAKEET_110M)
        flow(cloud(cloudA), phone())
        PhoneOnly.set(c, true)
        val tamil = StudioRoute.capture(c, language = "ta")
        assertEquals(listOf(ModelFixtures.INDIC_TA), phoneModels(tamil))
        assertTrue(tamil.steps.none { it.engine.caps.network != EngineNetwork.NONE })
        val english = StudioRoute.capture(c, language = "en")
        assertEquals(listOf(ModelFixtures.PARAKEET_110M), phoneModels(english))
    }

    @Test fun `Phone only with only English installed gives the refusing step for Tamil, never the English model`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel("")
        flow(phone())
        PhoneOnly.set(c, true)
        // Mutation check: a Phone only fallback that writes the installed English model into the step makes this a PhoneEngine, and this fails.
        val engine = StudioRoute.capture(c, language = "ta").steps.single().engine
        assertTrue(engine is NoLanguageModelEngine)
    }

    @Test fun `Phone only fallback with no language still writes the fallback model, as it always did`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel("")
        flow(phone())
        PhoneOnly.set(c, true)
        assertEquals(listOf(ModelFixtures.PARAKEET_110M), phoneModels(StudioRoute.capture(c)))
    }

    @Test fun `a step with its own model that does not list the language is skipped only for a route with a pair language`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.INDIC_TA)
        flow(phone(ModelFixtures.PARAKEET_110M))
        val route = StudioRoute.capture(c, language = "ta")
        val step = route.steps.single()
        assertEquals(ModelFixtures.PARAKEET_110M, (step.engine as PhoneEngine).model)
        assertEquals("model_language", StepFilters.skip(step, route, route.languages, false))
        assertNull(StepFilters.skip(step, route.copy(pairLanguage = null), route.languages, false))
        // For its own language the same step runs.
        val english = StudioRoute.capture(c, language = "en")
        assertNull(StepFilters.skip(english.steps.single(), english, english.languages, false))
    }

    @Test fun `the four rules for a phone step with a language`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.PARAKEET_110M)
        // 1. Own model installed and listing the language: it runs it.
        flow(phone(ModelFixtures.INDIC_TA))
        StudioRoute.capture(c, language = "ta").let { r -> assertNull(StepFilters.skip(r.steps.single(), r, r.languages, false)) }
        // 2. Own model installed, not listing the language: skipped with model_language.
        flow(phone(ModelFixtures.PARAKEET_110M))
        StudioRoute.capture(c, language = "ta").let { r -> assertEquals("model_language", StepFilters.skip(r.steps.single(), r, r.languages, false)) }
        // 3. Own model not installed: today's setup skip, recorded as a setup row, and the step is left out.
        flow(cloud(cloudA), phone(ModelFixtures.WHISPER_BASE, id = "p2"))
        val run = FlowRun()
        val steps = SpeechFlows.resolve(c, SpeechFlows.load(c), run, "ta")
        assertEquals(listOf("Cloud A"), steps.map { it.name })
        assertEquals(SpeechStepRow.SETUP_PHONE, run.trace().single().failure)
        // 4. No model of its own: the pick rule, and the refusing step when nothing fits.
        flow(phone())
        assertEquals(listOf(ModelFixtures.INDIC_TA), phoneModels(StudioRoute.capture(c, language = "ta")))
        ModelFixtures.clear(c); ModelFixtures.install(c, ModelFixtures.PARAKEET_110M)
        assertTrue(StudioRoute.capture(c, language = "ta").steps.single().engine is NoLanguageModelEngine)
    }

    @Test fun `a chosen route in Transcribe again ignores the language, an unchosen one uses it`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); ModelFixtures.install(c, ModelFixtures.INDIC_TA); activeModel(ModelFixtures.PARAKEET_110M)
        flow(phone())
        val chosen = StudioRoute.capture(c, RouteOverride(SpeechChoice(PHONE_TARGET, ModelFixtures.PARAKEET_110M, null), PolishChoice.Off), language = "ta")
        assertNull(chosen.pairLanguage)
        assertEquals(listOf(ModelFixtures.PARAKEET_110M), phoneModels(chosen))
        val unchosen = StudioRoute.capture(c, RouteOverride(null, PolishChoice.Off), language = "ta")
        assertEquals("ta", unchosen.pairLanguage)
        assertEquals(listOf(ModelFixtures.INDIC_TA), phoneModels(unchosen))
        assertEquals(setOf("ta"), unchosen.languages)
    }

    @Test fun `firstRunnable for a language applies the model rule`() {
        ModelFixtures.install(c, ModelFixtures.PARAKEET_110M); activeModel(ModelFixtures.PARAKEET_110M)
        flow(phone())
        assertNotNull(SpeechFlows.firstRunnable(c, "en"))
        assertNull(SpeechFlows.firstRunnable(c, "ta"))
        ModelFixtures.install(c, ModelFixtures.INDIC_TA)
        assertNotNull(SpeechFlows.firstRunnable(c, "ta"))
        flow(phone(ModelFixtures.PARAKEET_110M))
        assertNull(SpeechFlows.firstRunnable(c, "ta"))
    }
}
