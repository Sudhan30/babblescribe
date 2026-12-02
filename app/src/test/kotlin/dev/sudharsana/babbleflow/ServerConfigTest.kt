package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import okhttp3.MultipartBody

class ServerConfigTest {
    @Test fun `accepts server root v1 and full endpoint without duplication`() {
        for (base in listOf("https://dictation.example.com", "https://dictation.example.com/v1/", "https://dictation.example.com/v1/audio/transcriptions")) {
            assertEquals("https://dictation.example.com/v1/audio/transcriptions", ServerConfig(base).endpoint())
        }
    }
    @Test fun `rejects HTTP without the opt in`() {
        assertThrows(IllegalArgumentException::class.java) { ServerConfig("http://192.168.1.20:8787").endpoint() }
    }
    @Test fun `rejects inline credentials fragments and query tokens`() {
        for (url in listOf("https://user:password@example.com", "https://example.com?token=secret", "https://example.com#secret")) {
            assertThrows(IllegalArgumentException::class.java) { ServerConfig(url).endpoint() }
        }
    }
    @Test fun `setup import requires explicit token and preserves Tamil setting`() {
        val (c, token) = ServerConfig.fromJson("""{"base_url":"https://example.com","api_key":"private-token","model":"custom-asr","language":"ta"}""")
        assertEquals("private-token", token)
        assertEquals("ta", c.language)
        assertEquals("custom-asr", c.model)
        assertTrue(c.enabled)
        assertThrows(Exception::class.java) { ServerConfig.fromJson("""{"base_url":"https://example.com"}""") }
    }
    @Test fun `custom endpoint request carries chosen model language and token only to configured server`() {
        val c = ServerConfig("https://my-gpu.example.com", "custom-asr", "ta", true)
        val r = TranscriberClient.transcriptionRequest(byteArrayOf(1,2), "private-token", emptyList(), setOf("en"), c)
        assertEquals("my-gpu.example.com", r.url.host)
        assertEquals("Bearer private-token", r.header("Authorization"))
        val body = okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("custom-asr"))
        assertTrue(body.contains("\r\n\r\nta\r\n"))
        assertFalse(body.contains("groq.com"))
    }
    @Test fun `other users can select additional languages without rebuilding`() {
        assertTrue(ServerConfig("https://example.com", language="es").isConfigured)
        assertTrue(ServerConfig("https://example.com", language="de").isConfigured)
        assertTrue(ServerConfig("https://example.com", language="en-US").isConfigured)
    }
    @Test fun `Tamil choice reaches a paired server with automatic language profile`() {
        val c = ServerConfig("https://example.com", language="auto")
        val r = TranscriberClient.transcriptionRequest(byteArrayOf(1), "key", emptyList(), setOf("ta"), c)
        val body = okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("name=\"language\"\r\n"))
        assertTrue(body.contains("\r\n\r\nta\r\n"))
    }
    @Test fun `mixed selections guide recognition without claiming a language whitelist`() {
        val c = ServerConfig("https://example.com", language="auto")
        val r = TranscriberClient.transcriptionRequest(byteArrayOf(1), "key", emptyList(), setOf("en", "ta"), c)
        assertFalse((r.body as MultipartBody).parts.any { it.headers?.get("Content-Disposition")?.contains("name=\"language\"") == true })
        val body = okio.Buffer().also { r.body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("English"))
        assertTrue(body.contains("Tamil"))
    }
}
