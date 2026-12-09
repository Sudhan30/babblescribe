package dev.sudharsana.babbleflow

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderProtocolsTest {
    private fun body(r:okhttp3.Request)=JSONObject(Buffer().also { r.body!!.writeTo(it) }.readUtf8())
    @Test fun `Anthropic uses native messages headers and top-level system prompt`() {
        val c=CleanupProviderConfig(CleanupProviderConfig.Provider.ANTHROPIC,"https://api.anthropic.com/v1","chosen-claude")
        val r=textModelRequest("preserve language", "வணக்கம்","anthropic-secret",c)
        val b=body(r)
        assertEquals("https://api.anthropic.com/v1/messages",r.url.toString())
        assertEquals("anthropic-secret",r.header("x-api-key"))
        assertEquals("2023-06-01",r.header("anthropic-version"))
        assertNull(r.header("Authorization"))
        assertEquals("preserve language",b.getString("system"))
        assertEquals("user",b.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertTrue(b.getInt("max_tokens")>0)
        assertFalse(b.has("temperature"))
    }
    @Test fun `Responses supports user-selected API model without chat-only parameters or storage`() {
        val c=CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_RESPONSES,"https://api.openai.com/v1","my-codex-api-model")
        val r=textModelRequest("preserve dictation", "hello","openai-secret",c);val b=body(r)
        assertEquals("https://api.openai.com/v1/responses",r.url.toString())
        assertEquals("Bearer openai-secret",r.header("Authorization"))
        assertEquals("my-codex-api-model",b.getString("model"))
        assertEquals("preserve dictation",b.getString("instructions"))
        assertTrue(b.getString("input").contains("hello"))
        assertFalse(b.getBoolean("store"))
        assertFalse(b.has("temperature"));assertFalse(b.has("messages"))
    }
    @Test fun `OpenRouter key and model stay independent from Anthropic profile`() {
        val router=ProviderProfile(name="Router",role="text",protocol="chat",baseUrl="https://openrouter.ai/api/v1",model="vendor/model")
        val anthropic=router.copy(name="Claude",protocol="anthropic",baseUrl="https://api.anthropic.com/v1",model="claude")
        val a=textModelRequest("prompt", "hello","router-key",router.cleanupConfig())
        val b=textModelRequest("prompt", "hello","claude-key",anthropic.cleanupConfig())
        assertEquals("openrouter.ai",a.url.host);assertEquals("Bearer router-key",a.header("Authorization"))
        assertEquals("api.anthropic.com",b.url.host);assertEquals("claude-key",b.header("x-api-key"))
        assertFalse(body(a).toString().contains("router-key"));assertFalse(body(b).toString().contains("claude-key"))
    }
    @Test fun `keyless local server requires explicit consent and never sends an empty bearer header`() {
        val c=CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE,"http://192.168.1.20:11434/v1","local-model",allowHttp=true,allowNoKey=true)
        val r=textModelRequest("prompt", "text","",c)
        assertNull(r.header("Authorization"));assertEquals("http",r.url.scheme)
        assertThrows(IllegalArgumentException::class.java) { textModelRequest("prompt", "text","",c.copy(allowNoKey=false)) }
        assertThrows(IllegalArgumentException::class.java) { textModelRequest("prompt", "text","",c.copy(allowHttp=false)) }
    }
    @Test fun `keyless speech server does not send stale cloud credentials`() {
        val c=ServerConfig("https://asr.example.com",allowNoKey=true)
        val r=TranscriberClient.transcriptionRequest(byteArrayOf(1),"",emptyList(),server=c)
        assertNull(r.header("Authorization"));assertEquals("asr.example.com",r.url.host)
    }
    @Test fun `discovery follows each protocol without duplicating endpoints`() {
        val base=ProviderProfile(name="Speech",role="speech",protocol="transcription",baseUrl="https://server.example.com",model="whisper")
        assertEquals("https://server.example.com/v1/models",base.modelsUrl())
        assertEquals("https://api.anthropic.com/v1/models?limit=1000",base.copy(role="text",protocol="anthropic",baseUrl="https://api.anthropic.com/v1/messages").modelsUrl())
        assertEquals("https://api.openai.com/v1/models",base.copy(role="text",protocol="responses",baseUrl="https://api.openai.com/v1/responses").modelsUrl())
    }
    @Test fun `wrong task protocol is rejected before any network call`() {
        val p=ProviderProfile(name="Wrong",role="speech",protocol="anthropic",baseUrl="https://api.anthropic.com/v1",model="claude")
        assertThrows(IllegalArgumentException::class.java) { p.validate("key") }
    }
    @Test fun `native response adapters preserve text and ignore thinking or tools`() {
        val a=PostProcessor.parseResponse("""{"content":[{"type":"thinking","thinking":"private reasoning"},{"type":"text","text":"வணக்கம்"}],"stop_reason":"end_turn"}""")
        val b=PostProcessor.parseResponse("""{"status":"completed","output":[{"type":"reasoning","summary":[]},{"type":"message","content":[{"type":"output_text","text":"Hello."}]}]}""")
        assertEquals("வணக்கம்",a.text);assertEquals("Hello.",b.text)
    }
    @Test fun `partial or refused model output is rejected so original dictation can be preserved`() {
        for(json in listOf("""{"content":[{"type":"text","text":"partial"}],"stop_reason":"max_tokens"}""", """{"status":"incomplete","output":[]}""", """{"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}""")) {
            val r=PostProcessor.parseResponse(json);assertNull(r.text);assertNotNull(r.error)
        }
    }
    @Test fun `OpenRouter speech preset uses its documented multipart transcription endpoint`() {
        val preset=PROVIDER_PRESETS.single { it.title=="OpenRouter speech" }
        val profile=ProviderProfile(name=preset.title,role=preset.role,protocol=preset.protocol,baseUrl=preset.baseUrl,model=preset.model)
        profile.validate("router-key")
        val request=TranscriberClient.transcriptionRequest(byteArrayOf(1,2),"router-key",emptyList(),server=profile.speechConfig())
        assertEquals("https://openrouter.ai/api/v1/audio/transcriptions",request.url.toString())
        assertEquals("Bearer router-key",request.header("Authorization"))
        val raw=Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertTrue(raw.contains("openai/whisper-large-v3"))
    }
}
