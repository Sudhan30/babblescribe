package dev.sudharsana.babbleflow

import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPolishProtocolTest {
    private val request = LocalPolishHost.Request(7, "gemma-4-e2b-it-litertlm-1", "system", "user text", 1264, 30_000)

    @Test fun `a request and a result survive the bundle`() {
        assertEquals(request, LocalPolishProtocol.request(LocalPolishProtocol.request(request)))
        val ok = LocalPolishHost.Result(7, LocalPolishHost.Kind.OK, LocalPolishReply("hello", 12, 345, 20, 33.5), LocalPolishBackend.GPU)
        val back = LocalPolishProtocol.result(LocalPolishProtocol.result(ok))!!
        assertEquals(ok, back)
        val failed = LocalPolishHost.Result(8, LocalPolishHost.Kind.TIMEOUT)
        assertEquals(failed, LocalPolishProtocol.result(LocalPolishProtocol.result(failed)))
        val noSpeed = ok.copy(reply = LocalPolishReply("x", 1, 2, null, null))
        assertNull(LocalPolishProtocol.result(LocalPolishProtocol.result(noSpeed))!!.reply!!.tokensPerSecond)
    }

    @Test fun `the reuse request flag and the reused answer flag round trip`() {
        val on = request.copy(reuse = true)
        assertEquals(on, LocalPolishProtocol.request(LocalPolishProtocol.request(on)))
        assertEquals(false, LocalPolishProtocol.request(LocalPolishProtocol.request(request))!!.reuse)
        val reused = LocalPolishHost.Result(7, LocalPolishHost.Kind.OK, LocalPolishReply("hello", 12, 345, 20, 33.5, reused = true), LocalPolishBackend.GPU)
        assertEquals(true, LocalPolishProtocol.result(LocalPolishProtocol.result(reused))!!.reply!!.reused)
        assertEquals(false, LocalPolishProtocol.result(LocalPolishProtocol.result(reused.copy(reply = reused.reply!!.copy(reused = false))))!!.reply!!.reused)
    }

    @Test fun `the engine start and warm flag round trip and carry no text`() {
        val ok = LocalPolishHost.Result(7, LocalPolishHost.Kind.OK, LocalPolishReply("hello", 12, 345, 20, 33.5), LocalPolishBackend.GPU, engineStartMs = 2_345, warm = false)
        assertEquals(ok, LocalPolishProtocol.result(LocalPolishProtocol.result(ok)))
        val warm = ok.copy(engineStartMs = 0, warm = true)
        assertEquals(warm, LocalPolishProtocol.result(LocalPolishProtocol.result(warm)))
        // A result with no reply (a timeout, a refusal) still carries the two fields and holds no text key at all.
        val bare = LocalPolishHost.Result(8, LocalPolishHost.Kind.TIMEOUT, engineStartMs = 99, warm = true)
        val bundle = LocalPolishProtocol.result(bare)
        assertEquals(bare, LocalPolishProtocol.result(bundle))
        assertFalse(bundle.containsKey("text"))
        // The two new keys hold a number and a flag, never a string (the backend is null here, so only the kind is text).
        assertEquals(99L, bundle.getLong("engineStart")); assertTrue(bundle.getBoolean("warm"))
        assertEquals(setOf("kind"), bundle.keySet().filter { bundle.get(it) is String }.toSet())
        // A bundle from an older build (no new keys) reads as cold with no start time.
        val old = Bundle(bundle).apply { remove("engineStart"); remove("warm") }
        assertEquals(bare.copy(engineStartMs = 0, warm = false), LocalPolishProtocol.result(old))
        // The host's own string form never prints the reply either.
        assertFalse(ok.toString().contains("hello"))
    }

    @Test fun `a malformed or out of range request is refused by the service`() {
        assertNull(LocalPolishProtocol.request(Bundle()))
        val good = LocalPolishProtocol.request(request)
        assertNotNull(LocalPolishProtocol.request(Bundle(good)))
        // Out of range numbers still parse: the host refuses them with a REFUSED answer (one place decides the bounds).
        assertNotNull(LocalPolishProtocol.request(Bundle(good).apply { putInt("maxTokens", 0) }))
        assertNotNull(LocalPolishProtocol.request(Bundle(good).apply { putLong("deadline", 99_999_999) }))
        assertNull(LocalPolishProtocol.request(Bundle(good).apply { putString("user", "x".repeat(20_001)) }))
        assertNull(LocalPolishProtocol.request(Bundle(good).apply { remove("system") }))
        assertNull(LocalPolishProtocol.result(Bundle().apply { putInt("id", 1); putString("kind", "NOT_A_KIND") }))
    }

    @Test fun `the client answers an out of bounds request at once without binding, and a bind that never connects is unbound`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val client = LocalPolishClient(app, bindMs = 300)
        val shadow = org.robolectric.Shadows.shadowOf(app)
        // A wall clock on purpose: the time gate guards against a refusal that hangs on the (huge) deadline, which thread CPU time cannot see.
        // 10 s is far above the work of a refusal. A refusal that binds (and so could wait out the 300 ms bind) is caught by the boundServiceConnections assertion below, not by this gate.
        val t0 = System.nanoTime()
        val refused = kotlinx.coroutines.runBlocking { client.polish("m", "s", "u", 100, 999_999_999L) }
        assertEquals(LocalPolishHost.Kind.REFUSED, refused.kind); assertTrue((System.nanoTime() - t0) / 1_000_000 < 10_000)
        assertEquals(LocalPolishHost.Kind.REFUSED, kotlinx.coroutines.runBlocking { client.polish("m", "s", "u", 0, 20_000) }.kind)
        assertTrue("no bind for a refused request", shadow.boundServiceConnections.isEmpty())
        // A service that never answers the bind: the wait times out and the connection is unbound, not left bound.
        shadow.setBindServiceCallsOnServiceConnectedDirectly(false)
        val died = kotlinx.coroutines.runBlocking { client.polish("m", "s", "u", 100, 20_000) }
        assertEquals(LocalPolishHost.Kind.PROCESS_DIED, died.kind)
        assertTrue("nothing stays bound after the timeout", shadow.boundServiceConnections.isEmpty())
        assertTrue(shadow.unboundServiceConnections.isNotEmpty())
    }

    @Test fun `sections on the phone are 600 characters and the server size is unchanged`() {
        val text = ("word ".repeat(400)).trim()
        val phone = FaithfulCleanup.sections(sequenceOf(text), LocalPolishPlan.SECTION_CHARS).toList()
        assertTrue(phone.size >= 4); assertTrue(phone.all { it.target.length <= LocalPolishPlan.SECTION_CHARS })
        val server = FaithfulCleanup.sections(sequenceOf(text)).toList()
        assertEquals(2, server.size); assertEquals(1500, FaithfulCleanup.SECTION_CHARS)
        // Context travels with each section, as before.
        assertTrue(phone[1].before.isNotEmpty()); assertTrue(phone[0].after.isNotEmpty())
    }

    @Test fun `the service is declared in its own process and is not exported`() {
        val manifest = java.io.File(listOf(java.io.File("src/main/AndroidManifest.xml"), java.io.File("app/src/main/AndroidManifest.xml")).first { it.isFile }.path).readText()
        val tag = Regex("<service android:name=\"\\.LocalPolishService\"[^>]*/>").find(manifest)!!.value
        assertTrue(tag.contains("android:process=\":polish\"")); assertTrue(tag.contains("android:exported=\"false\""))
        assertFalse(tag.contains("intent-filter"))
    }
}
