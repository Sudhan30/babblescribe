package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The copy of a key kept for older builds goes when no connection owns it: [SpeechFlows.mirrorSpeech] and [Connections.dropUnownedMirrorKey]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MirroredKeyTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val phone = FlowStep(PHONE_TARGET, addedAt = 0, id = "s0")
    private val first = FlowStep("b", addedAt = 1, id = "s1", model = "m")
    private val second = FlowStep("d", addedAt = 1, id = "s2", model = "m")

    @Before fun setup() {
        awaitStartupStamp(c as BabbleFlowApplication)
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().commit()
    }
    @After fun cleanup() { FakeAndroidKeyStore.remove() }

    private fun connect(id: String, key: String, host: String = "$id.example.com") =
        Connections.save(c, Connection(id, "Conn $id", ConnectionKind.OPENAI_COMPATIBLE, "https://$host/v1"), key)
    private fun flow(vararg steps: FlowStep) = SpeechFlows.save(c, SpeechFlow(2, steps.toList()))
    private fun mirror() = SecureKeyStorage.serverApiKey(c)

    @Test fun `putting the phone first removes the copy, so deleting the connection leaves no key`() {
        connect("b", "key-b")
        flow(first)
        assertEquals("key-b", mirror())
        flow(phone, first)
        assertEquals("", mirror())
        assertEquals("the connection keeps its own", "key-b", SecureKeyStorage.profileApiKey(c, "b"))
        Connections.remove(c, Connections.get(c, "b")!!)
        assertEquals("", mirror())
    }
    @Test fun `deleting another connection keeps the copy of the one in use`() {
        connect("b", "key-b"); connect("d", "key-d")
        flow(first, second)
        Connections.remove(c, Connections.get(c, "d")!!)
        assertEquals("key-b", mirror())
    }
    @Test fun `a new address removes the copy even when the next step cannot be written`() {
        connect("b", "key-b"); connect("d", "key-d")
        flow(first, second)
        SecureKeyStorage.saveProfileApiKey(c, "d", "")
        connect("b", "key-new", host = "moved.example.com")
        assertNotEquals("key-b", mirror())
    }
    @Test fun `a copy that no connection owns goes at app start`() {
        connect("b", "key-b")
        SecureKeyStorage.saveServerApiKey(c, "left-over")
        (c as BabbleFlowApplication).onCreate()
        awaitStartupStamp(c as BabbleFlowApplication)
        assertEquals("", mirror())
        assertEquals("key-b", SecureKeyStorage.profileApiKey(c, "b"))
    }
    @Test fun `a copy that is in use, or may still be needed, stays`() {
        connect("b", "key-b")
        flow(first)
        Connections.dropUnownedMirrorKey(c)
        assertEquals("a selected connection", "key-b", mirror())
        c.appPrefs().edit().remove("selected_speech_profile").putBoolean("use_local", false).commit()
        Connections.dropUnownedMirrorKey(c)
        assertEquals("an older build would not use the phone", "key-b", mirror())
        c.appPrefs().edit().putBoolean("use_local", true).remove(RoutingMigration.VERSION_KEY).commit()
        Connections.dropUnownedMirrorKey(c)
        assertEquals("the routing migration has not run", "key-b", mirror())
    }
}
