package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class PrivateNetworkTest {
    @Test fun `HTTP to a public host is refused even when opted in`() {
        val e = assertThrows(IllegalArgumentException::class.java) { ServerConfig("http://evil.example.com", allowHttp = true).endpoint() }
        assertEquals(PrivateNetwork.HTTP_REFUSED, e.message)
        assertThrows(IllegalArgumentException::class.java) { ServerConfig("http://192.168.1.5.evil.com:8787", allowHttp = true).endpoint() }
        assertThrows(IllegalArgumentException::class.java) { ServerConfig("http://8.8.8.8", allowHttp = true).endpoint() }
        assertFalse(ServerConfig("http://8.8.8.8", allowHttp = true).isConfigured)
    }
    @Test fun `HTTP to private hosts works once opted in and not before`() {
        for (host in listOf("192.168.1.20:8787", "10.1.2.3", "100.101.102.103:9000", "[fd00::1]:8080", "nas.local", "box.ts.net", "127.0.0.1:1234")) {
            assertTrue(host, ServerConfig("http://$host", allowHttp = true).endpoint().startsWith("http://"))
            assertThrows(host, IllegalArgumentException::class.java) { ServerConfig("http://$host").endpoint() }
        }
    }
    @Test fun `userinfo trick in a pasted URL never reaches the public host unchecked`() {
        // OkHttp reads "evil.com" as the host here and the 10.0.0.1 part as a user name, which is also refused.
        assertThrows(IllegalArgumentException::class.java) { ServerConfig("http://10.0.0.1@evil.com", allowHttp = true).endpoint() }
    }
    @Test fun `pairing code with allow_http only imports for a private host`() {
        val ok = ServerConfig.fromJson("""{"base_url":"http://192.168.1.20:8787","api_key":"k","allow_http":true}""")
        assertTrue(ok.first.allowHttp)
        assertThrows(IllegalArgumentException::class.java) {
            ServerConfig.fromJson("""{"base_url":"http://evil.example.com","api_key":"k","allow_http":true}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerConfig.fromJson("""{"base_url":"http://192.168.1.20:8787","api_key":"k"}""")
        }
    }
    @Test fun `cleanup provider applies the same private network rule`() {
        fun cfg(url: String, allow: Boolean) = CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, url, "m", allowHttp = allow)
        assertTrue(cfg("http://192.168.1.20:11434/v1", true).endpoint().isHttps.not())
        assertTrue(cfg("http://llm.home.arpa/v1", true).endpoint().host == "llm.home.arpa")
        assertThrows(IllegalArgumentException::class.java) { cfg("http://api.example.com/v1", true).endpoint() }
        assertThrows(IllegalArgumentException::class.java) { cfg("http://192.168.1.20:11434/v1", false).endpoint() }
        assertTrue(cfg("https://api.example.com/v1", false).endpoint().isHttps)
    }
    @Test fun `Gemini model listing refuses cleartext to a public host and allows a private one`() {
        fun p(url: String, allow: Boolean) = ProviderProfile(name = "g", role = "text", protocol = "gemini", baseUrl = url, model = "m", allowHttp = allow)
        assertThrows(IllegalArgumentException::class.java) { p("http://generativelanguage.example.com/v1beta", true).modelsUrl() }
        assertThrows(IllegalArgumentException::class.java) { p("http://192.168.1.5/v1beta", false).modelsUrl() }
        assertEquals("http://192.168.1.5/v1beta/models?pageSize=1000", p("http://192.168.1.5/v1beta/", true).modelsUrl())
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000", p("https://generativelanguage.googleapis.com/v1beta", false).modelsUrl())
    }
}
