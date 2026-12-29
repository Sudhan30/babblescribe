package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Copies of a key kept for older builds go when no connection owns them: [SpeechFlows.mirrorSpeech], [Connections] save and remove, and the start. */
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
        Connections.dropUnownedKeyCopies(c)
        assertEquals("a selected connection", "key-b", mirror())
        c.appPrefs().edit().remove("selected_speech_profile").putBoolean("use_local", false).commit()
        Connections.dropUnownedKeyCopies(c)
        assertEquals("an older build would not use the phone", "key-b", mirror())
        c.appPrefs().edit().putBoolean("use_local", true).remove(RoutingMigration.VERSION_KEY).commit()
        Connections.dropUnownedKeyCopies(c)
        assertEquals("the routing migration has not run", "key-b", mirror())
    }

    private fun switchServerOn(url: String) =
        c.appPrefs().edit().remove("selected_speech_profile").putBoolean("use_local", true).putBoolean("server_enabled", true).putString("server_url", url).commit()

    @Test fun `the one copy of an own server's token stays while no paired connection exists`() {
        connect("b", "key-b")
        SecureKeyStorage.saveServerApiKey(c, "server-token")
        switchServerOn("https://home.example.com/v1")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("server-token", mirror())
        SecureKeyStorage.saveServerApiKey(c, "key-b")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("a connection holds it, so it is not the one copy", "", mirror())
        SecureKeyStorage.saveServerApiKey(c, "gone")
        switchServerOn("https://api.groq.com/openai/v1")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("a public provider is nobody's own server", "", mirror())
        Connections.pairServer(c, "GPU", "https://home.example.com", "server-token", false, "m", "auto")
        SecureKeyStorage.saveServerApiKey(c, "replaced-token")
        switchServerOn("https://home.example.com/v1")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("", mirror())
    }
    @Test fun `a selection naming a connection that is gone owns nothing`() {
        connect("b", "key-b")
        SecureKeyStorage.saveServerApiKey(c, "left-over")
        c.appPrefs().edit().putString("selected_speech_profile", "gone").putBoolean("use_local", false).putBoolean("server_enabled", false).commit()
        Connections.dropUnownedKeyCopies(c)
        assertEquals("", mirror())
        SecureKeyStorage.saveServerApiKey(c, "key-b")
        merged("old" to "b")
        c.appPrefs().edit().putString("selected_speech_profile", "old").commit()
        Connections.dropUnownedKeyCopies(c)
        assertEquals("an older profile's id still names its connection", "key-b", mirror())
    }

    private fun merged(vararg profiles: Pair<String, String>) {
        c.appPrefs().edit().putString(RoutingMigration.ALIASES_KEY, org.json.JSONObject(profiles.toMap()).toString()).commit()
    }
    private fun slot(id: String) = SecureKeyStorage.profileApiKey(c, id)
    /** An upgraded install: `b` took in the older profile `old`, which kept its own copy of the key. */
    private fun upgraded() {
        connect("b", "key-b")
        SecureKeyStorage.saveProfileApiKey(c, "old", "key-b")
        SecureKeyStorage.saveGroqApiKey(c, "key-b")
        SecureKeyStorage.saveCleanupApiKey(c, "key-b")
        merged("b" to "b", "old" to "b")
    }
    private fun assertNoCopies() {
        assertEquals("", slot("old")); assertEquals("", SecureKeyStorage.groqApiKey(c)); assertEquals("", SecureKeyStorage.cleanupApiKey(c))
    }

    @Test fun `removing a connection removes the copies an upgrade left`() {
        upgraded()
        Connections.remove(c, Connections.get(c, "b")!!)
        assertNoCopies()
    }
    @Test fun `replacing a key removes the copies of the old one`() {
        upgraded()
        connect("b", "key-new")
        assertNoCopies(); assertEquals("key-new", slot("b"))
    }
    @Test fun `a new address removes the merged copy even with the same key`() {
        upgraded()
        connect("b", "key-b", host = "moved.example.com")
        assertEquals("", slot("old"))
        assertEquals("the connection still uses that key", "key-b", SecureKeyStorage.groqApiKey(c))
    }
    @Test fun `a replaced key that another connection uses keeps the older slots`() {
        upgraded()
        connect("d", "key-b")
        connect("b", "key-new")
        assertEquals("key-b", SecureKeyStorage.groqApiKey(c)); assertEquals("key-b", SecureKeyStorage.cleanupApiKey(c))
        assertEquals("key-b", slot("d"))
    }
    @Test fun `the start removes merged copies that are stale and keeps current ones`() {
        upgraded()
        merged("b" to "b", "old" to "b", "lost" to "gone")
        SecureKeyStorage.saveProfileApiKey(c, "lost", "key-lost")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("key-b", slot("old")); assertEquals("", slot("lost"))
        SecureKeyStorage.saveProfileApiKey(c, "old", "key-before")
        Connections.dropUnownedKeyCopies(c)
        assertEquals("", slot("old")); assertEquals("key-b", slot("b"))
    }
}
