package dev.sudharsana.babbleflow

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Proxy

/** A text client must come from [TextCall], so no caller can quietly build one with looser rules (ADR-006 section 4). */
class TextCallAdoptionTest {
    private fun source(name: String) = File("src/main/kotlin/dev/sudharsana/babbleflow/$name").readText()

    @Test fun `text callers build no client of their own`() {
        for (name in listOf("AutomaticCleanup.kt", "TranscriptRewrite.kt", "CommandProcessor.kt", "LabelsClient.kt"))
            assertFalse("$name builds its own OkHttpClient", source(name).contains("OkHttpClient.Builder()"))
    }

    @Test fun `the paired rewrite is sent through TextCall`() {
        val text = source("VoiceServerClient.kt")
        val rewrite = text.substring(text.indexOf("suspend fun rewrite("), text.indexOf("suspend fun downloadSpeech("))
        assertTrue(rewrite.contains("TextCall.send(")); assertFalse(rewrite.contains("client.newCall"))
    }

    // One shared base per rule set (reliability-11): every rule must survive newBuilder().

    @Test fun `clients of different timeouts share one pool and one dispatcher and keep every rule`() {
        val a = TextCall.client(10); val b = TextCall.client(20)
        assertSame(a.connectionPool, b.connectionPool)
        assertSame(a.dispatcher, b.dispatcher)
        assertSame("the dispatcher PhoneOnly cancels", PhoneOnly.dispatcher, a.dispatcher)
        for (client in listOf(a, b)) {
            assertFalse(client.followRedirects); assertFalse(client.followSslRedirects)
            assertTrue("the On this phone only gate runs before a connection", client.interceptors.contains(PhoneOnly.interceptor))
            assertTrue("and again once one is open", client.networkInterceptors.contains(PhoneOnly.interceptor))
            assertEquals("the gate, the private HTTP rule and the one send rule", 3, client.networkInterceptors.size)
            assertNull("the system proxy choice is untouched", client.proxy)
            assertSame(Dns.SYSTEM, client.dns)
        }
        assertEquals(a.interceptors, b.interceptors); assertEquals(a.networkInterceptors, b.networkInterceptors)
    }

    @Test fun `a reset gives both bases fresh pools and leaves every rule and the dispatcher alone`() {
        val oldPlain = TextCall.client(10); val oldOwn = TextCall.client(10, ownNetworkOnly = true)
        TextCall.resetForTest()
        val plain = TextCall.client(10); val own = TextCall.client(10, ownNetworkOnly = true)
        assertNotSame(oldPlain.connectionPool, plain.connectionPool); assertNotSame(oldOwn.connectionPool, own.connectionPool)
        assertNotSame("the two pools stay apart", plain.connectionPool, own.connectionPool)
        assertSame(TextCall.client(20).connectionPool, plain.connectionPool)
        assertSame(PhoneOnly.dispatcher, plain.dispatcher); assertSame(PhoneOnly.dispatcher, own.dispatcher)
        assertEquals(oldPlain.networkInterceptors.size, plain.networkInterceptors.size); assertEquals(oldOwn.networkInterceptors.size, own.networkInterceptors.size)
    }

    @Test fun `each call gets its own timeout and one call never changes another`() {
        val a = TextCall.client(10); val b = TextCall.client(20); val c = TextCall.client(10)
        assertEquals(10_000, a.callTimeoutMillis); assertEquals(20_000, b.callTimeoutMillis); assertEquals(10_000, c.callTimeoutMillis)
        assertEquals("the own network variant keeps its own", 30_000, TextCall.client(30, ownNetworkOnly = true).callTimeoutMillis)
        assertEquals("a derived client leaves the base alone", 10_000, TextCall.client(10).callTimeoutMillis)
        // Connect, read and write timeouts are OkHttp's defaults, as before.
        val plain = OkHttpClient.Builder().build()
        for (client in listOf(a, b, TextCall.client(30, ownNetworkOnly = true))) {
            assertEquals(plain.connectTimeoutMillis, client.connectTimeoutMillis)
            assertEquals(plain.readTimeoutMillis, client.readTimeoutMillis); assertEquals(plain.writeTimeoutMillis, client.writeTimeoutMillis)
        }
    }

    @Test fun `the own network clients share a pool but never the private pool`() {
        val a = TextCall.client(10, ownNetworkOnly = true); val b = TextCall.client(20, ownNetworkOnly = true)
        assertSame(a.connectionPool, b.connectionPool)
        assertSame(a.dispatcher, b.dispatcher)
        assertNotSame("a connection opened under one rule must never serve the other", a.connectionPool, TextCall.client(10).connectionPool)
        for (client in listOf(a, b)) {
            assertFalse(client.followRedirects); assertFalse(client.followSslRedirects)
            assertTrue(client.interceptors.contains(PhoneOnly.interceptor)); assertTrue(client.networkInterceptors.contains(PhoneOnly.interceptor))
            assertEquals("the gate, the private HTTP rule, the one send rule and the own network address check", 4, client.networkInterceptors.size)
            assertEquals(Proxy.NO_PROXY, client.proxy)
            assertTrue(client.dns !== Dns.SYSTEM)
        }
        assertEquals("the plain variant has no own network rule", 3, TextCall.client(10).networkInterceptors.size)
    }

    @Test fun `the own network client still refuses a public address and asks the current resolver`() {
        val saved = TextCall.ownNetworkDns
        val asked = mutableListOf<String>()
        bindPhoneOnlyOff() // the gate in front of every client refuses until the switch is bound
        try {
            TextCall.ownNetworkDns = object : Dns { override fun lookup(hostname: String): List<InetAddress> { asked += hostname; return listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) } }
            // Built after the resolver was swapped, from a base that may have been built before: the swap must still count.
            for (seconds in listOf(10L, 20L)) {
                val e = runCatching { TextCall.client(seconds, ownNetworkOnly = true).newCall(Request.Builder().url("https://public.example.test/").build()).execute() }.exceptionOrNull()
                assertTrue("$seconds: ${e?.javaClass}", e is PrivateAddressRefused)
            }
            assertEquals(listOf("public.example.test", "public.example.test"), asked)
            // The other half (a private answer is let through, proven against a mock server) is in TextCallTest: the play flavor refuses plain HTTP.
        } finally { TextCall.ownNetworkDns = saved; PhoneOnly.reset() }
    }

    @Test fun `the built seam fires for every derived client`() {
        val seen = mutableListOf<OkHttpClient>()
        TextCall.built = { seen += it }
        try {
            val a = TextCall.client(10); val b = TextCall.client(20); val c = TextCall.client(10, ownNetworkOnly = true)
            assertEquals(listOf(a, b, c), seen)
            assertNotSame(a, TextCall.client(10))
        } finally { TextCall.built = null }
    }

    @Test fun `AutomaticCleanup builds its clients through TextCall so it shares the pool`() {
        val text = source("AutomaticCleanup.kt")
        assertTrue(text.contains("TextCall.client("))
    }
}
