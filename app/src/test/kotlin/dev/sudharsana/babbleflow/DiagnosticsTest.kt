package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.UUID
import javax.crypto.KeyGenerator

/** BW-005: the diagnostics file holds an allowlist of facts and nothing a user typed, said, stored or configured as a secret. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class DiagnosticsTest {
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    @get:Rule val cleanUsage = CleanUsageSinkRule()
    private val c get()=RuntimeEnvironment.getApplication()
    private val KEY="sk-live-SECRETKEY-9f8e7d6c"
    private val HOST="secret-speech.internal.example.net"
    private val URL="https://$HOST/v1/audio"
    private val TRANSCRIPT="my bank pin is four two seven one"
    private val NOTE_ID="note-id-5a1b2c3d"
    private val WORD="Zxqvtlorian"
    private val EMAIL="person@private-mail.example"
    private val PROVIDER_NAME="Grandma's Private Whisper"
    private val MODEL_ID="acme/secret-model-77"
    private val POLISH_NAME="Boardroom Polisher"
    private val DICT="Quillfeather Okonkwo"
    private val FORBIDDEN=listOf(MODEL_ID,"secret-model","Boardroom",POLISH_NAME,DICT,"Quillfeather",KEY,HOST,URL,"https://",TRANSCRIPT,"bank pin",NOTE_ID,WORD,EMAIL,PROVIDER_NAME,"Grandma","sk-","Bearer","private take words")
    private fun entry(createdAt:Long,failure:String?=null,status:Int?=null)=TranscriptEntry(
        id=NOTE_ID,createdAt=createdAt,text=TRANSCRIPT,original="$TRANSCRIPT $WORD $EMAIL",title="Title with $WORD",durationMs=41_600,model=URL,provider=PROVIDER_NAME,
        source="overlay",speechMode="remote",cleanupOutcome="partial",cleanupWarning="Cleanup failed at $URL with $KEY",
        speechSteps=listOf(SpeechStepRow(1,1,PROVIDER_NAME,URL,SpeechStepRow.FAILED,failure,status,900,0,false),SpeechStepRow(1,1,"Phone","m",SpeechStepRow.OK,null,null,1200,5000,false)))

    @Before fun setup() {runCatching {androidx.work.WorkManager.initialize(c,androidx.work.Configuration.Builder().build())};c.appPrefs().edit().clear().commit()}
    private fun seed():List<TranscriptEntry> {
        // The Keystore is absent under Robolectric, so the key is kept in plain prefs here: if the collector ever read prefs wholesale it would show.
        val p=ProviderProfile("cloud1",PROVIDER_NAME,"speech","transcription",URL,"whisper-1",allowNoKey=true)
        c.saveConnection(p,"")
        SpeechFlows.save(c,SpeechFlow(2,listOf(FlowStep(PHONE_TARGET,addedAt=0),FlowStep("cloud1",addedAt=1,model=MODEL_ID))))
        c.saveConnection(ProviderProfile("polish1",POLISH_NAME,"text","chat",URL,MODEL_ID,allowNoKey=true),"")
        PolishFlows.save(c,PolishFlow(1,true,listOf(FlowStep("polish1",addedAt=1,model=MODEL_ID))))
        Dictionary.save(c.appPrefs(),listOf(DICT,WORD))
        c.appPrefs().edit().putString("custom_instructions","Always write $WORD").putString("server_url",URL).putString("server_token",KEY).putString("api_key",KEY).commit()
        val t=Instant.parse("2026-10-30T14:37:12Z").toEpochMilli()
        return listOf(entry(t,"OFFLINE"),entry(t-3_600_000*30,"KEY_REJECTED",401),entry(t-1000,"sentence with spaces and secrets $KEY"),
            entry(t-2000).copy(cleanupOutcome="cleaned $KEY $URL",speechMode="mode $KEY $HOST"))
    }

    @Test fun `a fixture full of secrets produces a file with none of them`() {
        val text=Diagnostics.render(Diagnostics.collect(c,seed()))
        println(text)
        for(f in FORBIDDEN)assertFalse("leaked: $f",text.contains(f,ignoreCase=true))
        assertTrue(text.contains("openai_compatible"));assertTrue(text.contains("on_device"));assertTrue("polish step present",text.contains("Polish steps:\n  1. cloud"))
        assertTrue(text.contains("OFFLINE"));assertTrue(text.contains("KEY_REJECTED/401"))
        assertFalse("an unknown failure string is not copied",text.contains("sentence with spaces"))
    }

    @Test fun `the trouble section says takes without words are listed in Notes`() {
        val base=DiagnosticsInput("1",1L,35,"m","d",emptyList(),false,emptyList(),SetupChecks(true,"no",false),emptyList())
        val text=Diagnostics.render(base)
        assertTrue(text.contains("Takes without words are listed in Notes."))
        assertFalse(text.contains("Failed takes are not in history"))
    }

    @Test fun `the Google backup line is a closed phrase and absent when the build has none`() {
        val base=DiagnosticsInput("1",1L,35,"m","d",emptyList(),false,emptyList(),SetupChecks(true,"no",false),emptyList())
        assertFalse(Diagnostics.render(base).contains("Google backup"))
        val on=Diagnostics.render(base.copy(googleBackup=GoogleBackupFact(true,"daily","QUOTA")))
        assertTrue(on.contains("Google backup: on · automatic daily · last result QUOTA"))
        val off=Diagnostics.render(base.copy(googleBackup=GoogleBackupFact(false,"off",null)))
        assertTrue(off.contains("Google backup: off · automatic off · last result none"))
        // Nothing outside the closed sets gets through.
        val hostile=Diagnostics.render(base.copy(googleBackup=GoogleBackupFact(true,"me@example.com","note about my dog")))
        assertTrue(hostile.contains("Google backup: on · automatic off · last result none"));assertFalse(hostile.contains("example.com"));assertFalse(hostile.contains("dog"))
    }

    @Test fun `times are rounded to the day and lengths to the second`() {
        val fact=Diagnostics.take(entry(Instant.parse("2026-10-30T14:37:12Z").toEpochMilli()))
        assertEquals(Instant.parse("2026-10-30T00:00:00Z").toEpochMilli(),fact.dayMillis);assertEquals(42,fact.seconds)
        val text=Diagnostics.render(Diagnostics.collect(c,listOf(entry(Instant.parse("2026-10-30T14:37:12Z").toEpochMilli()))))
        assertTrue(text,text.contains("  2026-10-30  42 s"));assertFalse(text.contains("14:"));assertFalse(text.contains("T00"))
    }

    @Test fun `a deleted connection prints as removed with no route type`() {
        val input=DiagnosticsInput("1",1L,35,"m","d",listOf(RouteFact(RouteType.ON_DEVICE,null,true),RouteFact(null,"removed",true)),false,emptyList(),SetupChecks(true,"no",false),emptyList())
        val text=Diagnostics.render(input)
        assertTrue(text,text.contains("  2. removed, on\n"));assertFalse(text.contains("cloud, provider kind removed"))
    }

    @Test fun `what is written is exactly the preview, and a failed write removes the new document`() {
        val text=Diagnostics.render(Diagnostics.collect(c,seed()))
        val file=java.io.File(c.cacheDir,"diag-${UUID.randomUUID()}.txt")
        var deleted=0
        assertTrue(writeDiagnostics(c.contentResolver,android.net.Uri.fromFile(file),text,{deleted++}))
        assertArrayEquals(text.toByteArray(Charsets.UTF_8),file.readBytes());assertEquals(0,deleted)
        val bad=android.net.Uri.fromFile(java.io.File(c.cacheDir,"no-such-dir-${UUID.randomUUID()}/x.txt"))
        assertFalse(writeDiagnostics(c.contentResolver,bad,text,{deleted++}));assertEquals(1,deleted)
        file.delete()
    }

    @Test fun `only the newest twenty takes are listed and unknown sources are named other`() {
        val many=(1..30).map {entry(1_700_000_000_000+it*3_600_000L).copy(source="weird $KEY")}
        val input=Diagnostics.collect(c,many)
        assertEquals(20,input.takes.size);assertEquals(input.takes.map {it.dayMillis}.sortedDescending(),input.takes.map {it.dayMillis})
        assertEquals(Diagnostics.take(many.last()).dayMillis,input.takes.first().dayMillis)
        assertTrue(input.takes.all {it.source=="other"})
    }

    @Test fun `the setup checks report the three fixable faults`() {
        val text=Diagnostics.render(Diagnostics.collect(c,emptyList()))
        assertTrue(text.contains("MIC_PERMISSION: denied"));assertTrue(text.contains("MODEL_MISSING:"));assertTrue(text.contains("LOW_STORAGE:"));assertTrue(text.contains("  none"))
    }

    /** Runs one real take through the controller and returns the diagnostics text built from the history it left. */
    private suspend fun TestScope.takeAndExport(private:Boolean):Triple<Int,String,String> {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(c,TranscriptStore(TranscriptDatabase(c,"diag-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        var done:((CapturedAudio)->Unit)?=null
        val mic=object:StudioAudioSource {
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {}
            override fun cancel() {}
        }
        val route=StudioRoute(false,"whisper-large-v3","Fixture GPU",ServerConfig("https://speech.example","whisper-large-v3","auto",true,allowNoKey=true))
        val controller=main.own(StudioController(c,repo,{mic},StudioSpeechProcessor {_,_->StudioText("private take words")},{route},{true}))
        controller.privateSession(private);controller.start();done!!(CapturedAudio(TestPcm.speechMs(2500)));runCurrent()
        while(controller.state.value.phase==StudioPhase.PROCESSING) {delay(10);yield()}
        assertEquals("private take words",controller.state.value.text?.text)
        val entries=repo.entries()
        val text=Diagnostics.render(Diagnostics.collect(c,entries))
        controller.close()
        return Triple(entries.size,text,java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString())
    }

    @Test fun `a normal take shows its date and length, which proves the private check can fail`()=runTest(dispatcher) {
        val (count,text,today)=takeAndExport(false)
        assertEquals(1,count);assertTrue(text,text.contains("  $today  3 s"))
    }

    @Test fun `a private take leaves no date, length or entry in the file`()=runTest(dispatcher) {
        val (count,text,today)=takeAndExport(true)
        assertEquals(0,count);assertFalse(text,text.contains(today));assertFalse(text.contains("  3 s"));assertTrue(text.contains("Recent saved takes"))
    }

    @Test fun `device and version text is cleaned and every route type has a name`() {
        assertEquals("unknown",Diagnostics.safe(""));assertEquals("Pixel 8 Pro",Diagnostics.safe("Pixel 8 Pro"))
        assertEquals("SM S918B",Diagnostics.safe("SM-S918B"));assertFalse(Diagnostics.safe("a\nb\u0000$URL").contains("/"))
        assertEquals(setOf("on_device","paired_server","own_network","cloud"),RouteType.values().map {it.name.lowercase()}.toSet())
    }

    @Test fun `the usage section holds counts and latency only, no money, connection ids, names or models`() {
        UsageSinks.resetForTest()
        val log=UsageSinks.log(c);log.wipe()
        try {
            val id="conn-secret-id-77"
            fun call(status:String,failure:String?=null,latency:Long=1000)=UsageCall("run1","speech",id,"openai_compatible","CLOUD",MODEL_ID,status,latency,failure=failure,
                httpStatus=if(failure!=null)401 else null,audioMs=30_000,billedMs=30_000,costMicros=5_123_456,costSource="reported")
            log.record(call("ok",latency=900));log.record(call("ok",latency=1100));log.record(call("failed","KEY_REJECTED",200))
            log.recordPrivate(PrivateUsage(id,"speech",false,30_000,30_000,costMicros=9_999_999,costSource="reported"))
            val text=Diagnostics.render(Diagnostics.collect(c,emptyList()))
            println(text)
            assertTrue(text,text.contains("  speech via cloud: 3 calls, failures KEY_REJECTED:1, median 1000 ms, p95 1100 ms"))
            for(f in listOf(id,"secret-model","acme",MODEL_ID,"5123456","5.12","5,123","\$","9999999","9.99","reported","micros","run1"))assertFalse("leaked: $f",text.contains(f,ignoreCase=true))
            assertTrue(text.contains("private takes and calls removed by Clear history are not in it"))
        } finally {log.wipe();UsageSinks.resetForTest()}
    }

    @Test fun `usage rows with values outside the closed sets are not printed`() {
        val rows=listOf(UsageDiagnosticRow("speech","CLOUD",2,mapOf("KEY_REJECTED" to 1,"free text with $KEY" to 1),1,10,20),
            UsageDiagnosticRow("feature $KEY","CLOUD",1,emptyMap(),1,1,1),UsageDiagnosticRow("speech","route $URL",1,emptyMap(),1,1,1))
        val text=Diagnostics.render(DiagnosticsInput("1",1L,35,"m","d",emptyList(),false,emptyList(),SetupChecks(true,"no",false),emptyList(),rows))
        assertTrue(text,text.contains("speech via cloud: 2 calls, failures KEY_REJECTED:1 OTHER:1, median 10 ms, p95 20 ms"))
        assertFalse(text.contains(KEY));assertFalse(text.contains(HOST));assertEquals(1,Regex("via ").findAll(text).count())
    }
    @Test fun `the low memory exit count is a bare number in the report, and unknown where Android cannot say`() {
        fun text(n:Int?)=Diagnostics.render(DiagnosticsInput("1",1L,35,"m","d",emptyList(),false,emptyList(),SetupChecks(true,"no",false,n),emptyList()))
        assertTrue(text(3).contains("  LOW_MEMORY_EXITS: 3"));assertTrue(text(100_000).contains("LOW_MEMORY_EXITS: 999"))
        assertTrue(text(null).contains("LOW_MEMORY_EXITS: unknown"));assertFalse(text(null).contains("LOW_MEMORY_EXITS: 0"))
    }

    @Test fun `setup trouble holds the two codes as counts, with no key, address or provider`() {
        assertTrue(Diagnostics.render(Diagnostics.collect(c,emptyList())).contains("Guided setup trouble"))
        assertTrue(SetupTrouble.counts(c).isEmpty())
        SetupTrouble.record(c,SetupTrouble.PANEL_UNAVAILABLE)
        SetupTrouble.record(c,SetupTrouble.KEY_CHECK_REJECTED);SetupTrouble.record(c,SetupTrouble.KEY_CHECK_REJECTED)
        // A code outside the closed set is refused, so a key or address passed by mistake is never stored.
        SetupTrouble.record(c,KEY);SetupTrouble.record(c,URL)
        assertEquals(mapOf("PANEL_UNAVAILABLE" to 1,"KEY_CHECK_REJECTED" to 2),SetupTrouble.counts(c))
        val text=Diagnostics.render(Diagnostics.collect(c,seed()))
        assertTrue(text,text.contains("  PANEL_UNAVAILABLE: 1")&&text.contains("  KEY_CHECK_REJECTED: 2"))
        FORBIDDEN.forEach {assertFalse("leaked $it",text.contains(it,ignoreCase=true))}
        assertTrue("only the closed codes are stored",c.appPrefs().all.keys.filter {it.startsWith("setup_trouble_")}.all {it.removePrefix("setup_trouble_") in SetupTrouble.CODES})
    }

    @Test fun `the report prints only codes from the closed set`() {
        val input=Diagnostics.collect(c,emptyList()).copy(setupTrouble=mapOf("KEY_CHECK_REJECTED" to 1_000_000,KEY to 3,URL to 4))
        val text=Diagnostics.render(input)
        assertTrue(text.contains("  KEY_CHECK_REJECTED: 999"))
        assertFalse(text.contains(KEY));assertFalse(text.contains(HOST))
    }

    @Test fun `a shared note is listed as source shared whichever way it was sent, and an unknown source is still other`() {
        val shared=entry(1_700_000_000_000).copy(source=TranscriptSource.SHARED);val local=shared.copy(source=TranscriptSource.SHARED_LOCAL)
        assertEquals("shared",Diagnostics.take(shared).source);assertEquals("where the audio went is not in the report","shared",Diagnostics.take(local).source)
        assertEquals("other",Diagnostics.take(shared.copy(source="shared_somewhere_else")).source)
        val text=Diagnostics.render(Diagnostics.collect(c,listOf(local)))
        assertTrue(text,text.contains("from shared "));assertFalse(text.contains("shared_local"))
    }

    @Test fun `shared file trouble holds the closed failure codes as counts and nothing else`() {
        assertTrue(Diagnostics.render(Diagnostics.collect(c,emptyList())).contains("Shared file trouble"))
        assertTrue(ShareTrouble.counts(c).isEmpty())
        ShareTrouble.record(c,"DECODE_FAILED");ShareTrouble.record(c,"ROUTE_ALL_FAILED");ShareTrouble.record(c,"ROUTE_ALL_FAILED")
        // Anything outside the closed set is refused, so a file name, a link or words passed by mistake are never stored.
        ShareTrouble.record(c,KEY);ShareTrouble.record(c,URL);ShareTrouble.record(c,"content://media/external/audio/voice-note-7.opus")
        assertEquals(mapOf("DECODE_FAILED" to 1,"ROUTE_ALL_FAILED" to 2),ShareTrouble.counts(c))
        val text=Diagnostics.render(Diagnostics.collect(c,seed()))
        assertTrue(text,text.contains("  DECODE_FAILED: 1")&&text.contains("  ROUTE_ALL_FAILED: 2"))
        FORBIDDEN.forEach {assertFalse("leaked $it",text.contains(it,ignoreCase=true))}
        assertTrue("only the closed codes are stored",c.appPrefs().all.keys.filter {it.startsWith("share_trouble_")}.all {it.removePrefix("share_trouble_") in ShareTrouble.CODES})
    }

    @Test fun `every failure code of the design is in the closed set, and the report prints only that set`() {
        val design=listOf("SHARE_NOT_CONTENT","SHARE_OWN_AUTHORITY","SHARE_HISTORY_OFF","SHARE_QUEUE_FULL","SHARE_TOO_LARGE","SHARE_NO_SPACE","SHARE_DUPLICATE",
            "DECODE_NO_AUDIO","DECODE_HAS_VIDEO","DECODE_FAILED","DECODE_STALLED","ROUTE_NONE","ROUTE_ALL_FAILED","SERVICE_TIMEOUT")
        assertTrue(ShareTrouble.CODES.containsAll(design))
        val text=Diagnostics.render(Diagnostics.collect(c,emptyList()).copy(shareTrouble=mapOf("DECODE_FAILED" to 1_000_000,KEY to 3,URL to 4)))
        assertTrue(text.contains("  DECODE_FAILED: 999"));assertFalse(text.contains(KEY));assertFalse(text.contains(HOST))
    }

    @Test fun `a failed shared job and a refused share are counted by code when they happen`() {
        val job=ShareJob("j",ShareDestination.NO_CLOUD,"ta",1,ShareState.FAILED,failure=ShareFailure.DECODE_NO_AUDIO)
        ShareImportRuntime.changed(c,job)
        ShareImportRuntime.changed(c,job.copy(state=ShareState.RUNNING,failure=""))
        assertEquals(mapOf("DECODE_NO_AUDIO" to 1),ShareTrouble.counts(c))
        assertEquals("SHARE_TOO_LARGE",IntakeResult.TooLarge.troubleCode());assertEquals("SHARE_DUPLICATE",IntakeResult.Duplicate(null).troubleCode())
        assertEquals("",IntakeResult.Added("x").troubleCode())
        assertTrue("every refusal code is in the closed set",listOf(IntakeResult.TooLarge,IntakeResult.NoSpace,IntakeResult.Video,IntakeResult.QueueFull,IntakeResult.Failed,IntakeResult.Duplicate(null)).all {it.troubleCode() in ShareTrouble.CODES})
        assertTrue(ShareRefusal.entries.all {it.code in ShareTrouble.CODES})
    }
}
