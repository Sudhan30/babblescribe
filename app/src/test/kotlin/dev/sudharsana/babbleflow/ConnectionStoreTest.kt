package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Connection storage and capabilities. The addresses are data here, so these hold in every flavor. */
class ConnectionStoreTest {
    private fun conn(kind: ConnectionKind, base: String, name: String = "C", noKey: Boolean = false, http: Boolean = false) =
        Connection("c1", name, kind, base, http, noKey)

    @Test fun `json round trips every field and the store keeps its version`() {
        val all = listOf(
            Connection("a", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "openrouter"),
            Connection("b", "Home", ConnectionKind.PAIRED, "http://192.168.1.5:8000", allowHttp = true, allowNoKey = true),
        )
        all.forEach { assertEquals(it, Connection.fromJson(JSONObject(it.json().toString()))) }
        val text = Connection.encode(all)
        assertEquals(1, JSONObject(text).getInt("version"))
        assertEquals(all, Connection.parse(text))
        assertEquals(setOf("id", "name", "kind", "base_url", "allow_http", "allow_no_key", "preset"), all[0].json().keys().asSequence().toSet())
    }

    @Test fun `a store that cannot be read is an empty list and one bad entry is skipped`() {
        assertTrue(Connection.parse(null).isEmpty());assertTrue(Connection.parse("nonsense").isEmpty())
        assertTrue(Connection.parse("""{"version":2,"connections":[]}""").isEmpty())
        val good = Connection("a", "A", ConnectionKind.GEMINI, "https://generativelanguage.googleapis.com/v1beta")
        val text = """{"version":1,"connections":[{"id":"x","kind":"nope"},${good.json()}]}"""
        assertEquals(listOf(good), Connection.parse(text))
    }

    @Test fun `kinds say what they can serve`() {
        val expected = mapOf(
            ConnectionKind.OPENAI_COMPATIBLE to (true to true), ConnectionKind.PAIRED to (true to true), ConnectionKind.ELEVENLABS to (true to false),
            ConnectionKind.ANTHROPIC to (false to true), ConnectionKind.OPENAI_RESPONSES to (false to true), ConnectionKind.GEMINI to (true to true),
        )
        for ((kind, support) in expected) {
            val c = conn(kind, if (kind == ConnectionKind.GEMINI) "https://generativelanguage.googleapis.com/v1beta" else "https://example.com")
            assertEquals(kind.name, support.first, c.supports(Task.SPEECH))
            assertEquals(kind.name, support.second, c.supports(Task.POLISH))
            assertEquals(kind.name, support.second, c.supports(Task.WRITING))
        }
        assertThrows(IllegalArgumentException::class.java) { conn(ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1").asProfile(Task.POLISH, "m") }
        assertThrows(IllegalArgumentException::class.java) { conn(ConnectionKind.GEMINI, "https://x.example.com").asProfile(Task.SPEECH, "m") }
        assertEquals("transcription", ConnectionKind.OPENAI_COMPATIBLE.protocol(Task.SPEECH));assertEquals("chat", ConnectionKind.PAIRED.protocol(Task.WRITING))
    }

    @Test fun `ElevenLabs always needs a key`() {
        val eleven = conn(ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1")
        eleven.validate("xi-key")
        assertThrows(IllegalArgumentException::class.java) { eleven.validate("") }
        assertThrows(IllegalArgumentException::class.java) { eleven.copy(allowNoKey = true).validate("") }
    }
}
