package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The check that stops a save with no key and no keyless switch. The GPU server screen shows its own words for it ([pairedProblem]). */
internal const val NO_KEY_MESSAGE = "Enter an API key, or explicitly allow a keyless local server"

/** The model list request never got an answer. The GPU server screen shows its own words for it ([pairedProblem]). */
internal const val COULD_NOT_CONNECT_MESSAGE = "Could not connect. Check the URL, network and key."

/** Metadata contains no keys. Each key is separately encrypted by Android Keystore. */
data class ProviderProfile(
    val id:String=UUID.randomUUID().toString(), val name:String, val role:String,
    val protocol:String, val baseUrl:String, val model:String,
    val language:String="auto", val allowHttp:Boolean=false, val allowNoKey:Boolean=false,
) {
    fun cleanupConfig() = CleanupProviderConfig(when(protocol) {
        "anthropic" -> CleanupProviderConfig.Provider.ANTHROPIC
        "responses" -> CleanupProviderConfig.Provider.OPENAI_RESPONSES
        "gemini" -> CleanupProviderConfig.Provider.GEMINI
        else -> CleanupProviderConfig.Provider.OPENAI_COMPATIBLE
    },baseUrl,model,allowHttp,allowNoKey)
    /** True when the audio stays on the user's own network. ElevenLabs, Sarvam, Deepgram and Gemini speech are always cloud, whatever their address says. */
    fun isPrivateStep() = id==PAIRED_SERVER_ID || (protocol !in FIXED_PROVIDER_PROTOCOLS && baseUrl.trim().toHttpUrlOrNull()?.host?.let { PrivateNetwork.isPrivateHost(it) } == true)
    fun speechConfig() = ServerConfig(baseUrl,model,language,true,allowHttp,allowNoKey)
    fun endpoint() = if(role=="speech") (when(protocol) {
        "elevenlabs" -> ElevenLabsSpeechEngine.endpoint(baseUrl,allowHttp)
        "sarvam" -> SarvamSpeechEngine.endpoint(baseUrl,allowHttp)
        "deepgram" -> DeepgramSpeechEngine.endpoint(baseUrl,allowHttp)
        GeminiSpeechEngine.PROTOCOL -> GeminiSpeechEngine.endpoint(baseUrl,model,allowHttp)
        else -> speechConfig().endpoint()
    }) else cleanupConfig().endpoint().toString()
    fun modelsUrl():String {
        if(protocol=="deepgram") return DeepgramSpeechEngine.modelsUrl(baseUrl,allowHttp)
        if(protocol==GeminiSpeechEngine.PROTOCOL) return GeminiSpeechEngine.modelsUrl(baseUrl,allowHttp)
        if(protocol=="gemini") {
            cleanupConfig().endpoint() // same scheme, credential and private-network checks as every other request
            val list = baseUrl.trim().trimEnd('/') + "/models"
            // Ask for the longest page: Google returns a short first page otherwise.
            return list.toHttpUrlOrNull()?.newBuilder()?.addQueryParameter("pageSize","1000")?.build()?.toString() ?: list
        }
        val endpoint = if(role=="speech") speechConfig().endpoint() else cleanupConfig().endpoint().toString()
        val suffix = if(role=="speech") "/audio/transcriptions" else when(protocol) {"anthropic"->"/messages";"responses"->"/responses";else->"/chat/completions"}
        val url = endpoint.removeSuffix(suffix)+"/models"
        // OpenRouter lists only text models by default; speech models need an explicit output modality.
        val parsed = url.toHttpUrlOrNull()
        if(parsed!=null && normalizedHost(parsed.host)=="openrouter.ai") return parsed.newBuilder().addQueryParameter("output_modalities",if(role=="speech") "transcription" else "text").build().toString()
        // Anthropic pages 20 models by default. Ask for more on its own host only: another server that speaks the same API may not accept the parameter.
        if(parsed!=null && protocol=="anthropic" && normalizedHost(parsed.host)=="api.anthropic.com") return parsed.newBuilder().addQueryParameter("limit","1000").build().toString()
        return url
    }
    fun validate(key:String) {
        require(name.isNotBlank() && name.length<=80) { "Enter a profile name" }
        require(role in setOf("speech","text")) { "Choose a task" }
        require(protocol in if(role=="speech") setOf("transcription","elevenlabs","sarvam","deepgram",GeminiSpeechEngine.PROTOCOL) else setOf("chat","anthropic","responses","gemini")) { "Unsupported task/protocol combination" }
        require(model.isNotBlank()) { "Choose a model" }
        endpoint()
        if(protocol=="elevenlabs") { require(ServerConfig.validLanguage(language)) { "Enter a language code" }; require(model.length<=200) { "Enter a model name" }; require(key.isNotBlank()) { "Enter an ElevenLabs API key" } }
        if(protocol=="sarvam") { require(ServerConfig.validLanguage(language)) { "Enter a language code" }; require(SarvamSpeechEngine.validModel(model)) { "Choose a Sarvam model such as ${SarvamSpeechEngine.DEFAULT_MODEL}" }; require(key.isNotBlank()) { "Enter a Sarvam API key" } }
        if(protocol=="deepgram") { require(ServerConfig.validLanguage(language)) { "Enter a language code" }; require(DeepgramSpeechEngine.validModel(model)) { "Choose a Deepgram model such as ${DeepgramSpeechEngine.DEFAULT_MODEL}" }; require(key.isNotBlank()) { "Enter a Deepgram API key" } }
        if(protocol==GeminiSpeechEngine.PROTOCOL) { require(ServerConfig.validLanguage(language)) { "Enter a language code" }; require(GeminiSpeechEngine.validModel(model)) { "Choose a Gemini model such as ${GeminiSpeechEngine.DEFAULT_MODEL}" }; require(key.isNotBlank()) { "Enter a Google AI Studio API key" } }
        require(key.isNotBlank() || allowNoKey) { NO_KEY_MESSAGE }
        require(key.all { it in '!'..'~' }) { "Invalid API key characters" }
    }
    fun json() = JSONObject().put("id",id).put("name",name).put("role",role).put("protocol",protocol)
        .put("base_url",baseUrl).put("model",model).put("language",language).put("allow_http",allowHttp).put("allow_no_key",allowNoKey)
    companion object {
        /** Speech protocols of providers that are always a third party. */
        internal val FIXED_PROVIDER_PROTOCOLS = setOf("elevenlabs","sarvam","deepgram",GeminiSpeechEngine.PROTOCOL,"gemini")
        fun fromJson(j:JSONObject) = ProviderProfile(j.getString("id"),j.getString("name"),j.getString("role"),j.getString("protocol"),
            j.getString("base_url"),j.getString("model"),j.optString("language","auto"),j.optBoolean("allow_http"),j.optBoolean("allow_no_key"))
    }
}

data class ProviderPreset(val title:String,val role:String,val protocol:String,val baseUrl:String,val model:String,val note:String="")
val PROVIDER_PRESETS = listOf(
    ProviderPreset("Google Gemini","text","gemini","https://generativelanguage.googleapis.com/v1beta","gemini-2.5-flash","Use a Google AI Studio API key. Excellent for removing fillers and natural dictation polish."),
    ProviderPreset("Groq Llama (Ultra fast)","text","chat","https://api.groq.com/openai/v1","llama-3.3-70b-versatile","Ultra-low latency dictation polish with Llama-3.3 on Groq."),
    ProviderPreset("Ollama / Local Llama","text","chat","http://localhost:11434/v1","llama3.2","Local Llama via Ollama. Check 'Allow private HTTP' and 'Keyless server'."),
    ProviderPreset("OpenRouter Llama","text","chat","https://openrouter.ai/api/v1","meta-llama/llama-3.3-70b-instruct","Llama-3.3 via OpenRouter API key."),
    ProviderPreset("My GPU / compatible speech server","speech","transcription","","whisper-large-v3"),
    ProviderPreset("OpenAI speech","speech","transcription","https://api.openai.com/v1","whisper-1"),
    ProviderPreset("Groq speech","speech","transcription","https://api.groq.com/openai/v1","whisper-large-v3"),
    ProviderPreset("ElevenLabs speech to text","speech","elevenlabs","https://api.elevenlabs.io/v1","scribe_v2","Use an ElevenLabs API key with speech to text access. The free plan includes about 30 minutes a month. Dictionary words are not sent, since ElevenLabs charges 20% more for them."),
    ProviderPreset("OpenRouter speech","speech","transcription","https://openrouter.ai/api/v1","openai/whisper-large-v3","Tap Choose from latest models to pick from OpenRouter's current speech models. Prices differ a lot; Whisper Large V3 Turbo is the cheapest."),
    ProviderPreset("Custom speech API","speech","transcription","","","Requires the audio/transcriptions protocol. A text-model key alone does not provide speech recognition."),
    ProviderPreset("Anthropic / Claude","text","anthropic","https://api.anthropic.com/v1","","Use an Anthropic API key. Load models or enter a model available to your account."),
    ProviderPreset("OpenAI / Codex API models","text","responses","https://api.openai.com/v1","","Use an OpenAI API key and a Responses-capable model. ChatGPT/Codex subscription sign-in is separate from API-key billing."),
    ProviderPreset("OpenRouter","text","chat","https://openrouter.ai/api/v1","","Use an OpenRouter key. Choose a text model, including supported open models."),
    ProviderPreset("Groq text","text","chat","https://api.groq.com/openai/v1","openai/gpt-oss-120b"),
    ProviderPreset("Local / open-source text server","text","chat","","","Use an OpenAI-compatible server such as Ollama's /v1 API. Only allow HTTP on a trusted private connection."),
    ProviderPreset("Custom Chat Completions API","text","chat","",""),
    ProviderPreset("Custom Responses API","text","responses","",""),
    ProviderPreset("Custom Anthropic Messages API","text","anthropic","",""),
)

/** The pairing screen always writes the paired GPU server under this id. */
internal const val PAIRED_SERVER_ID="configured-server"

internal fun connectionHost(baseUrl:String)=baseUrl.toHttpUrlOrNull()?.host ?: baseUrl.trim().ifBlank { "no address" }

internal fun sameName(a:String,b:String)=a.trim().equals(b.trim(),ignoreCase=true)

/** [base], or [base] 2, [base] 3 and so on until no name in [taken] matches. */
internal fun uniqueName(base:String,taken:Collection<String>):String {
    if(taken.none { sameName(it,base) })return base
    return generateSequence(2) { it+1 }.map { "$base $it" }.first { candidate -> taken.none { sameName(it,candidate) } }
}

/** The pre 0.15 profile store. Kept only so the routing migration can read and bring up to date what older builds wrote; nothing routes through it. */
object ProviderProfiles {
    private fun prefs(c:Context)=c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    fun all(c:Context):List<ProviderProfile> = runCatching {
        val array=JsonGuard.arrayValue(prefs(c).getString("provider_profiles","[]") ?: "[]")
        (0 until array.length()).map { ProviderProfile.fromJson(array.getJSONObject(it)) }
    }.getOrDefault(emptyList())
    private fun write(c:Context,profiles:List<ProviderProfile>) {
        prefs(c).edit().putString("provider_profiles",JSONArray().apply { profiles.forEach { put(it.json()) } }.toString()).apply()
    }
    /** A name already stored on this same profile stays valid, so older duplicates never lock a profile. */
    private fun requireUniqueName(c:Context,profile:ProviderProfile) {
        val all=all(c)
        if(all.any { it.id==profile.id && it.name==profile.name })return
        require(all.none { it.id!=profile.id && it.role==profile.role && sameName(it.name,profile.name) }) {
            "You already have a connection named ${profile.name.trim()}. Choose a different name."
        }
    }
    fun save(c:Context,profile:ProviderProfile,key:String) {
        profile.validate(key)
        requireUniqueName(c,profile)
        SecureKeyStorage.saveProfileApiKey(c,profile.id,key)
        write(c,all(c).filterNot { it.id==profile.id }+profile)
    }
    fun selectedText(c:Context)=all(c).firstOrNull { it.role=="text" && it.id==prefs(c).getString("selected_text_profile",null) }
    private fun captureServer(c:Context) {
        val s=ServerConfig.load(c)
        if(s.baseUrl.isBlank())return
        val keptName=all(c).firstOrNull { it.id==PAIRED_SERVER_ID }?.name ?: "My GPU server"
        val profile=ProviderProfile(PAIRED_SERVER_ID,keptName,"speech","transcription",s.baseUrl,s.model,s.language,s.allowHttp,s.allowNoKey)
        save(c,profile,SecureKeyStorage.serverApiKey(c))
        prefs(c).edit().putString("selected_speech_profile",profile.id).apply()
    }
    /** Brings the legacy keys of a build older than 0.14 up to date. Writes legacy keys only, so it is safe inside the routing migration. */
    fun migrate(c:Context) {
        if(prefs(c).getBoolean("provider_profiles_migrated",false))return
        if(ServerConfig.load(c).enabled) {
            // Older self-hosted builds bypassed cloud text tasks. Never revive
            // a previously ineffective switch during an upgrade.
            prefs(c).edit().putBoolean("use_post_processing",false).putBoolean("voice_commands_enabled",false).apply()
            runCatching { captureServer(c) }
        }
        val groq=SecureKeyStorage.groqApiKey(c)
        if(groq.isNotBlank()) {
            val speech=ProviderProfile("legacy-groq-speech","Groq speech","speech","transcription","https://api.groq.com/openai/v1","whisper-large-v3")
            save(c,speech,groq)
            if(!ServerConfig.load(c).enabled && !prefs(c).getBoolean("use_local",true))prefs(c).edit().putString("selected_speech_profile",speech.id).apply()
        }
        val legacy=CleanupProviderConfig.fromPreferences(prefs(c).getString("cleanup_provider",null),prefs(c).getString("cleanup_base_url",null),prefs(c).getString("cleanup_model",null))
        val legacyKey=if(legacy.provider==CleanupProviderConfig.Provider.GROQ)groq else SecureKeyStorage.cleanupApiKey(c)
        if(legacyKey.isNotBlank()) {
            val profile=ProviderProfile("legacy-text","Existing text provider","text","chat",legacy.chatCompletionsUrl().toString().removeSuffix("/chat/completions"),legacy.requestModel())
            runCatching { save(c,profile,legacyKey);prefs(c).edit().putString("selected_text_profile",profile.id).apply() }
        }
        prefs(c).edit().putBoolean("provider_profiles_migrated",true).apply()
    }
}
