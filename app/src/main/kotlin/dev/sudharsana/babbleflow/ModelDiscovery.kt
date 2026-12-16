package dev.sudharsana.babbleflow

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class DiscoveredModel(val id:String,val name:String)

/**
 * Parses an OpenAI style `data[]` or Gemini `models[]` list; sorted by name, one entry per id.
 * [gemini] is the Gemini speech list (models that can transcribe); [geminiText] is the Gemini polishing list (models that write text, or the whole list when
 * none does). Both are set from the connection's protocol only, so a custom server that answers the same shape loses nothing.
 * [speechByName] keeps a speech list to ids that say whisper or transcribe, and falls back to the whole list when none does.
 * [today] is the day an OpenRouter row's `expiration_date` is compared with: a row dated strictly before it is hidden. Tests fix it.
 */
internal fun parseModels(json:String,role:String,openRouter:Boolean,deepgram:Boolean=false,gemini:Boolean=false,geminiText:Boolean=false,speechByName:Boolean=false,today:LocalDate=LocalDate.now(ZoneOffset.UTC)):List<DiscoveredModel> {
    val root=JsonGuard.objectValue(json)
    val found=when {
        deepgram && root.has("stt") -> return DeepgramSpeechEngine.parseModels(json)
        root.has("models") -> {
            val array=root.getJSONArray("models")
            val items=(0 until array.length()).map {array.getJSONObject(it)}.filter {item->!gemini || GeminiSpeechEngine.speechModel(item)}
            // A text filter that leaves nothing is wrong for a self hosted server whose ids merely contain an excluded word: show its whole list.
            val kept=items.filter {GeminiSpeechEngine.textModel(it)}
            (if(geminiText && kept.isNotEmpty()) kept else items).map {item->
                val id=item.getString("name").removePrefix("models/")
                DiscoveredModel(id,PolishStepRow.clean(item.optString("displayName")).ifBlank {displayId(id)})
            }
        }
        root.has("data") -> {
            val data=root.getJSONArray("data")
            val rows=(0 until data.length()).map {data.getJSONObject(it)}.filter {item->
                val modalities=item.optJSONObject("architecture")?.optJSONArray("output_modalities")
                !(openRouter && role=="speech" && modalities!=null && (0 until modalities.length()).none {modalities.optString(it)=="transcription"}) &&
                    !(openRouter && retired(item.opt("expiration_date"),today))
            }.map {item->
                val id=item.getString("id")
                // The name is provider text shown on screen: Anthropic sends display_name, others name. Control and text direction characters go.
                val name=PolishStepRow.clean(item.optString("name").ifBlank {item.optString("display_name")}).ifBlank {displayId(id)}
                DiscoveredModel(id,name)
            }
            val byName=rows.filter {val id=it.id.lowercase(); "whisper" in id || "transcribe" in id}
            if(role=="speech" && speechByName && byName.isNotEmpty()) byName else rows
        }
        else -> emptyList()
    }
    return found.distinctBy {it.id}.sortedBy {it.name.lowercase()}
}

/** The id as shown when a row has no name: cleaned like every name, and the raw id only when nothing is left. The id that goes back to the service stays raw. */
private fun displayId(id:String):String=PolishStepRow.clean(id).ifBlank {id}

/**
 * True when an OpenRouter `expiration_date` names a day strictly before [today] (UTC). A plain date is that day. A date with a time and a zone is
 * converted to UTC first, so "2026-12-08T23:00:00-05:00" is 2026-12-09. A missing, null or unreadable date keeps the row.
 */
private fun retired(date:Any?,today:LocalDate):Boolean {
    val text=(date as? String)?.trim() ?: return false
    val day=try {
        if('T' in text) {
            try {OffsetDateTime.parse(text,DateTimeFormatter.ISO_OFFSET_DATE_TIME).withOffsetSameInstant(ZoneOffset.UTC).toLocalDate()}
            catch(_:DateTimeParseException) {Instant.parse(text).atOffset(ZoneOffset.UTC).toLocalDate()}
        } else LocalDate.parse(text)
    } catch(_:Exception) {return false}
    return day.isBefore(today)
}

/** True when [json] is an object with a `data[]` or `models[]` list: the two shapes [parseModels] understands. */
internal fun isModelListFormat(json:String,deepgram:Boolean=false):Boolean = try {
    val root=JsonGuard.objectValue(json)
    root.optJSONArray("models")!=null || root.optJSONArray("data")!=null || (deepgram && root.optJSONArray("stt")!=null)
} catch(_:Exception) {false}

/** A model list answer. [recognized] is false when the service answered 2xx but not in the usual format, so an empty [models] means nothing. */
internal data class ModelList(val models:List<DiscoveredModel>,val recognized:Boolean=true)

/**
 * A host as every "is this provider" test compares it: lowercase, with one trailing dot removed. OkHttp keeps the dot ("openrouter.ai." names the same server
 * as "openrouter.ai" but is not equal to it), so a test that compared the raw host would treat that spelling as another host. A look alike host stays another
 * host: only one final dot goes, nothing else is trimmed. Null stays null.
 */
internal fun normalizedHost(host:String?):String? = host?.lowercase()?.removeSuffix(".")

/** The hosts whose speech list mixes chat, voice and image models with the ones that transcribe, so only ids that say whisper or transcribe are offered. */
private val SPEECH_BY_NAME_HOSTS=setOf("api.openai.com","api.groq.com","api.together.ai","api.together.xyz")

internal fun ProviderProfile.listsSpeechByName()=normalizedHost(baseUrl.trim().toHttpUrlOrNull()?.host) in SPEECH_BY_NAME_HOSTS

internal fun ProviderProfile.isOpenRouter()=normalizedHost(baseUrl.trim().toHttpUrlOrNull()?.host)=="openrouter.ai"

/** True for a Deepgram profile on one of Deepgram's own hosts. A Deepgram profile on a private plain http host is the person's own server, which may read the key. */
internal fun ProviderProfile.isDeepgramHost()=protocol=="deepgram" && normalizedHost(baseUrl.trim().toHttpUrlOrNull()?.host) in DeepgramSpeechEngine.HOSTS

/**
 * True when the list at this address is public, so a request for it carries no key: the OpenRouter list and the list on Deepgram's own hosts.
 * Never true for the paired server ([PAIRED_SERVER_ID]): its Test connection is a token check, so its token goes with the list request whatever the address.
 */
internal fun ProviderProfile.hasPublicModelList()=id!=PAIRED_SERVER_ID && (isOpenRouter() || isDeepgramHost())

internal suspend fun discoverModels(profile:ProviderProfile,key:String):List<DiscoveredModel> = discoverModelList(profile,key).models

/** The model list request got an HTTP answer that is not a success. [code] tells "this address has no model list" (404, 405, 501) from a rejected key or a server error. */
internal class ModelListHttpException(val code:Int,message:String):IllegalArgumentException(message)

/**
 * The model list request for [profile]: a GET with the shared User-Agent and, where the list needs one, the key in the header that provider uses.
 * The OpenRouter list and the list on Deepgram's own hosts are public, so they carry no Authorization header at all, whatever key is stored: a key that
 * nothing reads is a key that should not leave the phone. Both tests are exact hosts ([hasPublicModelList]), so a look alike host gets the usual header,
 * and a Deepgram profile on a private plain http host (a server of the person's own) keeps its Token header, so Test connection there still tests the key.
 */
internal fun modelListRequest(profile:ProviderProfile,key:String):Request {
    val request=Request.Builder().url(profile.modelsUrl()).header("User-Agent",USER_AGENT)
    if(profile.hasPublicModelList()) {
        // Public list: no key, whatever is stored.
    } else if(profile.protocol=="deepgram") {
        if(key.isNotBlank())request.header("Authorization","Token $key")
    } else if(profile.protocol=="anthropic") {
        request.header("anthropic-version","2023-06-01")
        if(key.isNotBlank())request.header("x-api-key",key)
    } else if(profile.protocol=="gemini" || profile.protocol==GeminiSpeechEngine.PROTOCOL) {
        if(key.isNotBlank())request.header("x-goog-api-key",key)
    } else if(key.isNotBlank())request.header("Authorization","Bearer $key")
    return request.build()
}

/** Reads the model list answer [text] for [profile]: every per host and per protocol switch is set here from the profile, so one test reaches them all. */
internal fun parseModelList(profile:ProviderProfile,text:String):ModelList {
    val deepgram=profile.protocol=="deepgram"
    return if(isModelListFormat(text,deepgram)) ModelList(parseModels(text,profile.role,profile.isOpenRouter(),deepgram,gemini=profile.protocol==GeminiSpeechEngine.PROTOCOL,geminiText=profile.protocol=="gemini",speechByName=profile.listsSpeechByName())) else ModelList(emptyList(),recognized=false)
}

internal suspend fun discoverModelList(profile:ProviderProfile,key:String):ModelList = suspendCancellableCoroutine { continuation ->
    val client=OkHttpClient.Builder().privateHttpOnly().followRedirects(false).followSslRedirects(false).callTimeout(20,TimeUnit.SECONDS).build()
    val call=client.newCall(modelListRequest(profile,key))
    continuation.invokeOnCancellation {call.cancel()}
    call.enqueue(object:Callback {
        override fun onFailure(call:Call,e:IOException) {
            if(continuation.isActive)continuation.resumeWithException(IOException(COULD_NOT_CONNECT_MESSAGE))
        }
        override fun onResponse(call:Call,response:Response) {
            val result=runCatching {response.use {
                if(!it.isSuccessful) throw ModelListHttpException(it.code,if(profile.protocol=="deepgram" && !profile.hasPublicModelList() && it.code in setOf(401,403)) "Key rejected by ${DeepgramSpeechEngine.NAME}" else "Connection returned HTTP ${it.code}; check the key and address")
                val source=it.body?.source() ?: error("Empty response")
                source.request(2_000_001)
                require(source.buffer.size<=2_000_000) {"Model list is too large"}
                val text=source.buffer.readUtf8()
                parseModelList(profile,text)
            }}
            if(continuation.isActive)result.fold({continuation.resume(it)},{continuation.resumeWithException(it)})
        }
    })
}
