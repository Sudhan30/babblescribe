package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class SpeechFlowTest {
    private val c get()=RuntimeEnvironment.getApplication()
    private val p get()=c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private fun speech(id:String,name:String=id,noKey:Boolean=true)=ProviderProfile(id,name,"speech","transcription","https://$id.example.com","model-$id",allowNoKey=noKey)
    private fun text(id:String)=ProviderProfile(id,id,"text","chat","https://$id.example.com/v1","model-$id",allowNoKey=true)
    private fun targets(flow:SpeechFlow)=flow.steps.map {it.target}

    private fun step(target:String,model:String="model-$target",addedAt:Long=1)=FlowStep(target,addedAt=addedAt,model=model)
    private fun flow(vararg steps:FlowStep)=SpeechFlow(2,steps.toList())
    private fun saveFlow(vararg steps:FlowStep)=SpeechFlows.save(c,flow(*steps))

    @Before fun reset() {awaitStartupStamp(c);p.edit().clear().putBoolean("provider_profiles_migrated",true).commit()}

    @Test fun `a fresh install keeps audio on the phone`() {
        assertEquals(listOf(PHONE_TARGET),targets(SpeechFlows.load(c)))
        assertEquals(2,p.getInt(RoutingMigration.VERSION_KEY,0))
    }
    @Test fun `an old install is migrated lazily by the first load, with the model on the step`() {
        c.getSharedPreferences(Prefs.FILE,Context.MODE_PRIVATE).edit().clear().putBoolean("provider_profiles_migrated",true)
            .putString("provider_profiles",org.json.JSONArray().put(speech("a").copy(language="ta").json()).toString())
            .putBoolean("use_local",false).putString("selected_speech_profile","a").commit()
        val flow=SpeechFlows.load(c)
        assertEquals(listOf("a"),targets(flow));assertEquals("model-a",flow.steps[0].model);assertEquals("ta",flow.steps[0].language)
        assertTrue(flow.steps[0].addedAt>0);assertEquals(2,flow.version)
    }
    @Test fun `migration is stored once so the consent time is stable`() {
        p.edit().putString("provider_profiles",org.json.JSONArray().put(speech("a").json()).toString()).putBoolean("use_local",false).putString("selected_speech_profile","a").commit()
        val first=SpeechFlows.load(c)
        Thread.sleep(5)
        assertEquals(first,SpeechFlows.load(c))
        assertTrue(p.contains(SpeechFlows.KEY))
    }
    @Test fun `resolve captures a keyless connection and refuses one that needs a key`() {
        // The Android Keystore is absent under Robolectric, so a stored key cannot be seeded here; the fingerprint test covers key hashing.
        c.saveConnection(speech("open"),"")
        saveFlow(step("open"))
        val steps=SpeechFlows.resolve(c,SpeechFlows.load(c))
        assertEquals(listOf("open"),steps.map {it.step.target});assertEquals("model-open",steps[0].model);assertEquals("open",steps[0].name)
        val needsKey=speech("closed",noKey=false).toConnection()
        RoutingMigration.ensure(c)
        p.edit().putString(Connections.KEY,Connection.encode(listOf(needsKey))).putString(SpeechFlows.KEY,flow(step("closed")).json(2).toString()).commit()
        assertEquals("Enter an API key, or explicitly allow a keyless local server",assertThrows(IllegalArgumentException::class.java) {SpeechFlows.resolve(c,SpeechFlows.load(c))}.message)
    }
    @Test fun `an empty flow resolves to today's error`() {
        RoutingMigration.ensure(c)
        p.edit().putString(SpeechFlows.KEY,flow().json(2).toString()).commit()
        assertEquals("Choose a speech connection in Connections",assertThrows(IllegalStateException::class.java) {SpeechFlows.resolve(c,SpeechFlows.load(c))}.message)
    }
    @Test fun `a step runs its own model and language on its connection`() {
        c.saveConnection(speech("a"),"")
        val route=SpeechFlows.routeStep(c,FlowStep("a",addedAt=1,model="whisper-xl",language="ta"),Connections.all(c))
        assertEquals("whisper-xl",route.model);assertEquals("a",route.name)
        assertEquals("https://a.example.com/v1/audio/transcriptions",route.server!!.endpoint());assertEquals("ta",route.server!!.language)
        assertTrue(JSONObject(route.profileJson).let {it.getString("model")=="whisper-xl" && it.getString("language")=="ta" && it.getString("id")=="a"})
    }
    @Test fun `the paired server with no step model runs the server default`() {
        c.saveConnection(speech(PAIRED_SERVER_ID,"Paired"),"")
        val route=SpeechFlows.routeStep(c,FlowStep(PAIRED_SERVER_ID,addedAt=1),Connections.all(c))
        assertEquals(PAIRED_DEFAULT_MODEL,route.model)
    }
    @Test fun `one connection can hold two steps with different models`() {
        c.saveConnection(speech("a"),"")
        saveFlow(step("a","m1").copy(id="s-1"),step("a","m2").copy(id="s-2"))
        val steps=SpeechFlows.resolve(c,SpeechFlows.load(c))
        assertEquals(listOf("m1","m2"),steps.map {it.model});assertEquals(listOf("a","a"),steps.map {it.name})
        assertNotEquals(steps[0].profileJson,steps[1].profileJson)
        assertEquals("m1",p.getString("server_model",null)) // the mirror follows the first step
    }
    @Test fun `the same connection model and language cannot appear twice`() {
        c.saveConnection(speech("a"),"")
        assertThrows(IllegalArgumentException::class.java) {saveFlow(step("a","m").copy(id="s-1"),step("a","m").copy(id="s-2"))}
        saveFlow(step("a","m").copy(id="s-1"),step("a","m").copy(id="s-2",language="ta"))
        assertEquals(2,SpeechFlows.load(c).steps.size)
    }
    @Test fun `updateStep changes only the model and language of that step`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("b"),"")
        saveFlow(step("a","m1").copy(id="s-1"),step("a","m2").copy(id="s-2"),step("b").copy(enabled=false))
        val before=SpeechFlows.load(c)
        SpeechFlows.updateStep(c,"s-2","m3","en")
        val after=SpeechFlows.load(c)
        assertEquals(before.steps[0],after.steps[0]);assertEquals(before.steps[2],after.steps[2])
        assertEquals(before.steps[1].copy(model="m3",language="en"),after.steps[1])
        assertEquals(before.steps[1].addedAt,after.steps[1].addedAt) // no new consent
        assertThrows(IllegalArgumentException::class.java) {SpeechFlows.updateStep(c,"ghost","x","auto")}
        assertThrows(IllegalArgumentException::class.java) {SpeechFlows.updateStep(c,"s-2","","auto")}
    }
    @Test fun `addToFlow adds a model once, moves a repeat to the end and re-consents only the held step it names, in place`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("b"),"")
        saveFlow(step("a","m1").copy(id="s-1"),step("b").copy(id="s-b"))
        SpeechFlows.addToFlow(c,"a","m2",now=50)
        assertEquals(listOf("a" to "m1","b" to "model-b","a" to "m2"),SpeechFlows.load(c).steps.map {it.target to it.model})
        SpeechFlows.addToFlow(c,"a","m1",now=60)
        assertEquals(listOf("b" to "model-b","a" to "m2","a" to "m1"),SpeechFlows.load(c).steps.map {it.target to it.model})
        SpeechFlows.hold(c,"a")
        assertEquals(listOf(false,true,true),SpeechFlows.load(c).steps.map {it.held})
        SpeechFlows.addToFlow(c,"a","m2",now=70)
        val steps=SpeechFlows.load(c).steps
        assertEquals(listOf("b","a","a"),steps.map {it.target});assertEquals("only the step that was confirmed is released",listOf(false,false,true),steps.map {it.held});assertEquals(listOf(1L,70L,60L),steps.map {it.addedAt})
    }
    @Test fun `a legacy writer no longer changes the flow`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("b"),"")
        c.activateSpeech(speech("a"))
        p.edit().putBoolean("use_local",true).putString("selected_speech_profile","b").commit()
        assertEquals(listOf("a"),targets(SpeechFlows.load(c)))
    }
    @Test fun `nothing writes the version 1 flow again`() {
        c.saveConnection(speech("a"),"")
        p.edit().putString(SpeechFlows.LEGACY_KEY,"stale").commit()
        c.activateSpeech(speech("a"));SpeechFlows.hold(c,"a")
        assertEquals("stale",p.getString(SpeechFlows.LEGACY_KEY,null))
    }

    // Validation: one writer.
    @Test fun `save rejects duplicates, no enabled step, missing and non speech connections, blank models and cloud steps without addedAt`() {
        c.saveConnection(speech("a"),"");c.saveConnection(text("t").copy(protocol="anthropic"),"")
        fun rejects(vararg steps:FlowStep) = assertThrows(IllegalArgumentException::class.java) {SpeechFlows.save(c,SpeechFlow(2,steps.toList()))}
        rejects(step("a").copy(id="x"),step("a").copy(id="y"))
        rejects(step("a"),step("a"))
        rejects()
        rejects(step("a").copy(enabled=false))
        rejects(step("ghost"))
        rejects(step("t").copy(id="z"))
        rejects(step("a",addedAt=0))
        rejects(step("a",model=""))
        val stored=p.getString(SpeechFlows.KEY,null)
        saveFlow(step("a"),FlowStep(PHONE_TARGET,addedAt=0))
        assertEquals(listOf("a",PHONE_TARGET),targets(SpeechFlows.load(c)))
        assertNotEquals(stored,p.getString(SpeechFlows.KEY,null))
    }
    @Test fun `a rejected save changes nothing`() {
        c.saveConnection(speech("a"),"")
        saveFlow(step("a"))
        val before=p.all.toMap()
        assertThrows(IllegalArgumentException::class.java) {saveFlow(step("a"),step("ghost"))}
        assertEquals(before,p.all.toMap())
    }
    @Test fun `save mirrors step zero into the legacy keys`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("b"),"")
        saveFlow(step("b"),step("a"))
        assertEquals("b",p.getString("selected_speech_profile",null));assertFalse(p.getBoolean("use_local",true))
        assertEquals("https://b.example.com",p.getString("server_url",null));assertEquals("model-b",p.getString("server_model",null))
        saveFlow(FlowStep(PHONE_TARGET,addedAt=0),step("a"))
        assertTrue(p.getBoolean("use_local",false));assertNull(p.getString("selected_speech_profile",null))
    }
    @Test fun `flow json round trips every field`() {
        val flow=SpeechFlow(steps = listOf(FlowStep("a",enabled=false,skipInPrivate=true,languages=setOf("ta","en"),addedAt=42),FlowStep(PHONE_TARGET,addedAt=0)),onEmpty=OnEmpty.TRY_NEXT,cloudAllowed=false)
        assertEquals(flow,SpeechFlow.fromJson(JSONObject(flow.json().toString())))
    }

    // Last resort rule.
    @Test fun `last resort rule`() {
        val one=SpeechFlow(steps = listOf(FlowStep("a",addedAt=1)))
        val two=SpeechFlow(steps = listOf(FlowStep("a",addedAt=1),FlowStep("b",addedAt=1)))
        assertEquals(one,withLastResort(one,true))
        assertEquals(listOf("a","b",PHONE_TARGET),targets(withLastResort(two,true)))
        assertEquals(PHONE_TARGET,withLastResort(two,true).steps.last().target)
        val withPhone=two.copy(steps = two.steps+FlowStep(PHONE_TARGET,addedAt=0))
        assertEquals(withPhone,withLastResort(withPhone,true))
        val phoneFirst=two.copy(steps = listOf(FlowStep(PHONE_TARGET,addedAt=0))+two.steps)
        assertEquals(phoneFirst,withLastResort(phoneFirst,true))
        assertEquals(two,withLastResort(two,false))
    }

    // Keeping the flow in sync with the single selection.
    @Test fun `selecting a connection makes a one step flow and keeps consent when it was already a step`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("b"),"")
        c.activateSpeech(speech("a"))
        val first=SpeechFlows.load(c).steps.single()
        assertEquals("a",first.target)
        SpeechFlows.save(c,flow(first,step("b",addedAt=7)))
        c.activateSpeech(speech("a"))
        assertEquals(listOf(first),SpeechFlows.load(c).steps)
        c.activateSpeech(null)
        assertEquals(listOf(PHONE_TARGET),targets(SpeechFlows.load(c)));assertTrue(p.getBoolean("use_local",false))
    }
    @Test fun `removing a connection drops its steps, hands the mirror to the next step or falls back to the phone`() {
        val a=speech("a");val b=speech("b")
        c.saveConnection(a,"");c.saveConnection(b,"")
        saveFlow(step("a"),step("b"))
        c.removeConnection(a)
        assertEquals(listOf("b"),targets(SpeechFlows.load(c)));assertEquals("b",p.getString("selected_speech_profile",null));assertEquals("https://b.example.com",p.getString("server_url",null))
        c.removeConnection(b)
        assertEquals(listOf(PHONE_TARGET),targets(SpeechFlows.load(c)));assertTrue(p.getBoolean("use_local",false));assertNull(p.getString("server_url",null))
    }
    @Test fun `removing a connection outside the flow leaves the flow alone`() {
        c.saveConnection(speech("a"),"");c.saveConnection(speech("idle"),"")
        c.activateSpeech(speech("a"))
        val before=p.getString(SpeechFlows.KEY,null)
        c.removeConnection(speech("idle"))
        assertEquals(before,p.getString(SpeechFlows.KEY,null))
    }
    @Test fun `connectionUsage reports audio for every step in the flow, switched off or not`() {
        val a=speech("a");val b=speech("b");val off=speech("off")
        listOf(a,b,off).forEach {c.saveConnection(it,"")}
        saveFlow(step("a"),step("b"),step("off").copy(enabled=false))
        val routing=ConnectionRouting.load(c)
        assertEquals(listOf("audio"),connectionUsage(a.toConnection(),routing));assertEquals(listOf("audio"),connectionUsage(b.toConnection(),routing));assertEquals(listOf("audio"),connectionUsage(off.toConnection(),routing))
        assertTrue(Connections.unused(c).isEmpty())
    }

    // Nothing may send audio to a profile the user did not select.
    @Test fun `a one step flow never reaches another stored speech profile`() = runBlocking {
        MockWebServer().use {chosen->MockWebServer().use {other->
            chosen.enqueue(MockResponse().setResponseCode(500));chosen.start();other.enqueue(MockResponse().setBody("""{"text":"leaked"}"""));other.start()
            fun profile(id:String,s:MockWebServer)=ProviderProfile(id,id,"speech","transcription",s.url("/v1").toString(),"m",allowHttp=true,allowNoKey=true)
            c.saveConnection(profile("chosen",chosen),"");c.saveConnection(profile("other",other),"")
            c.activateSpeech(profile("chosen",chosen))
            val route=StudioRoute.capture(c)
            assertEquals(listOf("chosen"),route.steps.map {it.step.target})
            val failure=runCatching {RoutedSpeech(c).transcribe(CapturedAudio(ByteArray(32000) {if(it%2==0)0 else 8}),route)}.exceptionOrNull()
            assertNotNull(failure);assertEquals(1,chosen.requestCount);assertEquals(0,other.requestCount)
        }}
    }
    @Test fun `the phone last resort is the only step ever appended and it stays on the device`() {
        val two=SpeechFlow(steps = listOf(FlowStep("a",addedAt=1),FlowStep("b",addedAt=1)))
        val appended=withLastResort(two,true).steps.drop(2)
        assertEquals(listOf(PHONE_TARGET),appended.map {it.target})
        assertEquals(EngineNetwork.NONE,PhoneEngine(c,"m").caps.network)
    }

    // Retry identity.
    @Test fun `fingerprint changes with the flow, the profile or the key and never holds the key`() {
        val engine=FakeEngine()
        fun step(profileJson:String="{\"id\":\"a\"}",key:String="sk-FIXTURE-KEY") = RouteStep(FlowStep("a",addedAt=1),"A","m",engine,key=key,profileJson=profileJson)
        val flow=SpeechFlow(steps = listOf(FlowStep("a",addedAt=1)))
        val salt=FlowFingerprint.salt(p)
        assertArrayEquals(salt,FlowFingerprint.salt(p))
        assertNotEquals(base0(salt),base0(ByteArray(32)))
        val base=FlowFingerprint.of(flow,listOf(step()),salt)
        assertEquals(base,FlowFingerprint.of(flow,listOf(step()),salt))
        assertNotEquals(base,FlowFingerprint.of(flow,listOf(step(key="sk-OTHER")),salt))
        assertNotEquals(base,FlowFingerprint.of(flow,listOf(step(profileJson="{\"id\":\"a\",\"model\":\"x\"}")),salt))
        assertNotEquals(base,FlowFingerprint.of(flow.copy(cloudAllowed=false),listOf(step()),salt))
        assertNotEquals(base,FlowFingerprint.of(flow.copy(steps = flow.steps+FlowStep(PHONE_TARGET,addedAt=0)),listOf(step()),salt))
        assertFalse(base.contains("sk-FIXTURE-KEY"))
    }

    private fun base0(salt:ByteArray)=FlowFingerprint.of(SpeechFlow(steps = listOf(FlowStep("a",addedAt=1))),listOf(RouteStep(FlowStep("a",addedAt=1),"A","m",FakeEngine(),key="sk-FIXTURE-KEY",profileJson="{}")),salt)

    @Test fun `last resort ignores disabled steps`() {
        val flow=SpeechFlow(steps = listOf(FlowStep("a",addedAt=1),FlowStep("b",enabled=false,addedAt=1)))
        assertEquals(flow,withLastResort(flow,true))
    }
    @Test fun `a step that cannot resolve is traced as skipped for setup and the next step runs`() {
        RoutingMigration.ensure(c)
        p.edit().putString(Connections.KEY,Connection.encode(listOf(speech("a",noKey=false).toConnection(),speech("b").toConnection()))).commit()
        val run=FlowRun()
        val steps=SpeechFlows.resolve(c,flow(step("a"),step("b")),run)
        assertEquals(listOf("b"),steps.map {it.step.target})
        val row=run.trace().single()
        assertEquals("a",row.profile);assertEquals(SpeechStepRow.SKIPPED,row.outcome);assertEquals("setup",row.failure)
        assertTrue(speechStepLine(RuntimeEnvironment.getApplication(), row).startsWith("Part 1 · a"))
        runBlocking {
            val route=StudioRoute(false,"m","p",steps=steps.map {RouteStep(it.step,it.name,it.model,FakeEngine(),it.server,it.key)},run=run)
            FlowExecutor().execute(route,route.steps,run,SpeechRequest(ByteArray(32000) {if(it%2==0)0 else 8},emptySet(),emptyList()),1)
        }
        assertEquals(listOf(SpeechStepRow.SKIPPED,SpeechStepRow.OK),run.trace().map {it.outcome})
    }
    @Test fun `first run phone choice leaves a stored multi step flow alone`() {
        c.saveConnection(speech("a"),"")
        saveFlow(FlowStep(PHONE_TARGET,addedAt=0),step("a"))
        FirstRun.choose(p,FirstRunChoice.PHONE)
        assertEquals(listOf(PHONE_TARGET,"a"),targets(SpeechFlows.load(c)))
    }
    @Test fun `route toString never prints a key`() {
        val route=StudioRoute(false,"m","p",ServerConfig("https://x.example"),key="sk-FIXTURE-KEY",
            steps=listOf(RouteStep(FlowStep("a",addedAt=1),"A","m",FakeEngine(),key="sk-FIXTURE-KEY")))
        assertFalse(route.toString().contains("sk-FIXTURE-KEY"))
    }
    @Test fun `network classification of resolved steps`() {
        val paired=ProviderProfile(PAIRED_SERVER_ID,"Paired","speech","transcription","https://gpu.example.com","m",allowNoKey=true)
        val groq=ProviderProfile("groq","Groq","speech","transcription","https://api.groq.com/openai/v1","m",allowNoKey=true)
        val lan=ProviderProfile("lan","Lan","speech","transcription","http://192.168.1.10:8000","m",allowHttp=true,allowNoKey=true)
        fun net(pr:ProviderProfile)=SpeechFlows.routeStep(c,FlowStep(pr.id,addedAt=1,model=pr.model),listOf(pr.toConnection())).engine.caps.network
        assertEquals(EngineNetwork.PRIVATE,net(paired));assertEquals(EngineNetwork.CLOUD,net(groq));assertEquals(EngineNetwork.PRIVATE,net(lan))
    }

    // Version 2 steps carry an id, a model and a language; version 1 JSON and writes stay as they were.
    @Test fun `version 1 json parses into the new step with defaults`() {
        val v1 = """{"version":1,"steps":[{"target":"a","enabled":false,"skip_in_private":true,"languages":["ta"],"added_at":42,"held":true},{"target":"phone","added_at":0}],"on_empty":"try_next","cloud_allowed":false}"""
        val flow = SpeechFlow.fromJson(JSONObject(v1))
        assertEquals(1, flow.version)
        assertEquals(FlowStep("a", enabled = false, skipInPrivate = true, languages = setOf("ta"), addedAt = 42, held = true, id = "s-a", model = "", language = "auto"), flow.steps[0])
        assertEquals("s-phone", flow.steps[1].id)
        assertEquals(setOf("target", "enabled", "skip_in_private", "added_at", "held", "languages"), flow.json().getJSONArray("steps").getJSONObject(0).keys().asSequence().toSet())
    }
    @Test fun `version 1 writes carry no v2 fields and match the old layout`() {
        val flow = SpeechFlow(steps = listOf(FlowStep("a", languages = setOf("ta"), addedAt = 42, model = "ignored", language = "ta")))
        val json = flow.json()
        assertEquals(1, json.getInt("version"))
        assertEquals(setOf("target", "enabled", "skip_in_private", "added_at", "held", "languages"), json.getJSONArray("steps").getJSONObject(0).keys().asSequence().toSet())
        assertEquals(setOf("version", "steps", "on_empty", "cloud_allowed"), json.keys().asSequence().toSet())
        assertEquals(flow.json().toString(), flow.json(1).toString())
    }
    @Test fun `version 2 round trips every field`() {
        val flow = SpeechFlow(2, listOf(FlowStep("c1", skipInPrivate = true, languages = setOf("en"), addedAt = 7, held = true, id = "s_9", model = "openai/whisper-large-v3", language = "en"), FlowStep(PHONE_TARGET, addedAt = 0)), OnEmpty.TRY_NEXT, false)
        val text = flow.json().toString()
        assertEquals(2, JSONObject(text).getInt("version"))
        assertEquals(flow, SpeechFlow.fromJson(JSONObject(text)))
        assertEquals(2, SpeechFlow(steps = flow.steps).json(2).getInt("version"))
        assertThrows(IllegalArgumentException::class.java) { SpeechFlow.fromJson(JSONObject(text).put("version", 3)) }
    }
    @Test fun `a version 1 flow under the new key is ignored and keeps audio on the phone`() {
        p.edit().putString(SpeechFlows.KEY, SpeechFlow(1, listOf(FlowStep("a", addedAt = 1))).json().toString()).commit()
        assertEquals(listOf(PHONE_TARGET), targets(SpeechFlows.load(c)))
    }
    @Test fun `the fingerprint covers the step model through the derived profile`() {
        c.saveConnection(speech("a"),"")
        fun fingerprint(model:String):String {
            saveFlow(step("a",model))
            val f=SpeechFlows.load(c)
            return FlowFingerprint.of(f,SpeechFlows.resolve(c,f),FlowFingerprint.salt(p))
        }
        assertEquals(fingerprint("m1"),fingerprint("m1"))
        assertNotEquals(fingerprint("m1"),fingerprint("m2"))
    }
}
