package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Server supplied text is shown to the user, so it loses control characters, is cut to 200 characters and says where it came from. */
internal fun serverSays(text:String):String="Server says: "+dropHiddenPairs(text.filter {!isHiddenControl(it)}).trim().take(200)

/** C0 and C1 controls and the bidirectional overrides and isolates that can disguise text. */
internal fun isBasicHiddenControl(c:Char)=c<' ' || c.code in 0x7F..0x9F || c.code in 0x202A..0x202E || c.code in 0x2066..0x2069

/**
 * [isBasicHiddenControl] plus the line and paragraph separators, the zero width space, the left to right and right to left marks, the byte order mark
 * and the Arabic letter mark. The zero width joiner and non-joiner (U+200D, U+200C) stay: Tamil and other Indic scripts, Persian and emoji sequences need them.
 */
internal fun isHiddenControl(c:Char)=isBasicHiddenControl(c) || c.code == 0x2028 || c.code == 0x2029 || c.code == 0x200B || c.code == 0x200E || c.code == 0x200F || c.code == 0xFEFF || c.code == 0x061C

/** Reads at most [limit] bytes as text and fails instead of buffering more. */
internal fun ResponseBody.boundedString(limit:Long):String {
    val input=source();input.request(limit+1);check(input.buffer.size<=limit) {"Response is too large"}
    return input.readString(Charsets.UTF_8)
}

/** A server refusal that keeps the machine readable error code beside a message in plain words. */
class VoiceServerError(val code:String?,message:String,val status:Int=0):IllegalStateException(message)
/** The paired server is missing, or is not the one that holds this recording. */
class NotPairedException(message:String):IllegalStateException(message)

/** The paired server answered that it does not offer the optional recordings feature. */
class NoRecordingLibrary:IllegalStateException("Recording library is not activated on your server")

/** The sync switch was turned off while a recording was being uploaded: nothing more of it is sent. */
class SyncTurnedOff:IllegalStateException()

/** A server job that failed, or did not finish in time ([timedOut]). The message can hold the server's words, so a screen says its own sentence. */
class JobNotDone(val timedOut:Boolean,message:String):IllegalStateException(message)

/** Nothing of this take may be sent: it is marked [VoiceRecording.DISCARDED], or it is held while history is off. Not a failure and never a retry. */
class DiscardedRecording:IllegalStateException()

/** The recording is stamped with another address: another server's, or (up to 0.35.0) a speech service's. It is never sent here and nothing about it changes. */
class OtherServerRecording:IllegalStateException("This recording belongs to a different paired server")

/**
 * Counts removals of the paired server (Forget, or deleting its connection), so nothing goes on talking to it with an address and token read
 * before. A client reads [mark] BEFORE it captures them, and every request it makes carries that number: a removal that started since stops the
 * request before it is sent and cancels the ones in flight. A request already on the wire cannot be recalled.
 */
internal object PairedForgets {
    private val count=java.util.concurrent.atomic.AtomicLong()
    private val running=java.util.concurrent.atomic.AtomicInteger()
    /** The number to read before the credentials. While a removal runs it matches nothing. */
    fun mark():Long {val now=count.get();return if(running.get()>0)-1 else now}
    fun stale(since:Long)=since!=count.get()
    /** Hashes of the address and token of forgotten servers. In memory only, never stored or logged. */
    private val forgotten=java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String,Boolean>())
    private fun hash(baseUrl:String,token:String)=VoiceRecordingStore.sha((connectionOrigin(baseUrl)+"\n"+token.trim()).toByteArray())
    /** Where other services than a paired server take their key. */
    private val OTHER_KEY_HEADERS=listOf("x-api-key","x-goog-api-key","xi-api-key","api-subscription-key")
    /** Whether [request] carries a forgotten server's token to its address. For a server without a token: any request to it that carries none. */
    private fun refused(request:Request):Boolean {
        if(forgotten.isEmpty())return false
        val token=request.header("Authorization").orEmpty().substringAfter(' ',"").trim()
        if(token.isEmpty() && OTHER_KEY_HEADERS.any {request.header(it)!=null})return false
        return hash(request.url.toString(),token) in forgotten
    }
    /** The person paired this server again, saved a connection with this address and key, or asked to test it. */
    fun allow(baseUrl:String,token:String) {forgotten.remove(hash(baseUrl,token))}
    /** Test only: tests share one process and a later mock server can get an earlier one's port. Never called in the app. */
    @androidx.annotation.VisibleForTesting internal fun resetForTest() {forgotten.clear()}
    /**
     * Runs a removal of the paired server. [server] is its address and token, which are refused from here on; null when another saved connection still
     * uses both. A removal that fails refuses nothing afterwards.
     */
    fun <T> removing(server:Pair<String,String>?,block:()->T):T {
        running.incrementAndGet();count.incrementAndGet()
        val added=server?.let {hash(it.first,it.second)}?.takeIf {forgotten.add(it)}
        var done=false
        try {
            (PhoneOnly.dispatcher.runningCalls()+PhoneOnly.dispatcher.queuedCalls()).filter {it.request().tag(Mark::class.java)!=null || refused(it.request())}.forEach {it.cancel()}
            return block().also {done=true}
        } finally {
            if(!done && added!=null)forgotten.remove(added)
            count.incrementAndGet();running.decrementAndGet()
        }
    }
    /** On a request: the number its client read. */
    class Mark(val since:Long)
    /**
     * Refuses a marked request whose server was removed since, and any request that carries a forgotten server's token to it. Asked by
     * [PhoneOnly.interceptor]: before a connection is opened and again before anything is written.
     */
    fun check(request:Request) {
        val mark=request.tag(Mark::class.java)
        if((mark!=null && stale(mark.since)) || refused(request))throw java.io.IOException()
    }
}

/** Uses only the explicitly paired server. Never follows redirects with a pairing credential. */
class VoiceServerClient(private val context:Context,
    private val config:ServerConfig,private val key:String,
    /** Phone and my server only: every call, the capability probe included, needs the address to resolve to the user's own network. Built per client so the resolver in force is the one used. */
    private val ownNetworkOnly:Boolean=false,
    /** Whether a recording is a meeting's. Asked only for one that would otherwise be held ([DiscardedTakes.held]). */
    private val isMeeting:(String)->Boolean={MeetingRuntime.get(context).hasMeetingRow(it)},
    /** [PairedForgets.mark] as it was before [config] and [key] were read. */
    private val since:Long=PairedForgets.mark()) {
    /** The paired server as it is now. */
    constructor(context:Context,ownNetworkOnly:Boolean=false):this(context,PairedForgets.mark(),ownNetworkOnly)
    private constructor(context:Context,since:Long,ownNetworkOnly:Boolean):this(context,PairedServer.capture(context),since,ownNetworkOnly)
    private constructor(context:Context,pairing:Pair<ServerConfig,String>,since:Long,ownNetworkOnly:Boolean):
        this(context,pairing.first,pairing.second,ownNetworkOnly,since=since)
    private val http=if(ownNetworkOnly)TextCall.client(180,ownNetworkOnly=true) else client
    private val base=config.endpoint().removeSuffix("/audio/transcriptions")
    val serverUrl:String get()=base
    private fun request(path:String)=Request.Builder().url(base+path).header("Authorization","Bearer $key").tag(PairedForgets.Mark::class.java,PairedForgets.Mark(since))
    private suspend fun bytes(request:Request,limit:Long=1_000_000):ByteArray=withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        PhoneOnly.require()
        http.newCall(request).execute().use {response->
            if(!response.isSuccessful)throw refusal(response.code,runCatching {response.body?.boundedString(MAX_ERROR_BODY)}.getOrNull())
            val input=response.body?.source() ?: error("Empty server response")
            input.request(limit+1);check(input.buffer.size<=limit) {"Server response is too large"};input.readByteArray()
        }
    }
    /** A server refusal in plain words, from the status and, when it could be read, the error body. */
    private fun refusal(status:Int,errorBody:String?):VoiceServerError {
        var code:String?=null;var detail:String?=null
        runCatching {
            errorBody?.let {
                val j = JsonGuard.objectValue(it)
                code=j.optJSONObject("error")?.optString("code","")?.takeIf {c->c.isNotBlank()}
                val detailStr = j.optString("detail", "")
                detail=(if(detailStr.isNotBlank()) detailStr else j.optJSONObject("error")?.optString("message", "").orEmpty()).takeIf {m->m.isNotBlank()}
            }
        }
        val safe=detail?.let {serverSays(it)}
        return VoiceServerError(status=status,code=code,message=voiceErrorMessage(code,safe) ?: safe ?: when(status) {
            401->context.getString(R.string.l10n_srv_vs_repair)
            404,503->context.getString(R.string.l10n_srv_vs_needs_update)
            410->context.getString(R.string.l10n_srv_vs_deleted)
            else->context.getString(R.string.l10n_srv_vs_http)
        })
    }
    private suspend fun json(path:String,method:String="GET",data:JSONObject?=null):JSONObject {
        val builder=request(path)
        when(method) {"POST","PUT"->builder.method(method,data!!.toString().toRequestBody("application/json".toMediaType()));"DELETE"->builder.delete()}
        return JsonGuard.objectValue(String(bytes(builder.build()),Charsets.UTF_8))
    }
    suspend fun capabilities()=json("/capabilities")
    /** The record as it is now. A mark can land at any point of an upload, so this is asked again before each part is sent. */
    private fun uploadable(store:VoiceRecordingStore,id:String):VoiceRecording {
        if(!context.appPrefs().getBoolean("voice_server_sync",true))throw SyncTurnedOff()
        return store.get(id).also {if(it.status==VoiceRecording.DISCARDED || DiscardedTakes.held(context,it,isMeeting))throw DiscardedRecording()}
    }
    /** Uploads one recording. The only way audio or words reach the library on the server, so this is where [DiscardedRecording] is refused. */
    suspend fun sync(store:VoiceRecordingStore,id:String)=syncMutex.withLock {withContext(Dispatchers.IO) {
        try {
            if(!context.appPrefs().getBoolean("voice_server_sync",true))return@withContext
            // Before the first request, so a recording that stays on the phone asks the server nothing.
            uploadable(store,id).let {if(it.serverUrl.isNotBlank() && it.serverUrl!=base)throw OtherServerRecording()}
            val caps=capabilities();if(!caps.optBoolean("recording_library"))throw NoRecordingLibrary()
            val record=uploadable(store,id)
            check(record.status!="recording") {"Stop recording before syncing"}
            // Marked as this server's before the first request: a delete that reads the record while the upload is in flight must see a copy may exist.
            if(record.serverUrl.isBlank())store.modify(id) {it.copy(serverUrl=base)}
            // Read again after the server's name is on it: a mark that came first stops here, a later one sees a copy may exist.
            json("/recordings","POST",uploadable(store,id).syncJson())
            val remote=json("/recordings/$id").getJSONArray("uploaded").let {a->(0 until a.length()).map {a.getInt(it)}.toSet()}
            for(index in 0 until record.chunks) {
                currentCoroutineContext().ensureActive()
                if(index !in remote) {
                    uploadable(store,id)
                    val audio=store.read(id,"audio-$index")
                    try {
                    val digest=VoiceRecordingStore.sha(audio)
                    val ack=JsonGuard.objectValue(String(bytes(request("/recordings/$id/chunks/$index").header("X-Content-SHA256",digest)
                        .put(audio.toRequestBody("application/octet-stream".toMediaType())).build()),Charsets.UTF_8))
                    check(ack.getString("sha256")==digest) {"Server did not verify the audio segment"}
                    } finally {audio.fill(0)}
                }
                store.modify(id) {it.copy(syncedChunks=index+1,serverUrl=base,message=NO_MESSAGE)}
            }
            val completed=uploadable(store,id)
            json("/recordings","POST",completed.syncJson())
            for(index in 0 until completed.transcriptChunks) {
                uploadable(store,id)
                val text=store.read(id,"text-$index")
                bytes(request("/recordings/$id/transcript/$index").put(text.toRequestBody("application/json".toMediaType())).build())
            }
            if(completed.cleanupOutcome in setOf("cleaned","empty"))for(index in 0 until completed.cleanupParts) {
                uploadable(store,id)
                val revision=completed.cleanupRevision
                val text=store.read(id,"clean-$revision-$index")
                bytes(request("/recordings/$id/cleanup/$revision/$index").put(text.toRequestBody("text/plain; charset=utf-8".toMediaType())).build())
            }
            store.modify(id) {it.copy(serverUrl=base,message=context.getString(R.string.l10n_srv_vs_synced))}
        } catch(off:SyncTurnedOff) {
            throw off
        } catch(refused:DiscardedRecording) {
            throw refused
        } catch(elsewhere:OtherServerRecording) {
            throw elsewhere
        } catch(e:Exception) {
            if(!PairedForgets.stale(since))runCatching {store.modify(id) {it.copy(message=RecordingMessages.SYNC_PENDING)}}
            throw e
        }
    }}
    suspend fun remoteRecordings():List<VoiceRecording> {
        val records=mutableListOf<VoiceRecording>();var offset=0
        do {
            val page=json("/recordings?offset=$offset&limit=100");val data=page.getJSONArray("data")
            for(i in 0 until data.length()) {
                // A malformed or hostile entry is skipped here and would be refused again by restore().
                runCatching {VoiceRecording.parse(data.getJSONObject(i)).also {VoiceManifest.validate(it,VoiceManifest.MAX_REMOTE_CLEANUP_PARTS)}}.getOrNull()?.let {records+=it}
            }
            offset+=data.length()
            check(offset<=MAX_REMOTE_RECORDINGS) {"Server lists too many recordings"}
        } while(data.length()>0 && offset<page.getInt("total"))
        return records
    }
    /** Fetches into a staging directory, verifies it exactly as an encrypted archive restore would, and only then moves it into the store. */
    suspend fun restore(store:VoiceRecordingStore,record:VoiceRecording,wipes:Int=store.wipes,freeBytes:(File)->Long=Problems::freeBytes,
        /** [VoiceRecordingStore.deletionMark] as the run began: what was deleted since stays deleted. */
        deletions:Long=store.deletionMark())=withContext(Dispatchers.IO) {
        // A server never sets the language in this version: clear it first, so a bad value cannot fail an otherwise good restore.
        val record=record.copy(language="")
        VoiceManifest.validate(record,VoiceManifest.MAX_REMOTE_CLEANUP_PARTS)
        val existing=runCatching {store.get(record.id)}.getOrNull()
        check(existing==null || existing.sampleRate==record.sampleRate && existing.createdAt==record.createdAt) {"Local recording identity conflicts with server copy"}
        if(existing!=null && existing.status!="restoring")return@withContext
        val temporary=File(store.root.parentFile,"voice-restore-${UUID.randomUUID()}")
        val staging=store.staging(temporary)
        try {
            staging.update(record.copy(status="restoring",serverUrl=base))
            val segmentLimit=VoiceManifest.maxSegmentBytes(record.sampleRate).toLong()
            // The server says how much there is, so room is asked for before each piece and not once.
            suspend fun fetch(path:String,limit:Long):ByteArray {
                if(!Problems.hasRoom(freeBytes(store.root)))throw LowStorage(Problems.LOW_STORAGE_SAVE)
                return bytes(request("/recordings/${record.id}/$path").build(),limit)
            }
            for(index in 0 until record.chunks)staging.importMember(record.id,"audio-$index",fetch("chunks/$index",segmentLimit))
            for(index in 0 until record.transcriptChunks)staging.importMember(record.id,"text-$index",fetch("transcript/$index",VoiceManifest.MAX_TEXT_PART.toLong()))
            if(record.cleanupOutcome in setOf("cleaned","empty"))for(index in 0 until record.cleanupParts) {
                val revision=record.cleanupRevision
                staging.importMember(record.id,"clean-$revision-$index",fetch("cleanup/$revision/$index",40_000))
            }
            VoiceManifest.verifyStaged(staging,record)
            // Under the store lock, so Delete all cannot run between the question and the move.
            synchronized(store) {
                if(store.wipes!=wipes || store.deletedSince(record.id,deletions))return@withContext
                if(existing!=null)store.delete(record.id)
                store.root.mkdirs();check(File(temporary,record.id).renameTo(File(store.root,record.id))) {"Could not commit the restored recording"}
                store.update(record.copy(status="saved",syncedChunks=record.chunks,serverUrl=base,message=context.getString(R.string.l10n_srv_vs_restored)))
            }
        } finally {temporary.deleteRecursively()}
    }
    suspend fun deleteRemote(id:String) {json("/recordings/$id","DELETE")}
    suspend fun voices():List<JSONObject> {
        Distribution.requirePersonalVoice()
        return json("/voices").getJSONArray("data").let {a->(0 until a.length()).map {a.getJSONObject(it)}}
    }
    suspend fun speechEnabled()=Distribution.personalVoice && speechEnabled(capabilities())
    /** A sentence the owner must read aloud. English for both languages for now. */
    suspend fun consentChallenge(language:String="en"):ConsentChallenge {
        Distribution.requirePersonalVoice()
        return ConsentChallenge.parse(json("/voices/consent","POST",JSONObject().put("language",language)))
    }
    /** Creates the voice only after the server heard [consentWav] read the challenge sentence. */
    suspend fun approveVoice(record:VoiceRecording,start:Long,end:Long,language:String,transcript:String,challengeId:String,consentWav:ByteArray):JSONObject {
        Distribution.requirePersonalVoice()
        return json("/voices","POST",JSONObject()
        .put("recording_id",record.id).put("name","My ${TranscriptionLanguages.displayName(language,java.util.Locale.ENGLISH)} voice")
        .put("start_ms",start).put("end_ms",end).put("language",language).put("transcript",transcript)
        .put("challenge_id",challengeId).put("consent_audio",java.util.Base64.getEncoder().encodeToString(consentWav)))
    }
    suspend fun deleteVoice(id:String) {
        Distribution.requirePersonalVoice()
        json("/voices/$id","DELETE")
    }
    suspend fun submit(task:String,text:String,language:String="auto",voiceId:String="",style:String="clean",id:String=UUID.randomUUID().toString()):JSONObject {
        if(task=="speech")Distribution.requirePersonalVoice()
        return json("/jobs","POST",JSONObject().put("id",id).put("task",task).put("text",text).put("language",language).put("voice_id",voiceId).put("style",style))
    }
    suspend fun job(id:String)=json("/jobs/$id")
    suspend fun cancel(id:String)=json("/jobs/$id","DELETE")
    suspend fun waitForJob(id:String,onStatus:(String)->Unit={}):JSONObject {
        val deadline=System.nanoTime()+MAX_JOB_WAIT_S*1_000_000_000L
        while(true) {
            if(System.nanoTime()>=deadline)throw JobNotDone(true,"The server did not finish within 30 minutes")
            val state=job(id);onStatus(state.getString("status"))
            when(state.getString("status")) {
                "complete"->return state
                "failed","interrupted","cancelled"->throw JobNotDone(false,serverSays(state.optString("error","Processing did not complete")))
            }
            delay(1000)
        }
    }
    /** Sent through [TextCall] and logged (time only, as for every paired call). [privateTake] adds to the usage totals only. */
    suspend fun rewrite(text:String,style:String,format:String="note",instructions:String="",privateTake:Boolean,callSeconds:Long=RewriteCapability.BASE_SECONDS,targetLanguage:String?=null,feature:String="rewrite"):String {
        val data=JSONObject().put("text",text).put("style",style).put("format",format).put("instructions",instructions).apply {targetLanguage?.let {put("target_language",it)}}
        val request=request("/text/rewrites").method("POST",data.toString().toRequestBody("application/json".toMediaType())).build()
        val usage=runCatching {TextUsage.paired(context,feature,privateTake)}.getOrNull()
        var rewritten=""
        // Phone and my server only: the address must resolve to the user's own network. Built per call (a rare path) so the resolver in force is the one used.
        val chosen=if(ownNetworkOnly)TextCall.client(180,ownNetworkOnly=true) else textClient
        val sender=if(callSeconds>RewriteCapability.BASE_SECONDS)chosen.newBuilder().callTimeout(callSeconds,TimeUnit.SECONDS).build() else chosen
        return when(val r=TextCall.send(sender,request,usage,maxBody=1_000_000,maxErrorBody=MAX_ERROR_BODY) {body->rewritten=JsonGuard.objectValue(body).getString("text")}) {
            is TextResult.Ok->rewritten
            is TextResult.Http->throw refusal(r.status,r.body.takeUnless {r.bodyLost})
            is TextResult.TooLarge->error("Server response is too large")
            is TextResult.Failed->throw r.error
        }
    }
    suspend fun downloadSpeech(id:String):VoiceRecording=withContext(Dispatchers.IO) {
        Distribution.requirePersonalVoice()
        val encryptedOutput=VoiceRecordingStore(File(context.noBackupFilesDir,"generated-speech"),AesHistoryCipher.android())
        val done=job(id);check(done.getString("status")=="complete") {"Speech is not ready"}
        val existing=runCatching {encryptedOutput.get(id)}.getOrNull()
        if(existing?.status=="synthetic")return@withContext existing
        PhoneOnly.require()
        http.newCall(request("/jobs/$id/audio").build()).execute().use {response->
            check(response.isSuccessful) {"Could not download generated speech"}
            response.body!!.byteStream().use {input->
                val (rate,expected)=readWavHeader(input)
                require(expected in 0..MAX_SPEECH_BYTES) {"Generated audio is too large"}
                // Cancelled while the answer was on its way (the job or everything was deleted): nothing is touched.
                currentCoroutineContext().ensureActive()
                if(runCatching {encryptedOutput.get(id)}.isSuccess)encryptedOutput.delete(id)
                encryptedOutput.create(id,rate)
                var whole=false
                try {
                    val buffer=ByteArray(rate*2*5);var received=0L
                    while(true) {
                        currentCoroutineContext().ensureActive();val n=input.readVoiceBlock(buffer);if(n==0)break
                        require(n%2==0 && received+n<=expected) {"Invalid generated audio"}
                        encryptedOutput.append(id,buffer.copyOf(n));received+=n
                    }
                    check(received==expected) {"Generated audio download was interrupted; retry download"}
                    encryptedOutput.modify(id) {it.copy(status="synthetic",message=context.getString(R.string.l10n_srv_vs_generated))}
                    whole=true
                } finally {if(!whole)runCatching {encryptedOutput.delete(id)}}
            }
        }
        encryptedOutput.get(id)
    }
    companion object {
        private val syncMutex=Mutex()
        /** Runs [block] while no upload or other drain runs, so a delete never races a sync of the same recording. */
        internal suspend fun <T> withSyncLock(block:suspend ()->T):T=syncMutex.withLock {block()}
        const val MAX_REMOTE_RECORDINGS=10_000
        const val MAX_ERROR_BODY=64L*1024
        const val MAX_JOB_WAIT_S=30*60L
        const val MAX_SPEECH_BYTES=200L*1024*1024
        private val client=OkHttpClient.Builder().privateHttpOnly().sendBodyOnce().followRedirects(false).followSslRedirects(false).callTimeout(180,TimeUnit.SECONDS).build()
        /** Text requests (rewrite) go through [TextCall]'s builder, with the same rules and the same 180 s call timeout. */
        internal val textClient by lazy {TextCall.client(180)}
    }
}

/** Deletion survives offline periods, keeps its original server identity, and is excluded from exports. */
object VoiceDeletionQueue {
    /** Held while an entry is written or removed, and by a removal of the server until its token is gone. Never during a request. */
    internal val lock=Any()
    private fun store(c:Context)=VoiceRecordingStore(File(c.noBackupFilesDir,"voice-deletions"),AesHistoryCipher.android())
    /** Throws [NotPairedException] when the paired server is missing or is not the one that holds [record]. */
    fun enqueue(c:Context,record:VoiceRecording)=enqueue(c,record,store(c))
    /** The recordings whose server copy is queued for deletion. A restore never brings these back. */
    fun queuedIds(c:Context):Set<String> = queuedIds(store(c))
    internal fun queuedIds(queue:VoiceRecordingStore):Set<String> = queue.root.listFiles().orEmpty().filter {it.isDirectory}.map {it.name}.toSet()
    /** Whether a delete waits only for Sync now: it has an address [UnattendedSync] does not allow and its server was not forgotten. */
    internal fun heldForTap(c:Context):Boolean {
        val queue=store(c)
        return queuedIds(queue).any {id->
            val j=entry(queue,id) ?: return@any false
            val server=j.optString("server")
            !j.optBoolean("forgotten") && server.isNotBlank() && !UnattendedSync.allows(server)
        }
    }
    /** [remote] without what is queued for server delete. */
    internal fun restorable(remote:List<VoiceRecording>,queued:Set<String>):List<VoiceRecording> = remote.filter {it.id !in queued}
    internal fun enqueue(c:Context,record:VoiceRecording,queue:VoiceRecordingStore) {
        // From the capture to the write: a Forget in between would otherwise not see this token.
        synchronized(lock) {
            val (server,serverKey)=try {PairedServer.capture(c)} catch(cancelled:kotlinx.coroutines.CancellationException) {throw cancelled} catch(_:Exception) {throw NotPairedException("Pair your GPU server first")}
            val endpoint=server.endpoint().removeSuffix("/audio/transcriptions")
            if(!(record.serverUrl.isBlank() || record.serverUrl==endpoint))throw NotPairedException("Pair with this recording’s original server before deleting its remote copy")
            val payload=JSONObject().put("id",record.id).put("server",server.baseUrl).put("key",serverKey).put("http",server.allowHttp)
            queue.importMember(record.id,"manifest",payload.toString().toByteArray())
        }
        VoiceSyncWorker.schedule(c)
    }
    /**
     * The paired server is being removed, and only one can be paired: every entry is rewritten without its token and marked forgotten. The id and the
     * address stay, so a restore still leaves these recordings out. An entry that cannot be read keeps its id only. Nothing else stays in an entry's
     * folder. Throws when an entry cannot be rewritten.
     */
    fun forget(c:Context)=forget(store(c))
    private fun entry(queue:VoiceRecordingStore,id:String)=runCatching {JsonGuard.objectValue(String(queue.read(id,"manifest")))}.getOrNull()
    /** [overwriteUnreadable] is only for a Forget the person asked for: elsewhere an entry that cannot be read now waits for a later pass. */
    internal fun forget(queue:VoiceRecordingStore,overwriteUnreadable:Boolean=true):Unit = synchronized(lock) {
        for(id in queuedIds(queue)) {
            // Read twice: a read can fail once, and what is overwritten loses its address.
            val j=entry(queue,id) ?: entry(queue,id)
            if(j==null && !overwriteUnreadable)continue
            if(j==null || !j.optBoolean("forgotten") || j.optString("key").isNotEmpty()) {
                val entry=j ?: JSONObject().put("id",id).put("server","").put("http",false)
                queue.importMember(id,"manifest",entry.put("key","").put("forgotten",true).toString().toByteArray())
            }
            File(queue.root,id).listFiles().orEmpty().filter {it.name!="manifest"}.forEach {check(it.delete())}
        }
    }
    /** Entries of a server removed before removal cleaned them: with no server paired, none keeps its token. */
    fun forgetIfUnpaired(c:Context) = synchronized(lock) {
        if(queuedIds(c).isNotEmpty() && Connections.get(c,PAIRED_SERVER_ID)==null)forget(store(c),overwriteUnreadable=false)
    }
    /**
     * Runs while no upload runs. A 410 means the server has no copy left. A 404 means that only from a server that says it has the recording library:
     * otherwise the route itself may be missing, so the entry stays. A forgotten entry waits, with no request, until its server is paired again.
     * Unless the person is [acting] (Sync now), an entry whose own address [UnattendedSync] does not allow waits too, and is not unfinished work.
     */
    suspend fun drain(c:Context,acting:Boolean=false):Boolean=withContext(Dispatchers.IO) {
        // Before anything else: if this cannot be done, nothing is sent.
        if(runCatching {forgetIfUnpaired(c)}.isFailure)false
        // With no server paired nothing is sent. An entry that could not be read is cleaned on a later pass.
        else if(Connections.get(c,PAIRED_SERVER_ID)==null)queuedIds(c).all {entry(store(c),it)?.optBoolean("forgotten")==true}
        else drain(c,store(c),acting)
    }
    internal suspend fun drain(c:Context,queue:VoiceRecordingStore,acting:Boolean=false):Boolean {
        // Paused, not dropped: the queue stays as it is and runs when the switch goes off.
        if(PhoneOnly.isOn(c))return false
        return VoiceServerClient.withSyncLock {
            var completed=true
            // Whether a server has the recording library, asked at most once per pass.
            val library=HashMap<String,Boolean>()
            for(file in queue.root.listFiles().orEmpty().filter {it.isDirectory}) {
                try {
                    // The count and who is paired are read before the entry, so a Forget in between stops the request.
                    val since=PairedForgets.mark()
                    val current=runCatching {PairedServer.capture(c)}.getOrNull()
                    val s=queue;val j=JsonGuard.objectValue(String(s.read(file.name,"manifest")))
                    // By the address this entry is for, whatever is paired now.
                    if(!acting && !UnattendedSync.allows(j.getString("server")))continue
                    val original=ServerConfig(j.getString("server"),allowHttp=j.getBoolean("http"))
                    val same=current!=null && runCatching {current.first.endpoint()==original.endpoint()}.getOrDefault(false)
                    // Not unfinished work: nothing can be done until the person pairs that server again.
                    if(j.optBoolean("forgotten") && !same)continue
                    val key=if(same)current!!.second else j.getString("key")
                    val client=VoiceServerClient(c,original,key,since=since)
                    try {client.deleteRemote(file.name)}
                    catch(e:VoiceServerError) {
                        if(e.status!=410) {
                            if(e.status!=404)throw e
                            val asked=original.endpoint()+"\n"+key
                            val has=library[asked] ?: try {client.capabilities().optBoolean("recording_library")}
                                catch(cancelled:kotlinx.coroutines.CancellationException) {throw cancelled}
                                catch(_:Exception) {false}
                            library[asked]=has
                            if(!has)throw e
                        }
                    }
                    synchronized(lock) {s.delete(file.name)}
                } catch(cancelled:kotlinx.coroutines.CancellationException) {throw cancelled}
                catch(_:Exception) {completed=false}
            }
            completed
        }
    }
}

/**
 * What the paired server's `rewrite` capability block lists under `formats`, read when a note action is drawn and again before a send.
 * An answer is kept for a minute. An empty set means the server answered but lists none (an older server); null means it did not answer.
 */
object RewriteCapability {
    const val TTL_MS=60_000L
    /** The call limit when the server does not say how long a cold start takes. A warm 12B model answers in 31 to 37 s. */
    const val BASE_SECONDS=180L
    class Answer(val formats:Set<String>,val startupSeconds:Double?,val languages:Set<String> = emptySet())
    private val cache=java.util.concurrent.ConcurrentHashMap<String,Pair<Long,Answer>>()
    /** A seam for tests that serve their own clock. */
    internal var now:()->Long={System.currentTimeMillis()}
    internal fun parse(capabilities:JSONObject):Set<String> {
        val list=capabilities.optJSONObject("rewrite")?.optJSONArray("formats") ?: return emptySet()
        return (0 until list.length()).mapNotNull {list.optString(it).takeIf {s->s.isNotBlank()}}.toSet()
    }
    /** The codes the server lists under `rewrite.polished_in_languages` for the polished_in format. */
    internal fun parseLanguages(capabilities:JSONObject):Set<String> {
        val list=capabilities.optJSONObject("rewrite")?.optJSONArray("polished_in_languages") ?: return emptySet()
        return (0 until list.length()).mapNotNull {list.optString(it).takeIf {s->s.isNotBlank()}}.toSet()
    }
    /** The server's cold start budget (its `cleanup.startup_seconds`, at most 10 minutes), when it states one. */
    internal fun startup(capabilities:JSONObject):Double? =
        capabilities.optJSONObject("cleanup")?.optDouble("startup_seconds",Double.NaN)?.takeIf {it.isFinite() && it>0}?.coerceAtMost(600.0)
    /** The whole call may take the base time plus the server's cold start: never less than [BASE_SECONDS]. */
    internal fun callSeconds(startupSeconds:Double?)=BASE_SECONDS+Math.ceil(startupSeconds ?: 0.0).toLong()
    fun clearCache() {cache.clear()}
    private suspend fun answer(c:Context):Answer? {
        val since=PairedForgets.mark()
        val (config,key)=runCatching {PairedServer.capture(c)}.getOrNull() ?: return null
        // The paired server is trusted at any address under "Phone and my server only", so the capability probe is not limited to the own network.
        val own=false
        val id=config.endpoint()
        cache[id]?.takeIf {now()-it.first<TTL_MS}?.let {return it.second}
        return try {
            val caps=VoiceServerClient(c,config,key,own,since=since).capabilities()
            Answer(parse(caps),startup(caps),parseLanguages(caps)).also {cache[id]=now() to it}
        } catch(cancelled:kotlinx.coroutines.CancellationException) {throw cancelled} catch(_:Exception) {null}
    }
    suspend fun formats(c:Context):Set<String>? = answer(c)?.formats
    /** The languages the server can write a polished version in, or null when it did not answer. */
    suspend fun languages(c:Context):Set<String>? = answer(c)?.languages
    /** The call limit for a paired rewrite, from the server's own cold start budget. */
    suspend fun callSeconds(c:Context):Long = callSeconds(answer(c)?.startupSeconds)
    /** The same from the last answer this phone heard, however old, and never from the network: a rewrite adds no request of its own. */
    fun callSecondsKnown(c:Context):Long {
        val id=runCatching {PairedServer.capture(c).first.endpoint()}.getOrNull() ?: return BASE_SECONDS
        return callSeconds(cache[id]?.second?.startupSeconds)
    }
}
