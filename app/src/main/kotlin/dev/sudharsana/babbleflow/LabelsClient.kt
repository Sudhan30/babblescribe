package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CancellationException
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** The paired server, captured once per run. The key never appears in [toString]. */
class LabelRoute(val base:String,private val key:String,
    /** A Private session was live when this route was captured: every request must resolve to an address on the user's own network. */
    val ownNetworkOnly:Boolean=false,
    /** [PairedForgets.mark] from before the token was read: a Forget since stops every request of this route. Not part of which route it is. */
    val since:Long=PairedForgets.mark()) {
    val host:String get()=base.toHttpUrl().host
    fun authorization()="Bearer $key"
    override fun equals(other:Any?)=other is LabelRoute && other.base==base && other.key==key && other.ownNetworkOnly==ownNetworkOnly
    override fun hashCode()=31*(31*base.hashCode()+key.hashCode())+ownNetworkOnly.hashCode()
    override fun toString()="LabelRoute($base)"
    companion object {
        /**
         * Null when no server is paired, or while On this phone only is on (the labels run reads the notes on the server), or when
         * a Private session is live and the server's name is not a private address. A Private session also limits the route to the own network, which checks
         * what the name resolves to. "Phone and my server only" does not: the paired server is trusted at any address, as for speech.
         */
        fun capture(c:Context):LabelRoute? = if(PhoneOnly.isOn(c))null else runCatching {
            val since=PairedForgets.mark()
            val (server,key)=PairedServer.capture(c)
            val ownOnly=TidyRun.privateNow(false)
            val base=server.endpoint().removeSuffix("/audio/transcriptions")
            if(ownOnly && !PrivateNetwork.isPrivateHost(base.toHttpUrl().host))null else LabelRoute(base,key,ownOnly,since)
        }.getOrNull()
    }
}

class LabelHttpException(val code:Int,val outcome:String=""):java.io.IOException("HTTP $code")
/** The answer broke the contract (not JSON, too deep, unknown or repeated note numbers). Retried by the run. */
class LabelMalformed(message:String):Exception(message)
/** The server has no labels route, or speaks another prompt version. */
class LabelUnsupported:Exception("Your server needs an update to find themes")

data class LabelsCapability(val maxNotes:Int,val maxChars:Int,val budget:CleanupBudget)
data class LabelRequestNote(val n:Int,val language:String,val text:String)
data class ParsedLabels(val themes:List<LabelTheme>,val tone:String?,val register:String?)
/** [notes] maps each sent number to its labels, or null when the note came back invalid or missing. */
data class LabelBatchResult(val notes:Map<Int,ParsedLabels?>,val model:String)

/** Talks to `GET /v1/capabilities` and `POST /v1/text/labels` on the paired server. Sends note text and a small integer per note, nothing else. */
class LabelsClient(private val route:LabelRoute,private val clientFor:(Long)->OkHttpClient = {seconds->defaultClient(seconds,route.ownNetworkOnly)},
    /** Feature "labels", paired server, one run id per client (so per run). Null logs nothing. Labels read saved notes, never a private take. */
    private val usage:TextUsageSpec?=null) {
    private fun request(path:String)=Request.Builder().url("${route.base}$path").header("Authorization",route.authorization())
        .tag(PairedForgets.Mark::class.java,PairedForgets.Mark(route.since))
    /** Null when the server does not advertise a usable labels block. A positive answer is kept for the app session; anything else is asked again. */
    suspend fun capability():LabelsCapability? {
        val identity=identity()
        synchronized(positive) {positive[identity]}?.let {return it}
        val body=execute(clientFor(10),request("/capabilities").build())
        val block=runCatching {JsonGuard.objectValue(body).optJSONObject("labels")}.getOrNull()
        val capability=if(block==null || !block.optBoolean("enabled") || block.optString("prompt_version")!=LabelSets.PROMPT_VERSION)null
            else LabelsCapability(block.optInt("max_notes",8).coerceIn(1,8),block.optInt("max_chars",6000).coerceIn(1000,6000),CleanupBudget.parse(block))
        if(capability!=null)synchronized(positive) {positive[identity]=capability}
        return capability
    }
    /**
     * The passive check behind the card: true once the server has advertised labels (kept for the session). A "no" or a network failure is
     * remembered for ten minutes so opening Insights does not poll the server. A run uses [capability] instead, which asks again
     * unless this session has already seen the server advertise labels.
     */
    suspend fun advertised():Boolean {
        val identity=identity()
        synchronized(positive) {if(identity in positive)return true}
        val now=System.currentTimeMillis()
        synchronized(negative) {negative[identity]}?.let {if(now-it<NEGATIVE_MS)return false}
        val yes=try {capability()!=null} catch(e:CancellationException) {throw e} catch(e:Exception) {false}
        if(!yes)synchronized(negative) {negative[identity]=now}
        return yes
    }
    private fun identity()=VoiceRecordingStore.sha((route.base+route.authorization()).toByteArray())
    /**
     * `GET /v1/health` with the bearer token (no notes, no audio): true when the server says its GPU gate is free, false when it says busy,
     * and null for anything else (a redirect, 401, 404 from an older server, a body that is not JSON, a network error). Null means "cannot
     * tell", and the caller falls back to a bounded wait.
     */
    suspend fun available():Boolean? = try {
        val body=execute(clientFor(5),request("/health").build())
        when(JsonGuard.objectValue(body).optString("status")) {"available"->true;"busy"->false;else->null}
    } catch(e:CancellationException) {throw e} catch(e:Exception) {null}
    suspend fun label(notes:List<LabelRequestNote>,seconds:Long):LabelBatchResult {
        require(notes.isNotEmpty() && notes.map {it.n}.toSet().size==notes.size)
        val body=JSONObject().put("prompt_version",LabelSets.PROMPT_VERSION).put("notes",JSONArray().apply {
            notes.forEach {put(JSONObject().put("n",it.n).put("language",it.language).put("text",it.text))}
        })
        val request=request("/text/labels")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val sent=notes.map {it.n}.toSet();var result:LabelBatchResult?=null
        // The contract check runs inside the call, so an answer that breaks it is logged as failed.
        execute(clientFor(seconds),request,usage) {body->result=parse(body,sent)}
        return result!!
    }
    /** Sends through [TextCall] and turns every outcome back into the exception this class always threw. Probes pass no [usage]. */
    private suspend fun execute(client:OkHttpClient,request:Request,usage:TextUsageSpec?=null,accept:((String)->Unit)?=null):String =
        when(val r=TextCall.send(client,request,usage,MAX_BODY,8192,accept)) {
            is TextResult.Ok->r.body
            is TextResult.Http->throw LabelHttpException(r.status,outcomeOf(r.body))
            is TextResult.TooLarge->throw LabelMalformed("Response is too large")
            is TextResult.Failed->throw r.error
        }
    companion object {
        const val MAX_BODY=65_536L
        const val MAX_DEPTH=4
        const val NEGATIVE_MS=10*60_000L
        private val positive=mutableMapOf<String,LabelsCapability>()
        private val negative=mutableMapOf<String,Long>()
        fun clearCache() {synchronized(positive) {positive.clear()};synchronized(negative) {negative.clear()}}
        fun defaultClient(seconds:Long,ownNetworkOnly:Boolean=false)=TextCall.client(seconds,ownNetworkOnly)

        /** The refusal reason in the server's envelope, such as "unconfigured" or "unavailable". Empty when there is none. */
        internal fun outcomeOf(body:String):String = runCatching {
            val root=JsonGuard.objectValue(body);val message=root.optJSONObject("error")?.opt("message") ?: root.opt("detail")
            (message as? JSONObject)?.optString("outcome").orEmpty().take(40)
        }.getOrDefault("")
        /** Client side validation of a response: fenced JSON is unwrapped, the contract is enforced, labels go through [LabelValidator]. */
        fun parse(raw:String,sent:Set<Int>):LabelBatchResult {
            if(raw.length>MAX_BODY)throw LabelMalformed("Response is too large")
            val text=PostProcessor.sanitizeResponse(raw)
            val start=text.indexOf('{');val end=text.lastIndexOf('}')
            if(start<0 || end<=start)throw LabelMalformed("No JSON object")
            val json=text.substring(start,end+1)
            when(JsonGuard.problem(json,MAX_DEPTH+1)) { // the root is level 0, as on the server, so five nested containers are allowed
                JsonGuard.Problem.TOO_DEEP->throw LabelMalformed("Nested too deeply")
                JsonGuard.Problem.UNBALANCED,JsonGuard.Problem.UNSUPPORTED->throw LabelMalformed("Not JSON")
                null->Unit
            }
            val root=runCatching {JsonGuard.objectValue(json)}.getOrElse {throw LabelMalformed("Not JSON")}
            val promptVersion=root.optString("prompt_version")
            if(promptVersion.isNotEmpty() && promptVersion!=LabelSets.PROMPT_VERSION)throw LabelUnsupported()
            val array=root.optJSONArray("notes") ?: throw LabelMalformed("No notes")
            val found=HashMap<Int,JSONObject?>()
            for(i in 0 until array.length()) {
                val entry=array.optJSONObject(i) ?: throw LabelMalformed("Bad entry")
                val n=entry.opt("n") as? Int ?: throw LabelMalformed("Bad note number")
                if(n !in sent || n in found)throw LabelMalformed("Unknown or repeated note number")
                found[n]=entry
            }
            val model=dropHiddenPairs(root.optString("model").filter {!isHiddenControl(it)}).trim().take(100)
            return LabelBatchResult(sent.associateWith {n->found[n]?.let(::entry)},model)
        }
        private fun entry(e:JSONObject):ParsedLabels? {
            if(e.has("error"))return null
            val themes=e.optJSONArray("themes") ?: return null
            val raw=(0 until themes.length()).map {i->
                val t=themes.optJSONObject(i)
                (t?.optString("area")) to (t?.optString("topic"))
            }
            return ParsedLabels(LabelValidator.themes(raw),LabelValidator.tone(e.optString("tone").takeIf {!e.isNull("tone")}),LabelValidator.register(e.optString("register").takeIf {!e.isNull("register")}))
        }
    }
}
