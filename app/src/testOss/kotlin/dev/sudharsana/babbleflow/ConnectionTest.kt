package dev.sudharsana.babbleflow

import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectionTest {
    private val wav = ByteArray(8)
    private fun conn(kind: ConnectionKind, base: String, name: String = "C", noKey: Boolean = false, http: Boolean = false) =
        Connection("c1", name, kind, base, http, noKey)

    /** Headers as a sorted list, so two requests compare by what they send. */
    private fun headers(r: Request) = r.headers.toMultimap().toSortedMap().toString()
    private fun legacyRequest(p: ProviderProfile, key: String): Request = when {
        p.protocol == "elevenlabs" -> ElevenLabsSpeechEngine.request(wav, key, emptySet(), p.speechConfig())
        p.role == "speech" -> TranscriberClient.transcriptionRequest(wav, key, emptyList(), emptySet(), p.speechConfig())
        else -> textModelRequest("system", "user", key, p.cleanupConfig())
    }

    @Test fun `asProfile matches an equivalent profile for every protocol, endpoint and auth header`() {
        data class Case(val kind: ConnectionKind, val task: Task, val protocol: String, val role: String, val base: String, val model: String)
        val cases = listOf(
            Case(ConnectionKind.OPENAI_COMPATIBLE, Task.SPEECH, "transcription", "speech", "https://openrouter.ai/api/v1", "openai/whisper-large-v3"),
            Case(ConnectionKind.OPENAI_COMPATIBLE, Task.POLISH, "chat", "text", "https://openrouter.ai/api/v1", "meta-llama/llama-3.3-70b-instruct"),
            Case(ConnectionKind.OPENAI_COMPATIBLE, Task.WRITING, "chat", "text", "https://api.groq.com/openai/v1", "openai/gpt-oss-120b"),
            Case(ConnectionKind.OPENAI_COMPATIBLE, Task.SPEECH, "transcription", "speech", "https://api.example.com", "whisper-1"),
            Case(ConnectionKind.OPENAI_COMPATIBLE, Task.POLISH, "chat", "text", "https://api.example.com/api", "m"),
            Case(ConnectionKind.PAIRED, Task.SPEECH, "transcription", "speech", "https://voice.example.com", "whisper-large-v3"),
            Case(ConnectionKind.PAIRED, Task.POLISH, "chat", "text", "https://voice.example.com", "cleanup"),
            Case(ConnectionKind.ELEVENLABS, Task.SPEECH, "elevenlabs", "speech", "https://api.elevenlabs.io/v1", "scribe_v2"),
            Case(ConnectionKind.ANTHROPIC, Task.POLISH, "anthropic", "text", "https://api.anthropic.com/v1", "claude-x"),
            Case(ConnectionKind.OPENAI_RESPONSES, Task.WRITING, "responses", "text", "https://api.openai.com/v1", "gpt-x"),
            Case(ConnectionKind.GEMINI, Task.POLISH, "gemini", "text", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
        )
        for (case in cases) {
            val label = "${case.kind} ${case.task} ${case.base}"
            val via = conn(case.kind, case.base).asProfile(case.task, case.model, "ta")
            val direct = ProviderProfile("c1", "C", case.role, case.protocol, case.base, case.model, "ta")
            assertEquals(label, direct.endpoint(), via.endpoint())
            assertEquals(label, direct.modelsUrl(), via.modelsUrl())
            assertEquals(label, direct.isPrivateStep(), via.isPrivateStep())
            val a = legacyRequest(direct, "sk-KEY");val b = legacyRequest(via, "sk-KEY")
            assertEquals(label, a.url, b.url);assertEquals(label, headers(a), headers(b))
        }
    }

    @Test fun `asProfile carries the connection id, flags and the requested language`() {
        val p = Connection("anchor", "Home", ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:11434/v1", allowHttp = true, allowNoKey = true).asProfile(Task.POLISH, "llama3.2", "en")
        assertEquals(ProviderProfile("anchor", "Home", "text", "chat", "http://localhost:11434/v1", "llama3.2", "en", true, true), p)
    }

    @Test fun `validate checks name, address, transport and key`() {
        fun fails(c: Connection, key: String) = assertThrows(IllegalArgumentException::class.java) { c.validate(key) }
        val ok = conn(ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1")
        ok.validate("sk-abc")
        fails(ok.copy(name = " "), "k");fails(ok.copy(name = "x".repeat(81)), "k")
        fails(ok.copy(baseUrl = "not a url"), "k");fails(ok.copy(baseUrl = ""), "k")
        fails(ok.copy(baseUrl = "http://openrouter.ai/api/v1"), "k")
        fails(ok.copy(baseUrl = "https://u:p@openrouter.ai/v1"), "k");fails(ok.copy(baseUrl = "https://openrouter.ai/v1?x=1"), "k")
        fails(ok, "");fails(ok, "has space")
        ok.copy(allowNoKey = true).validate("")
        conn(ConnectionKind.OPENAI_COMPATIBLE, "http://192.168.1.5:11434/v1", http = true, noKey = true).validate("")
        conn(ConnectionKind.GEMINI, "https://generativelanguage.googleapis.com/v1beta").validate("k")
        conn(ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1").validate("k")
    }

}
