package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The function against what a take does. Every row of the design's table is built in a real app (a stored flow, connections, a phone model, the two
 * privacy switches), then [SpeechFlows.choice] is set beside [SpeechFlows.resolve] on [SpeechFlows.effective] and [StepFilters.skip], which are what
 * a take runs. The steps of E that can run must be the steps a take would use, in the same order; and no step can run exactly when the take has none.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechChoiceAgreementTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    private val oldNative = SpeechFlows.nativeAvailable
    private val oldAbis = NativeEngine.deviceAbis

    @Before fun setUp() {
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        ModelFixtures.clear(c)
        RoutingMigration.ensure(c)
    }

    @After fun tearDown() {
        SpeechFlows.nativeAvailable = oldNative
        NativeEngine.deviceAbis = oldAbis
        PhoneOnly.set(c, false)
        ModelFixtures.clear(c)
    }

    private fun connection(kind: Kind, runs: Boolean) = when (kind) {
        Kind.C -> Connection("svc-c", "Service", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.com/v1", allowNoKey = runs)
        Kind.A -> Connection("svc-a", "A", ConnectionKind.OPENAI_COMPATIBLE, "https://a.example.com/v1", allowNoKey = runs)
        Kind.B -> Connection("svc-b", "B", ConnectionKind.OPENAI_COMPATIBLE, "https://b.example.com/v1", allowNoKey = runs)
        Kind.S -> Connection(PAIRED_SERVER_ID, "Server", ConnectionKind.PAIRED, "https://server.example.com", allowNoKey = runs)
        Kind.O -> Connection("svc-o", "Own", ConnectionKind.OPENAI_COMPATIBLE, "https://192.168.1.20:8000/v1", allowNoKey = runs)
        else -> error("no connection for $kind")
    }

    /** Builds the row in the app: the same state the user's phone would hold. */
    private fun build(row: ChoiceRow) {
        NativeEngine.deviceAbis = { if (row.phoneSupported) listOf("arm64-v8a", "armeabi-v7a") else listOf("x86_64") }
        SpeechFlows.nativeAvailable = { NativeEngine.abiSupported() }
        when (row.phoneModel) {
            PhoneModel.NONE -> Unit
            PhoneModel.MISSING -> prefs.edit().putString("model_name", ModelFixtures.WHISPER_BASE).commit()
            PhoneModel.INSTALLED -> { ModelFixtures.install(c, ModelFixtures.WHISPER_BASE); prefs.edit().putString("model_name", ModelFixtures.WHISPER_BASE).commit() }
        }
        val connections = row.stored.filter { it.kind != Kind.P && it.kind != Kind.M }.associate { it.kind to connection(it.kind, it.runs) }
        val steps = row.stored.mapIndexed { i, spec ->
            val target = when (spec.kind) {
                Kind.P -> PHONE_TARGET
                Kind.M -> "c-gone"
                else -> connections.getValue(spec.kind).id
            }
            FlowStep(target, enabled = !spec.off, skipInPrivate = spec.skipInPrivate, addedAt = if (spec.kind == Kind.P) 0 else 1, held = spec.held, id = "s$i", model = if (spec.kind == Kind.P) "" else "m$i")
        }
        val flow = SpeechFlow(2, steps, cloudAllowed = row.cloudAllowed)
        prefs.edit().putString(Connections.KEY, Connection.encode(connections.values.toList())).putString(SpeechFlows.KEY, row.raw ?: flow.json(2).toString()).apply {
            row.savedChoice?.let { putString(FirstRun.KEY, it) }
        }.commit()
        PhoneOnly.set(c, row.phoneOnly)
    }

    /** What a take does with the flow now: the steps [SpeechFlows.resolve] gives for [SpeechFlows.effective] that [StepFilters] lets through. */
    private fun take(privateTake: Boolean, languages: Set<String> = TranscriptionLanguages.saved(prefs)): Pair<List<RouteStep>, Boolean> {
        val resolved = runCatching { SpeechFlows.resolve(c, SpeechFlows.effective(c)) }
        // The take's route carries the stored switch, as the recorder does.
        val route = StudioRoute(false, "", "", cloudAllowed = SpeechFlows.load(c).cloudAllowed, privateTake = privateTake)
        val passing = resolved.getOrDefault(emptyList()).filter { StepFilters.skip(it, route, languages, PhoneOnly.isOn()) == null }
        return passing to resolved.isFailure
    }

    private fun assertRowAgrees(number: String) {
        val row = SpeechChoiceRows.all.single { it.number == number }
        build(row)
        val out = SpeechFlows.choice(c)
        ChoiceAsserts.assertMatches(row, out, real = true)
        val (passing, threw) = take(privateTake = false)
        val canRun = out.effective.filter { it.facts.canRun }.map { it.step.id }
        assertEquals("row $number: the steps that can run are the steps a take uses, in order", passing.map { it.step.id }, canRun)
        assertEquals("row $number: nothing can run exactly when a take has no step", threw || passing.isEmpty(), canRun.isEmpty())
        assertEquals("row $number: runs is the step the take starts on", passing.firstOrNull()?.step?.id, out.runs?.id)
        assertEquals("row $number: runs is null exactly when no step can run", canRun.isEmpty(), out.runs == null)

        // A private session passes over a step that sits out private sessions, exactly as the take's filter does.
        val priv = SpeechFlows.choice(c, privateSession = true)
        val (passingPrivate, _) = take(privateTake = true)
        assertEquals("row $number: runs for a private session", passingPrivate.firstOrNull()?.step?.id, priv.runs?.id)
        row.expect.privateRuns?.let { (id, _, cls) ->
            assertEquals("row $number: private runs", id, priv.runs?.id)
            assertEquals("row $number: private runsClass", cls, priv.runsClass)
            assertEquals("row $number: only the run differs for a private session", out.copy(runs = priv.runs, runsName = priv.runsName, runsClass = priv.runsClass), priv)
        }
    }

    @Test fun `every row of the table agrees with a take`() {
        // One test per row would repeat the app setup; the message of a failure names the row.
        val failures = SpeechChoiceRows.all.mapNotNull { row ->
            setUp()
            try { assertRowAgrees(row.number); null } catch (e: AssertionError) { "${e.message}" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun `a read writes nothing`() {
        val row = SpeechChoiceRows.all.single { it.number == "9b" }
        build(row)
        val before = prefs.all.toMap()
        SpeechFlows.choice(c); SpeechFlows.choice(c, "en", privateSession = true)
        assertEquals(before, prefs.all.toMap())
        assertFalse("the saved choice is never written by a read", prefs.contains(FirstRun.KEY))
    }

    @Test fun `the reader never asks nativeAvailable, which waits for the library on the calling thread`() {
        for (number in listOf("2", "4", "9b", "13a", "15b", "19c", "27a")) {
            setUp()
            build(SpeechChoiceRows.all.single { it.number == number })
            SpeechFlows.nativeAvailable = { throw AssertionError("row $number: the reader called nativeAvailable") }
            SpeechFlows.choice(c); SpeechFlows.choice(c, "en"); SpeechFlows.choice(c, null, privateSession = true)
        }
    }

    @Test fun `the reader ignores speech_choice, its pending twin and the legacy mirror`() {
        val row = SpeechChoiceRows.all.single { it.number == "4" }
        build(row)
        // A mirror that agrees with the flow: a service first, so this phone is not in use.
        prefs.edit().putBoolean("use_local", false).putString("selected_speech_profile", "svc-c").commit()
        val plain = SpeechFlows.choice(c)
        // Contradict the flow with every key the function must never read.
        prefs.edit().putString(FirstRun.KEY, "server").putString(FirstRun.PENDING_KEY, "phone").putBoolean("use_local", true)
            .putString("selected_speech_profile", "nothing").putBoolean("server_enabled", false).putString("server_url", "https://elsewhere.example.com").commit()
        assertEquals(plain, SpeechFlows.choice(c))
        prefs.edit().remove(FirstRun.KEY).remove(FirstRun.PENDING_KEY).remove("use_local").remove("selected_speech_profile").commit()
        assertEquals(plain, SpeechFlows.choice(c))
    }

    /** A phone model on the phone and a flow of [steps] as stored, on an arm phone. */
    private fun phoneAndFlow(vararg steps: FlowStep, model: String = ModelFixtures.WHISPER_BASE, connections: List<Connection> = emptyList()) {
        NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
        SpeechFlows.nativeAvailable = { NativeEngine.abiSupported() }
        ModelFixtures.install(c, model); prefs.edit().putString("model_name", model).commit()
        prefs.edit().putString(Connections.KEY, Connection.encode(connections)).putString(SpeechFlows.KEY, SpeechFlow(2, steps.toList()).json(2).toString()).commit()
    }

    @Test fun `a step's own language list is read as a take reads it when no pair language is captured`() {
        val service = connection(Kind.C, true)
        phoneAndFlow(
            FlowStep(PHONE_TARGET, addedAt = 0, languages = setOf("ta"), id = "p"),
            FlowStep(service.id, addedAt = 1, id = "c", model = "m"),
            connections = listOf(service),
        )
        for ((saved, expected) in listOf(emptySet<String>() to "c", setOf("en") to "c", setOf("ta") to "p", setOf("en", "ta") to "p")) {
            prefs.edit().putStringSet(TranscriptionLanguages.PREF_KEY, saved).commit()
            val out = SpeechFlows.choice(c)
            assertEquals("saved $saved: a take uses", expected, take(privateTake = false).first.first().step.id)
            assertEquals("saved $saved: runs", expected, out.runs?.id)
            assertEquals("saved $saved: the steps of E are not changed by a language list", listOf("p", "c"), out.effective.map { it.step.id })
        }
    }

    @Test fun `with a captured pair language the step's list is read against that language alone`() {
        phoneAndFlow(FlowStep(PHONE_TARGET, addedAt = 0, languages = setOf("ta"), id = "p"))
        prefs.edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en")).commit()
        assertEquals("p", SpeechFlows.choice(c, "ta").runs?.id)
        assertEquals(null, SpeechFlows.choice(c, "en").runs)
    }

    @Test fun `a phone step with no model of its own names the model to download for the language, never the installed one that does not serve it`() {
        phoneAndFlow(FlowStep(PHONE_TARGET, addedAt = 0, id = "p"), model = ModelFixtures.PARAKEET_110M)
        val english = SpeechFlows.choice(c, "en")
        assertEquals(SpeechStatus.READY, english.status)
        assertEquals(ModelFixtures.model(ModelFixtures.PARAKEET_110M).name, english.firstName)
        val tamil = SpeechFlows.choice(c, "ta")
        assertEquals(SpeechStatus.NEEDS_MODEL, tamil.status)
        assertEquals(ModelFixtures.model(ModelFixtures.INDIC_TA).name, tamil.firstName)
    }
}
