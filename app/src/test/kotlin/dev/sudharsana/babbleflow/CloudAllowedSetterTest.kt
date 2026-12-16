package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `SpeechFlows.setCloudAllowed` is the one writer of `cloud_allowed`: it validates no step and `save` can never undo it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudAllowedSetterTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    private val flaky get() = FlakyPrefsContext(c) { it == Prefs.FILE }

    @Before fun reset() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        SpeechFlows.load(c) // the migration has run: later tests read and write a real flow
    }

    @After fun restore() { FakeAndroidKeyStore.remove() }

    private fun speech(id: String, noKey: Boolean = true) = ProviderProfile(id, "Connection $id", "speech", "transcription", "https://$id.example.com", "model-$id", allowNoKey = noKey)
    private fun step(target: String) = FlowStep(target, addedAt = 1, model = "model-$target")
    private fun stored() = prefs.getString(SpeechFlows.KEY, null)

    @Test fun `it turns on and off in both directions and nothing else about the flow changes`() {
        c.saveConnection(speech("a")); c.saveConnection(speech("b"))
        SpeechFlows.save(c, SpeechFlow(2, listOf(step("a"), step("b"), FlowStep(PHONE_TARGET, addedAt = 0))))
        val before = stored()!!
        assertTrue(before.contains("\"cloud_allowed\":true"))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse(SpeechFlows.load(c).cloudAllowed)
        // Byte for byte: the text differs only in the one field.
        assertEquals(before.replace("\"cloud_allowed\":true", "\"cloud_allowed\":false"), stored())
        assertTrue(SpeechFlows.setCloudAllowed(c, true))
        assertEquals(before, stored())
    }

    @Test fun `it turns on while the first cloud step has no key`() {
        c.saveConnection(speech("a", noKey = false), "k")
        SpeechFlows.save(c, SpeechFlow(2, listOf(step("a"), FlowStep(PHONE_TARGET, addedAt = 0))))
        SecureKeyStorage.saveProfileApiKey(c, "a", "") // the key is gone
        assertThrows { SpeechFlows.save(c, SpeechFlows.load(c)) } // today's validation does refuse this flow
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse(SpeechFlows.load(c).cloudAllowed)
        assertTrue("and back, with the same step still unusable", SpeechFlows.setCloudAllowed(c, true))
        assertTrue(SpeechFlows.load(c).cloudAllowed)
    }

    @Test fun `it works for a held step and for a step whose connection was removed`() {
        c.saveConnection(speech("a"))
        SpeechFlows.save(c, SpeechFlow(2, listOf(step("a"), FlowStep(PHONE_TARGET, addedAt = 0))))
        SpeechFlows.hold(c, "a")
        // A step for a connection that no longer exists: save would refuse the whole flow.
        val raw = SpeechFlows.load(c)
        prefs.edit().putString(SpeechFlows.KEY, raw.copy(steps = raw.steps + step("gone").copy(id = "s-gone")).json(2).toString()).commit()
        assertThrows { SpeechFlows.save(c, SpeechFlows.load(c)) }
        val before = stored()!!
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertEquals(before.replace("\"cloud_allowed\":true", "\"cloud_allowed\":false"), stored())
        assertTrue(SpeechFlows.setCloudAllowed(c, true))
        assertEquals(before, stored())
    }

    @Test fun `with legacy keys and no flow it migrates first and keeps what the migration builds`() {
        prefs.edit().clear().commit()
        val legacy = ProviderProfile("legacy1", "Legacy", "speech", "transcription", "https://legacy.example.com/v1", "m", allowNoKey = true)
        prefs.edit().putString("provider_profiles", org.json.JSONArray().put(legacy.json()).toString())
            .putBoolean("use_local", false).putString("selected_speech_profile", "legacy1").commit()
        assertFalse(prefs.contains(SpeechFlows.KEY))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val flow = SpeechFlows.load(c)
        assertFalse(flow.cloudAllowed)
        assertEquals("the migrated step is there, not a default phone flow", listOf("legacy1"), flow.steps.map { it.target })
        assertEquals(2, prefs.getInt("routing_version", 0))
    }

    @Test fun `when the migration fails it changes nothing and answers false`() {
        prefs.edit().clear().putString("use_local", "not a boolean").commit() // a pref of the wrong type: the planner cannot read it
        assertFalse(SpeechFlows.setCloudAllowed(c, false))
        // The setter wrote no flow, and the migration left every new key and the version unset.
        for (key in listOf(SpeechFlows.KEY, "routing_version", "connections", "polish_flow")) assertFalse(key, prefs.contains(key))
    }

    @Test fun `a stored value that cannot be read is left exactly as it is`() {
        for (bad in listOf("{not json", "{\"version\":3,\"steps\":[],\"cloud_allowed\":true}", "[1,2]", "{\"version\":1,\"steps\":[{\"target\":\"phone\",\"added_at\":0}],\"cloud_allowed\":true}")) {
            prefs.edit().putString(SpeechFlows.KEY, bad).commit()
            assertFalse(bad, SpeechFlows.setCloudAllowed(c, false))
            assertEquals(bad, stored())
        }
    }

    @Test fun `a refused commit answers false and a later read gives the old value`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0))))
        val before = stored()
        assertFalse(SpeechFlows.setCloudAllowed(flaky, false))
        assertEquals(before, stored())
        assertTrue(SpeechFlows.load(c).cloudAllowed)
        assertTrue(SpeechFlows.load(flaky).cloudAllowed)
        // The same refusal while the switch is on and the user turns it off again.
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val off = stored()
        assertFalse(SpeechFlows.setCloudAllowed(flaky, true))
        assertEquals(off, stored())
        assertFalse(SpeechFlows.load(c).cloudAllowed)
    }

    @Test fun `a flow copied before the switch and saved after it leaves the switch as the setter put it`() {
        c.saveConnection(speech("a"))
        SpeechFlows.save(c, SpeechFlow(2, listOf(step("a"), FlowStep(PHONE_TARGET, addedAt = 0))))
        val copiedWhileOn = SpeechFlows.load(c)
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        SpeechFlows.save(c, copiedWhileOn.copy(onEmpty = OnEmpty.TRY_NEXT)) // a screen that remembered the flow
        assertFalse("the old copy cannot turn the switch back", SpeechFlows.load(c).cloudAllowed)
        assertEquals(OnEmpty.TRY_NEXT, SpeechFlows.load(c).onEmpty)
        val copiedWhileOff = SpeechFlows.load(c)
        assertTrue(SpeechFlows.setCloudAllowed(c, true))
        SpeechFlows.save(c, copiedWhileOff.copy(onEmpty = OnEmpty.STOP))
        assertTrue("and the old copy cannot turn it off", SpeechFlows.load(c).cloudAllowed)
    }

    @Test fun `save takes the stored value even when the caller says otherwise`() {
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)), cloudAllowed = false))
        assertTrue("the stored value (on) is carried over, whatever the caller says", SpeechFlows.load(c).cloudAllowed)
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)), cloudAllowed = true))
        assertFalse(SpeechFlows.load(c).cloudAllowed)
    }

    @Test fun `with the flow removed after a migration that worked it stores the default flow with the asked value`() {
        SpeechFlows.load(c)
        prefs.edit().remove(SpeechFlows.KEY).commit() // routing_version stays set: the migration is done and will not build a flow again
        assertEquals(2, prefs.getInt("routing_version", 0))
        assertFalse(prefs.contains(SpeechFlows.KEY))
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertFalse("the asked value is stored, not the default", SpeechFlows.load(c).cloudAllowed)
        assertEquals("the stored steps are the one This phone step", listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
        assertTrue(stored()!!.contains("\"cloud_allowed\":false"))
        // And the other direction, from a missing flow again.
        prefs.edit().remove(SpeechFlows.KEY).commit()
        assertTrue(SpeechFlows.setCloudAllowed(c, true))
        assertTrue(SpeechFlows.load(c).cloudAllowed)
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `it never touches phone_only, the steps or the legacy mirror`() {
        c.saveConnection(speech("a"))
        SpeechFlows.save(c, SpeechFlow(2, listOf(step("a"))))
        val others = prefs.all.filterKeys { it != SpeechFlows.KEY }.toMap()
        assertTrue(SpeechFlows.setCloudAllowed(c, false))
        assertEquals(others, prefs.all.filterKeys { it != SpeechFlows.KEY }.toMap())
        assertNull(prefs.all["phone_only"])
    }

    private fun assertThrows(block: () -> Unit) {
        try { block() } catch (e: Exception) { return }
        throw AssertionError("expected an exception")
    }
}
