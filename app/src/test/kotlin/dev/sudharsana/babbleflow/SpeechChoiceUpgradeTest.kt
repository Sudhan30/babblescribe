package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Upgrade from 0.33.3 (design, "Stored data", "Upgrade from 0.33.3"). Flows as that version stored them are loaded from fixtures beside
 * `prefs/v0_14_mix.xml`. A read must leave the stored text byte for byte as it was, `SpeechFlows.resolve` must give the same steps before and after,
 * and each fixture must get the card the design names. No fixture holds `speech_choice` that the function would read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechChoiceUpgradeTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = c.appPrefs()
    @get:Rule val arm = ArmDeviceRule()
    private val oldNative = SpeechFlows.nativeAvailable

    @Before fun setUp() { SpeechFlows.nativeAvailable = { true }; ModelFixtures.clear(c) }
    @After fun tearDown() { SpeechFlows.nativeAvailable = oldNative; PhoneOnly.set(c, false); ModelFixtures.clear(c) }

    /** Loads a captured prefs file: `<string>`, `<boolean>`, `<int>` and `<long>` entries. */
    private fun load(name: String) {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(javaClass.classLoader!!.getResourceAsStream("prefs/$name.xml")!!)
        val edit = prefs.edit().clear()
        val nodes = doc.documentElement.childNodes
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? org.w3c.dom.Element ?: continue
            val key = e.getAttribute("name")
            when (e.tagName) {
                "string" -> edit.putString(key, e.textContent)
                "boolean" -> edit.putBoolean(key, e.getAttribute("value").toBoolean())
                "int" -> edit.putInt(key, e.getAttribute("value").toInt())
                "long" -> edit.putLong(key, e.getAttribute("value").toLong())
                else -> error("unexpected ${e.tagName}")
            }
        }
        assertTrue(edit.commit())
        // The fixture names a model when the phone had one: its files are on the phone.
        if (prefs.getString("model_name", "").orEmpty().isNotBlank()) ModelFixtures.install(c, prefs.getString("model_name", "")!!)
    }

    private fun stored(p: SharedPreferences) = p.all.toMap()
    private fun steps() = runCatching { SpeechFlows.resolve(c, SpeechFlows.effective(c)).map { it.step.id } }.getOrDefault(emptyList())
    private fun home() = homeState(c, prefs, WeeklyScorecard.calculate(emptyList()), StudioState(), "", emptyList(), microphone = true)

    private fun check(fixture: String, card: SpeechCard?, firstClass: StepClass, status: SpeechStatus = SpeechStatus.READY, more: Int = 0, then: (SpeechChoiceOutput) -> Unit = {}) {
        load(fixture)
        val before = stored(prefs)
        val stepsBefore = steps()
        val out = SpeechFlows.choice(c)
        // The pages that read the function are drawn too: the board, the Speech page's row and Home.
        settingsSummary(c, prefs); speechChoiceTitle(c, out); home()
        assertEquals("$fixture: a read writes nothing, byte for byte", before, stored(prefs))
        assertEquals("$fixture: resolve gives the same steps", stepsBefore, steps())
        assertEquals("$fixture: card", card, out.card)
        assertEquals("$fixture: first class", firstClass, out.firstClass)
        assertEquals("$fixture: status", status, out.status)
        assertEquals("$fixture: more", more, out.more)
        then(out)
    }

    @Test fun `the phone only, with a model, is On my phone`() = check("v0_33_3_phone_only", SpeechCard.PHONE, StepClass.PHONE)

    @Test fun `the phone first and a service later is the mixed state`() = check("v0_33_3_phone_then_cloud", null, StepClass.PHONE, more = 1)

    @Test fun `a service first, then the phone, is My cloud key with the phone as backup`() =
        check("v0_33_3_cloud_then_phone", SpeechCard.CLOUD, StepClass.CLOUD, more = 1) { assertTrue(it.phoneBackup); assertEquals("Groq", it.firstName) }

    @Test fun `a service only is My cloud key`() = check("v0_33_3_cloud_only", SpeechCard.CLOUD, StepClass.CLOUD) { assertEquals("Groq", it.firstName) }

    @Test fun `the paired server then the phone is My GPU server with the phone as backup`() =
        check("v0_33_3_server_then_phone", SpeechCard.SERVER, StepClass.PAIRED_SERVER, more = 1) { assertTrue(it.phoneBackup) }

    @Test fun `a connection on a custom public address first is My cloud key with the connection's name`() =
        check("v0_33_3_custom_address_first", SpeechCard.CLOUD, StepClass.CLOUD) { assertEquals("My proxy", it.firstName) }

    @Test fun `an own network server first is the mixed state`() = check("v0_33_3_own_network_first", null, StepClass.OWN_NETWORK, more = 1)

    @Test fun `two services is the mixed state`() = check("v0_33_3_two_services", null, StepClass.CLOUD, more = 1)

    @Test fun `Phone and my server only on marks the card for what really runs`() =
        check("v0_33_3_phone_and_server_only", SpeechCard.PHONE, StepClass.PHONE) { assertTrue(it.cloudOff) }

    @Test fun `a held step is skipped and named`() =
        check("v0_33_3_held_step", SpeechCard.PHONE, StepClass.PHONE) { assertTrue(it.heldStep); assertEquals(listOf("Groq"), it.heldNames) }

    @Test fun `On this phone only on marks On my phone and leaves the stored flow as it is`() =
        check("v0_33_3_on_this_phone_only", SpeechCard.PHONE, StepClass.PHONE) { assertTrue(it.lockedByPhoneOnly) }

    @Test fun `an upgraded install no longer reads Not chosen yet`() {
        load("v0_33_3_cloud_then_phone") // no speech_choice stored
        assertTrue(!prefs.contains(FirstRun.KEY))
        assertEquals("My cloud key", speechChoiceTitle(c, SpeechFlows.choice(c)))
    }
}
