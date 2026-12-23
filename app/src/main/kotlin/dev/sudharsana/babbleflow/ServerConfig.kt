package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrl

data class ServerConfig(
    val baseUrl: String = "", val model: String = "whisper-large-v3",
    val language: String = "auto", val enabled: Boolean = false,
    val allowHttp: Boolean = false,
    val allowNoKey: Boolean = false,
) {
    val isConfigured get() = runCatching { endpoint(); true }.getOrDefault(false)

    fun endpoint(): String {
        val url = baseUrl.trim().toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty()) { "Keep credentials in the token field" }
        require(url.query == null && url.fragment == null) { "Remove query and fragment from the server address" }
        url.requireTransport(allowHttp, "Use HTTPS, or enable private-network HTTP")
        require(model.isNotBlank() && model.length <= 200) { "Enter a model name" }
        require(validLanguage(language)) { "Enter a language code" }
        val path = url.encodedPath.trimEnd('/')
        val endpoint = when {
            path.endsWith("/audio/transcriptions") -> path
            path.endsWith("/v1") -> "$path/audio/transcriptions"
            else -> "$path/v1/audio/transcriptions"
        }
        return url.newBuilder().encodedPath(endpoint).build().toString()
    }

    companion object {
        private val LANGUAGE = Regex("[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8})*")
        fun validLanguage(language: String) = language == "auto" || language.matches(LANGUAGE)
        fun load(context: Context): ServerConfig {
            val p = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            return ServerConfig(p.getString("server_url", "") ?: "",
                p.getString("server_model", "whisper-large-v3") ?: "whisper-large-v3",
                p.getString("server_language", "auto") ?: "auto",
                p.getBoolean("server_enabled", false), p.getBoolean("server_allow_http", false), p.getBoolean("server_allow_no_key", false))
        }
        fun fromJson(text: String): Pair<ServerConfig, String> {
            val j = JsonGuard.objectValue(text)
            val config = ServerConfig(j.getString("base_url"), j.optString("model", "whisper-large-v3"),
                j.optString("language", "auto"), true, j.optBoolean("allow_http", false))
            config.endpoint()
            val token = j.getString("api_key")
            require(token.isNotBlank() && !token.contains('\n') && !token.contains('\r')) { "Invalid token" }
            return config to token
        }
    }
}


/** Pairing is independent of the preferences that mirror the selected speech API. */
object PairedServer {
    /**
     * The paired server's library address when it is the selected speech service, else blank: what a new recording is stamped with. An address
     * on a recording means a copy may exist there, so no other service's is ever written. Reads preferences only, as a take starts on the main thread.
     */
    fun selectedLibrary(context:Context):String =
        if(context.appPrefs().getString("selected_speech_profile",null)!=PAIRED_SERVER_ID)""
        else runCatching {ServerConfig.load(context).endpoint().removeSuffix("/audio/transcriptions")}.getOrDefault("")
    /** The paired server's address and token, with the model and language of its first speech step (its default when it has none). */
    fun capture(context:Context):Pair<ServerConfig,String> {
        val connection=Connections.get(context,PAIRED_SERVER_ID)?.takeIf {it.kind==ConnectionKind.PAIRED}
        check(connection!=null) {"Pair your GPU server first"}
        val step=SpeechFlows.load(context).steps.firstOrNull {it.target==PAIRED_SERVER_ID}
        val profile=speechProfile(connection,step ?: FlowStep(PAIRED_SERVER_ID,addedAt=0))
        val key=SecureKeyStorage.profileApiKey(context,profile.id);profile.validate(key)
        return profile.speechConfig() to key
    }
}
