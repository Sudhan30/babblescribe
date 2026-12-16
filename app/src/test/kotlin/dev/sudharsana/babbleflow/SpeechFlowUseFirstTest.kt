package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** `SpeechFlows.useFirst`, the one placement of a simple choice: the chosen way first, every other service switched off, nothing deleted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechFlowUseFirstTest {
    @get:Rule val arm = ArmDeviceRule()
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    private val base = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }

    @Before fun reset() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        SpeechFlows.load(c)
    }

    @After fun restore() { FakeAndroidKeyStore.remove() }

    private fun speech(id: String, noKey: Boolean = true) = ProviderProfile(id, "Connection $id", "speech", "transcription", "https://$id.example.com", "model-$id", allowNoKey = noKey)
    private fun step(target: String, stamp: Long = 1, enabled: Boolean = true, held: Boolean = false, model: String = "model-$target", id: String = "s-$target-$model", language: String = "auto") =
        FlowStep(target, enabled = enabled, addedAt = stamp, held = held, model = model, id = id, language = language)
    private fun phone(model: String = "", enabled: Boolean = true, id: String = "s-phone-$model") = FlowStep(PHONE_TARGET, enabled = enabled, addedAt = 0, model = model, id = id)
    private fun store(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))
    private fun stored() = SpeechFlows.load(c)
    private fun text() = prefs.getString(SpeechFlows.KEY, null)
    private fun installBase() {
        ModelDownloader.modelDir(c, base).apply {
            mkdirs()
            File(this, "a-tokens.txt").writeText("a 0"); File(this, "a-encoder.int8.onnx").writeText("e"); File(this, "a-decoder.int8.onnx").writeText("d")
        }
        prefs.edit().putString("model_name", base.archive).commit()
    }

    // A connection

    @Test fun `the chosen step is first, the phone steps follow in order, and every other step is switched off and kept`() {
        listOf("a", "b", "g").forEach { c.saveConnection(speech(it)) }
        store(step("a", stamp = 11), phone("m1", id = "p1"), step("b", stamp = 12), phone("m2", enabled = false, id = "p2"), step("g", stamp = 13))
        SpeechFlows.useFirst(c, "b", now = 500)
        val steps = stored().steps
        assertEquals(listOf("b", PHONE_TARGET, PHONE_TARGET, "a", "g"), steps.map { it.target })
        assertEquals(listOf("p1", "p2"), steps.filter { it.isPhone }.map { it.id })
        assertEquals("phone steps keep their state", listOf(true, false), steps.filter { it.isPhone }.map { it.enabled })
        assertEquals(500L, steps[0].addedAt); assertTrue(steps[0].active)
        // Nothing deleted: a and g are switched off with their stamp, model and language unchanged.
        val others = steps.filter { it.target in setOf("a", "g") }
        assertEquals(listOf(false, false), others.map { it.enabled })
        assertEquals(listOf(11L, 13L), others.map { it.addedAt })
        assertEquals(listOf("model-a", "model-g"), others.map { it.model })
        assertEquals(5, steps.size)
    }

    @Test fun `a second step of the chosen connection is switched off and kept, and the first stored one is the chosen one`() {
        c.saveConnection(speech("a"))
        store(step("a", model = "m1", id = "first"), step("a", model = "m2", id = "second", stamp = 7, language = "ta"))
        SpeechFlows.useFirst(c, "a", now = 9)
        val steps = stored().steps
        assertEquals(listOf("first", "second"), steps.map { it.id })
        assertTrue(steps[0].active); assertEquals(9L, steps[0].addedAt)
        assertFalse(steps[1].enabled); assertEquals(7L, steps[1].addedAt); assertEquals("ta", steps[1].language); assertEquals("m2", steps[1].model)
    }

    @Test fun `the second step is switched off even when the chosen step was not the first in the list`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("b"), step("a", model = "m1", id = "a1"), step("a", model = "m2", id = "a2"))
        SpeechFlows.useFirst(c, "a", now = 9)
        assertEquals(listOf("a1", "s-b-model-b", "a2"), stored().steps.map { it.id })
        assertEquals(listOf(true, false, false), stored().steps.map { it.enabled })
    }

    @Test fun `a held step stays held when it is switched off`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"), step("b", held = true))
        SpeechFlows.useFirst(c, "a")
        val b = stored().steps.first { it.target == "b" }
        assertTrue(b.held); assertFalse(b.enabled)
    }

    @Test fun `an existing step is moved first, switched on, released and stamped, and keeps its id, model and language`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(phone(), step("b"), step("a", held = true, model = "chosen-model", id = "keep-id", language = "ta", stamp = 3, enabled = false))
        SpeechFlows.useFirst(c, "a", model = "ignored", language = "en", now = 777)
        val first = stored().steps.first()
        assertEquals("keep-id", first.id); assertEquals("chosen-model", first.model); assertEquals("ta", first.language)
        assertTrue(first.enabled); assertFalse(first.held); assertEquals(777L, first.addedAt)
        assertEquals(1, stored().steps.count { it.target == "a" })
    }

    @Test fun `a new step takes the model and the language it is given`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("b"))
        SpeechFlows.useFirst(c, "a", model = "whisper-x", language = "es", now = 42)
        val first = stored().steps.first()
        assertEquals("a", first.target); assertEquals("whisper-x", first.model); assertEquals("es", first.language); assertEquals(42L, first.addedAt)
        assertTrue(first.active)
        assertEquals("the paired mirror follows the first step", "a", prefs.getString("selected_speech_profile", null))
    }

    @Test fun `a new Gemini step sits out private sessions and an existing one keeps its own choice`() {
        val gemini = Connection("gem", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, preset = "Google Gemini")
        Connections.save(c, gemini, "gemini-key"); c.saveConnection(speech("b"))
        store(step("b"))
        SpeechFlows.useFirst(c, "gem", model = GeminiSpeechEngine.DEFAULT_MODEL)
        assertTrue("a new Gemini step", stored().steps.first().skipInPrivate)
        // The user allowed private sessions on that step in Advanced: choosing it again does not undo that.
        SpeechFlows.save(c, stored().let { it.copy(steps = it.steps.map { s -> if (s.target == "gem") s.copy(skipInPrivate = false) else s }) })
        SpeechFlows.useFirst(c, "b"); SpeechFlows.useFirst(c, "gem")
        assertFalse("an existing step keeps its own choice", stored().steps.first().skipInPrivate)
        // A held Gemini step released through the choice sits out again.
        SpeechFlows.save(c, stored().let { it.copy(steps = it.steps.map { s -> if (s.target == "gem") s.copy(held = true, skipInPrivate = false) else s }) })
        SpeechFlows.useFirst(c, "gem")
        assertTrue("a held Gemini step comes back sitting out", stored().steps.first().skipInPrivate)
    }

    @Test fun `a step whose connection is gone is dropped and nothing else is`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"), step("b"))
        val raw = stored()
        prefs.edit().putString(SpeechFlows.KEY, raw.copy(steps = raw.steps + step("gone")).json(2).toString()).commit()
        assertThrows(IllegalArgumentException::class.java) { SpeechFlows.save(c, stored()) } // today's save refuses it
        SpeechFlows.useFirst(c, "b")
        assertEquals(listOf("b", "a"), stored().steps.map { it.target })
    }

    @Test fun `a flow that had the automatic last resort gains a This phone step`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        installBase()
        store(step("a"), step("b"))
        SpeechFlows.useFirst(c, "a")
        assertEquals(listOf("a", PHONE_TARGET, "b"), stored().steps.map { it.target })
        assertTrue(stored().steps[1].active)
        assertEquals(0L, stored().steps[1].addedAt)
    }

    @Test fun `no phone step is added without a ready model, with one step on, or when a phone step is stored`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"), step("b"))
        SpeechFlows.useFirst(c, "a")
        assertEquals("no model ready", listOf("a", "b"), stored().steps.map { it.target })
        installBase()
        store(step("a"), step("b", enabled = false))
        SpeechFlows.useFirst(c, "a")
        assertEquals("only one step was on", listOf("a", "b"), stored().steps.map { it.target })
        store(step("a"), step("b"), phone(enabled = false))
        SpeechFlows.useFirst(c, "a")
        assertEquals("a stored phone step is kept as it is, not duplicated", listOf("a", PHONE_TARGET, "b"), stored().steps.map { it.target })
        assertFalse(stored().steps[1].enabled)
    }

    @Test fun `a chosen step that is not valid throws StepNotReady and the stored text is unchanged`() {
        c.saveConnection(speech("a", noKey = false), "k"); c.saveConnection(speech("b"))
        store(step("b"), step("a"))
        SecureKeyStorage.saveProfileApiKey(c, "a", "") // its key is gone
        val before = text()
        val e = assertThrows(StepNotReady::class.java) { SpeechFlows.useFirst(c, "a") }
        assertEquals("Connection a", e.connectionName)
        assertEquals(before, text())
    }

    @Test fun `a connection that does not exist, cannot transcribe or has no model throws with nothing written`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"))
        val before = text()
        assertThrows(IllegalArgumentException::class.java) { SpeechFlows.useFirst(c, "nobody", model = "m") }
        val polishOnly = Connection("t", "Polisher", ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
        Connections.save(c, polishOnly, "text-key")
        assertThrows(IllegalArgumentException::class.java) { SpeechFlows.useFirst(c, "t", model = "m") }
        assertThrows(IllegalArgumentException::class.java) { SpeechFlows.useFirst(c, "b") } // no step yet and no model
        assertEquals(before, text())
    }

    @Test fun `a refused commit throws and a later read gives the old flow`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"), step("b"))
        val before = text()
        assertThrows(IllegalStateException::class.java) { SpeechFlows.useFirst(FlakyPrefsContext(c) { it == Prefs.FILE }, "b") }
        assertEquals(before, text())
        assertEquals(listOf("a", "b"), stored().steps.map { it.target })
    }

    @Test fun `a mirror that fails does not fail the call, and the next save writes it again`() {
        c.saveConnection(speech("a", noKey = false), "k"); c.saveConnection(speech("b"))
        store(step("b"), step("a"))
        // The key store refuses writes: the legacy mirror cannot be written, the flow itself can.
        SpeechFlows.useFirst(FlakyPrefsContext(c) { it == "babbleflow_secure" }, "a")
        assertEquals("a", stored().steps.first().target)
        assertNotNull(text())
        SpeechFlows.save(c, stored())
        assertEquals("a", prefs.getString("selected_speech_profile", null))
    }

    @Test fun `cloud_allowed, on_empty, phone_only, the model and the other flows do not change`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        store(step("a"), step("b"))
        SpeechFlows.save(c, stored().copy(onEmpty = OnEmpty.TRY_NEXT))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        prefs.edit().putBoolean("phone_only", true).putString("model_name", "keep-me").commit()
        val polish = prefs.getString(PolishFlows.KEY, null); val speaker = prefs.getString(SpeakerFlows.KEY, null); val connections = prefs.getString(Connections.KEY, null)
        SpeechFlows.useFirst(c, "b")
        assertFalse(stored().cloudAllowed); assertEquals(OnEmpty.TRY_NEXT, stored().onEmpty)
        assertTrue(prefs.getBoolean("phone_only", false)); assertEquals("keep-me", prefs.getString("model_name", null))
        assertEquals(polish, prefs.getString(PolishFlows.KEY, null)); assertEquals(speaker, prefs.getString(SpeakerFlows.KEY, null))
        assertEquals(connections, prefs.getString(Connections.KEY, null))
        assertNull(prefs.getString("speech_choice", null))
    }

    // The phone

    @Test fun `the phone steps go first, the first is switched on and released, and every service step is switched off with its data`() {
        listOf("a", "b").forEach { c.saveConnection(speech(it)) }
        store(step("a", stamp = 21), phone("m1", enabled = false, id = "p1"), step("b", stamp = 22, held = true), phone("m2", id = "p2"))
        SpeechFlows.useFirst(c, PHONE_TARGET)
        val steps = stored().steps
        assertEquals(listOf("p1", "p2", "s-a-model-a", "s-b-model-b"), steps.map { it.id })
        assertEquals(listOf(PHONE_TARGET, PHONE_TARGET, "a", "b"), steps.map { it.target })
        assertTrue(steps[0].active); assertEquals("m1", steps[0].model)
        assertEquals("the second phone step is as it was", phone("m2", id = "p2"), steps[1])
        assertEquals(listOf(false, false), steps.drop(2).map { it.enabled })
        assertEquals(listOf(21L, 22L), steps.drop(2).map { it.addedAt })
        assertEquals(listOf("model-a", "model-b"), steps.drop(2).map { it.model })
        assertTrue("a held step stays held", steps[3].held)
    }

    @Test fun `with no phone step stored one is added first, and a gone connection is dropped`() {
        c.saveConnection(speech("a"))
        store(step("a"))
        val raw = stored()
        prefs.edit().putString(SpeechFlows.KEY, raw.copy(steps = raw.steps + step("gone")).json(2).toString()).commit()
        SpeechFlows.useFirst(c, PHONE_TARGET)
        assertEquals(listOf(PHONE_TARGET, "a"), stored().steps.map { it.target })
        assertTrue(stored().steps[0].active); assertFalse(stored().steps[1].enabled)
        assertEquals("the phone mirror", true, prefs.getBoolean("use_local", false))
    }

    // Who is named

    @Test fun `switchedOffBy names exactly the connections whose step useFirst then switches from on to off`() {
        listOf("a", "b", "g", "off").forEach { c.saveConnection(speech(it)) }
        store(step("a"), step("b", held = true), step("g"), step("g", model = "other", id = "g2"), step("off", enabled = false), phone())
        val raw = stored()
        prefs.edit().putString(SpeechFlows.KEY, raw.copy(steps = raw.steps + step("gone")).json(2).toString()).commit()
        for (target in listOf("a", "b", "g", "off", PHONE_TARGET)) {
            val before = stored()
            val named = SpeechFlows.switchedOffBy(c, target)
            SpeechFlows.useFirst(c, target)
            val flipped = before.steps.filter { it.enabled && !it.isPhone && it.target != "gone" && it.target != target }
                .filter { s -> stored().steps.none { n -> n.id == s.id && n.enabled } }.map { "Connection " + it.target }.distinct()
            assertEquals(target, flipped, named)
            assertFalse(target, named.contains("Connection $target")); assertFalse(named.any { it.contains("gone") })
            prefs.edit().putString(SpeechFlows.KEY, before.json(2).toString()).commit()
        }
    }

    @Test fun `switchedOffBy never names the target, a switched off step or a removed connection, and reads only`() {
        listOf("a", "b").forEach { c.saveConnection(speech(it)) }
        store(step("a"), step("b", enabled = false))
        val before = text()
        assertEquals(emptyList<String>(), SpeechFlows.switchedOffBy(c, "a"))
        assertEquals(listOf("Connection a"), SpeechFlows.switchedOffBy(c, "b"))
        assertEquals(listOf("Connection a"), SpeechFlows.switchedOffBy(c, PHONE_TARGET))
        assertEquals(before, text())
    }
}
