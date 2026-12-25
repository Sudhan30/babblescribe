package dev.sudharsana.babbleflow

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ConnectionsTest {
    private val c get()=RuntimeEnvironment.getApplication()
    private val p get()=c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private fun speech(id:String,name:String)=ProviderProfile(id,name,"speech","transcription","https://$id.example.com","model-$id",allowNoKey=true)
    private fun text(id:String,name:String)=ProviderProfile(id,name,"text","chat","https://$id.example.com/v1","model-$id",allowNoKey=true)

    // The Android Keystore is absent under Robolectric, so keys are probed as raw entries in the secure prefs file.
    private val secure get()=c.getSharedPreferences("babbleflow_secure",Context.MODE_PRIVATE)
    private fun seedKey(name:String)=secure.edit().putString(name,"opaque-$name").commit()

    @Before fun reset() { p.edit().clear().putBoolean("provider_profiles_migrated",true).commit() }
    @org.junit.After fun forgetNoServer() { PairedForgets.resetForTest() }

    private fun pair(name:String="My GPU server",url:String="https://gpu.example.com",model:String="m")=Connections.pairServer(c,name,url,"",false,model,"auto",allowNoKey=true)

    @Test fun `a duplicate name is rejected across every connection ignoring case and spaces`() {
        c.saveConnection(speech("a","Home GPU"),"")
        val e=assertThrows(IllegalArgumentException::class.java) { c.saveConnection(speech("b","  home gpu "),"") }
        assertEquals("You already have a connection named home gpu. Choose a different name.",e.message)
        assertThrows(IllegalArgumentException::class.java) { c.saveConnection(text("t","HOME GPU"),"") }
        assertEquals(1,Connections.all(c).size)
    }
    @Test fun `saving a connection again under its own name passes and keeps one entry`() {
        c.saveConnection(speech("a","Shared"),"")
        c.saveConnection(speech("a","Shared").copy(baseUrl="https://other.example.com"),"")
        assertEquals("SHARED",Connections.rename(c,"a","SHARED").name)
        assertEquals(1,Connections.all(c).size)
    }
    @Test fun `rename rejects a taken blank or long name`() {
        c.saveConnection(speech("a","One"),"")
        c.saveConnection(speech("b","Two"),"")
        assertThrows(IllegalArgumentException::class.java) { Connections.rename(c,"b","one") }
        assertThrows(IllegalArgumentException::class.java) { Connections.rename(c,"b","   ") }
        assertThrows(IllegalArgumentException::class.java) { Connections.rename(c,"b","x".repeat(81)) }
        assertEquals("Two",Connections.all(c).first { it.id=="b" }.name)
    }
    @Test fun `rename changes only the name and keeps the key and selection`() {
        val a=ProviderProfile("a","Old","speech","transcription","https://a.example.com","m",allowNoKey=true)
        c.saveConnection(a,"")
        c.activateSpeech(a)
        seedKey("profile_a")
        Connections.rename(c,"a","  New name ")
        val saved=Connections.all(c).single()
        assertEquals(a.toConnection().copy(name="New name"),saved)
        assertEquals("opaque-profile_a",secure.getString("profile_a",null))
        assertEquals("a",p.getString("selected_speech_profile",null))
        assertEquals("https://a.example.com",p.getString("server_url",null))
    }
    @Test fun `pairing keeps a custom name and defaults a fresh one`() {
        pair()
        assertEquals("My GPU server",Connections.all(c).single().name)
        Connections.rename(c,PAIRED_SERVER_ID,"Desk GPU")
        pair(name="Desk GPU")
        assertEquals("Desk GPU",Connections.all(c).single().name)
        assertEquals(ConnectionKind.PAIRED,Connections.all(c).single().kind)
    }
    @Test fun `editing a connection never changes any step model and a new host holds every step in both flows`() {
        val a=speech("a","A");c.saveConnection(a,"");c.saveConnection(text("t","T"),"")
        SpeechFlows.save(c,SpeechFlow(2,listOf(FlowStep("a",addedAt=1,id="s-1",model="m1"),FlowStep("a",addedAt=1,id="s-2",model="m2"))))
        PolishFlows.choose(c,true,"t","polish-model")
        val speechBefore=SpeechFlows.load(c).steps;val polishBefore=PolishFlows.load(c).steps
        // Same host: nothing is held, no step changes.
        assertFalse(Connections.save(c,a.toConnection().copy(name="Renamed",baseUrl="https://a.example.com/v2"),""))
        assertEquals(speechBefore,SpeechFlows.load(c).steps);assertEquals(polishBefore,PolishFlows.load(c).steps)
        // New host: every step of that connection waits, models stay.
        assertTrue(Connections.save(c,a.toConnection().copy(baseUrl="https://new.example.com"),""))
        assertEquals(listOf(true,true),SpeechFlows.load(c).steps.map {it.held});assertEquals(listOf("m1","m2"),SpeechFlows.load(c).steps.map {it.model})
        assertFalse(PolishFlows.load(c).steps.single().held)
        // A text connection with a new host holds its polishing step.
        assertTrue(Connections.save(c,text("t","T").toConnection().copy(baseUrl="https://elsewhere.example.com/v1"),""))
        assertTrue(PolishFlows.load(c).steps.single().held);assertEquals("polish-model",PolishFlows.load(c).steps.single().model)
    }
    @Test fun `only a change of origin counts as a move`() {
        val a=speech("a","A").copy(baseUrl="https://nas.local");c.saveConnection(a,"");c.activateSpeech(a)
        assertFalse(Connections.save(c,a.toConnection().copy(baseUrl="https://nas.local/other/path"),""))
        assertTrue(Connections.save(c,a.toConnection().copy(baseUrl="http://nas.local",allowHttp=true),"")) // same host, new scheme
        assertTrue(SpeechFlows.load(c).steps.single().held)
        SpeechFlows.addToFlow(c,"a","model-a")
        assertTrue(Connections.save(c,a.toConnection().copy(baseUrl="http://nas.local:8080",allowHttp=true),"")) // same host, new port
        assertEquals(connectionOrigin("HTTPS://A.example.com/x"),connectionOrigin("https://a.example.com:443/y"))
    }
    @Test fun `a move clears a writing choice that targets the connection`() {
        val t=text("t","T");c.saveConnection(t,"");c.selectWriting(t)
        assertTrue(Connections.save(c,t.toConnection().copy(baseUrl="https://new.example.com/v1"),""))
        assertNull(WritingChoices.load(c))
    }
    @Test fun `steps that point at an id with no stored connection are held when it is saved`() {
        RoutingMigration.ensure(c)
        p.edit().putString(SpeechFlows.KEY,SpeechFlow(2,listOf(FlowStep("ghost",addedAt=1,model="m"))).json(2).toString())
            .putString(PolishFlows.KEY,PolishFlow(1,true,listOf(FlowStep("ghost",addedAt=1,id="c-1",model="m"))).json().toString()).commit()
        assertTrue(Connections.save(c,speech("ghost","Ghost").toConnection(),""))
        assertTrue(SpeechFlows.load(c).steps.single().held);assertTrue(PolishFlows.load(c).steps.single().held)
    }
    @Test fun `a dangling sibling step cannot stop the hold of a moved connection`() {
        val a=speech("a","A");c.saveConnection(a,"")
        SpeechFlows.save(c,SpeechFlow(2,listOf(FlowStep("a",addedAt=1,id="s-1",model="m1"))))
        // A second step whose connection is gone makes any whole flow validation throw.
        val json=org.json.JSONObject(p.getString(SpeechFlows.KEY,null)!!)
        json.getJSONArray("steps").put(FlowStep("ghost",addedAt=1,id="s-g",model="x").json(true))
        p.edit().putString(SpeechFlows.KEY,json.toString()).commit()
        assertThrows(IllegalArgumentException::class.java) {SpeechFlows.save(c,SpeechFlows.load(c))}
        assertTrue(Connections.save(c,a.toConnection().copy(baseUrl="https://moved.example.com"),""))
        val steps=SpeechFlows.load(c).steps
        assertTrue(steps.first {it.target=="a"}.held);assertEquals("https://moved.example.com",Connections.get(c,"a")!!.baseUrl)
    }
    @Test fun `re-pairing at a new address holds the paired step even with dangling steps around it`() {
        pair(url="https://old.example.com")
        SpeechFlows.addToFlow(c,PAIRED_SERVER_ID,"m")
        val json=org.json.JSONObject(p.getString(SpeechFlows.KEY,null)!!)
        json.getJSONArray("steps").put(FlowStep("ghost",addedAt=1,id="s-g",model="x").json(true))
        p.edit().putString(SpeechFlows.KEY,json.toString()).commit()
        assertTrue(pair(url="https://new.example.com").let {true})
        assertTrue(SpeechFlows.load(c).steps.first {it.target==PAIRED_SERVER_ID}.held)
    }
    @Test fun `an orphaned step is held in the same commit that stores the connection`() {
        RoutingMigration.ensure(c)
        p.edit().putString(SpeechFlows.KEY,SpeechFlow(2,listOf(FlowStep("ghost",addedAt=1,model="m"),FlowStep("other",addedAt=1,id="s-o",model="m"))).json(2).toString()).commit()
        assertTrue(Connections.save(c,speech("ghost","Ghost").toConnection(),""))
        assertEquals(listOf(true,false),SpeechFlows.load(c).steps.map {it.held})
    }
    @Test fun `a key write that fails after a move leaves the slot empty, never the old key at the new address`() {
        val a=speech("a","A");c.saveConnection(a,"")
        seedKey("profile_a")
        // The keystore is absent under Robolectric, so storing a non-blank key throws: the second write fails.
        assertThrows(Exception::class.java) {Connections.save(c,a.toConnection().copy(baseUrl="https://new.example.com"),"new-key")}
        assertFalse(secure.contains("profile_a"))
        assertEquals("https://new.example.com",Connections.get(c,"a")!!.baseUrl)
        // Same origin: the existing key is not touched before the write.
        seedKey("profile_a")
        Connections.save(c,Connections.get(c,"a")!!.copy(name="Renamed"),"")
        assertFalse(secure.contains("profile_a")) // a blank key is a deliberate clear
    }
    @Test fun `the writing choice is gone when the moved connection is stored`() {
        val t=text("t","T");c.saveConnection(t,"");c.selectWriting(t)
        Connections.save(c,t.toConnection().copy(baseUrl="https://new.example.com/v1"),"")
        assertNull(p.getString(WritingChoices.KEY,null));assertEquals("https://new.example.com/v1",Connections.get(c,"t")!!.baseUrl)
    }
    @Test fun `a held polishing step stays held unless the user picks it again`() {
        val t=text("t","T");c.saveConnection(t,"");PolishFlows.choose(c,true,"t","m")
        Connections.save(c,t.toConnection().copy(baseUrl="https://new.example.com/v1"),"")
        PolishFlows.choose(c,true,"t","m",confirm=false)
        assertTrue(PolishFlows.load(c).steps.single().held)
        PolishFlows.choose(c,true,"t","m",confirm=true)
        assertFalse(PolishFlows.load(c).steps.single().held)
    }
    @Test fun `one connection in both flows is held in both by a host change`() {
        val router=Connection("or","OpenRouter",ConnectionKind.OPENAI_COMPATIBLE,"https://openrouter.ai/api/v1",allowNoKey=true)
        Connections.save(c,router,"")
        SpeechFlows.activate(c,router,"whisper");PolishFlows.choose(c,true,"or","gemma")
        assertTrue(Connections.save(c,router.copy(baseUrl="https://other.example.com/v1"),""))
        assertTrue(SpeechFlows.load(c).steps.single().held);assertTrue(PolishFlows.load(c).steps.single().held)
        assertEquals("whisper",SpeechFlows.load(c).steps.single().model);assertEquals("gemma",PolishFlows.load(c).steps.single().model)
    }
    @Test fun `connectionUsage labels each use and is empty when unused`() {
        val s=speech("s","S").toConnection();val t=text("t","T").toConnection();val paired=speech(PAIRED_SERVER_ID,"Paired").toConnection()
        val r=ConnectionRouting(speechTargets=setOf("s"),polishTargets=setOf("t"),writingTarget="t")
        assertEquals(listOf("audio"),connectionUsage(s,r))
        assertEquals(listOf("polishing","writing"),connectionUsage(t,r))
        assertEquals(listOf("paired server"),connectionUsage(paired,r))
        assertEquals(emptyList<String>(),connectionUsage(speech("x","X").toConnection(),r))
        assertEquals(emptyList<String>(),connectionUsage(s,ConnectionRouting()))
    }
    @Test fun `summary shows what it serves the host and usage`() {
        val s=speech("s","S").toConnection()
        assertEquals("Speech and text · s.example.com · In use for audio, writing",connectionSummary(c,s,listOf("audio","writing")))
        assertEquals("Text · no address",connectionSummary(c,Connection("t","T",ConnectionKind.ANTHROPIC,""),emptyList()))
        assertEquals("Speech · api.elevenlabs.io",connectionSummary(c,Connection("e","E",ConnectionKind.ELEVENLABS,"https://api.elevenlabs.io/v1"),emptyList()))
    }
    @Test fun `removeUnused deletes only unused connections and clears their keys`() {
        pair(url="https://gpu.example.com")
        val used=speech("used","Used");val idle=speech("idle","Idle");val idleText=text("it","Idle text")
        listOf(used,idle,idleText).forEach { c.saveConnection(it,"") }
        c.activateSpeech(used)
        listOf("used","idle","it",PAIRED_SERVER_ID).forEach { seedKey("profile_$it") }
        val removed=Connections.removeUnused(c)
        assertEquals(setOf("idle","it"),removed.map { it.id }.toSet())
        assertEquals(setOf("used",PAIRED_SERVER_ID),Connections.all(c).map { it.id }.toSet())
        assertFalse(secure.contains("profile_idle"))
        assertFalse(secure.contains("profile_it"))
        assertTrue(secure.contains("profile_used"))
        assertTrue(secure.contains("profile_$PAIRED_SERVER_ID"))
        assertTrue(Connections.removeUnused(c).isEmpty())
    }
    @Test fun `a paired server in the flow is in use and survives removeUnused`() {
        pair()
        SpeechFlows.addToFlow(c,PAIRED_SERVER_ID,"m")
        assertTrue(Connections.removeUnused(c).isEmpty())
        assertEquals(listOf(PAIRED_SERVER_ID),Connections.all(c).map {it.id})
    }
    @Test fun `forgetting the paired server switches to the phone and clears its token`() {
        pair()
        SpeechFlows.addToFlow(c,PAIRED_SERVER_ID,"m")
        seedKey("server_api_key");seedKey("profile_$PAIRED_SERVER_ID")
        Connections.forgetPairedServer(c)
        assertTrue(Connections.all(c).isEmpty())
        assertEquals(listOf(PHONE_TARGET),SpeechFlows.load(c).steps.map {it.target})
        assertFalse(secure.contains("server_api_key"))
        assertFalse(secure.contains("profile_$PAIRED_SERVER_ID"))
        assertFalse(p.getBoolean("server_enabled",true))
        assertFalse(p.contains("server_url"))
        assertTrue(p.getBoolean("use_local",false))
    }
    @Test fun `forgetting the paired server keeps the other steps of the flow`() {
        pair();c.saveConnection(speech("other","Other"),"")
        SpeechFlows.addToFlow(c,PAIRED_SERVER_ID,"m");SpeechFlows.addToFlow(c,"other","model-other")
        Connections.forgetPairedServer(c)
        assertEquals(listOf(PHONE_TARGET,"other"),SpeechFlows.load(c).steps.map {it.target})
    }
    @Test fun `forgetting the paired server also removes its polishing step`() {
        pair()
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
        Connections.forgetPairedServer(c)
        assertTrue(PolishFlows.load(c).steps.isEmpty());assertFalse(PolishFlows.load(c).enabled);assertFalse(p.getBoolean("use_post_processing",true))
    }
    @Test fun `forgetting the paired server leaves another selected server working`() {
        pair()
        val other=speech("other","Other");c.saveConnection(other,"");c.activateSpeech(other);seedKey("server_api_key")
        Connections.forgetPairedServer(c)
        assertEquals("other",SpeechFlows.primaryProfile(c)?.id)
        assertTrue(p.getBoolean("server_enabled",false))
        assertTrue(secure.contains("server_api_key"))
    }
    @Test fun `removing a connection clears its writing choice and polishing step`() {
        val t=text("t","T");c.saveConnection(t,"");c.activateText(t,true)
        c.removeConnection(t)
        assertNull(WritingChoices.load(c));assertTrue(PolishFlows.load(c).steps.isEmpty());assertFalse(PolishFlows.load(c).enabled)
    }
    @Test fun `uniqueName appends a counter only when the title is taken`() {
        assertEquals("Groq speech",uniqueName("Groq speech",emptyList()))
        assertEquals("Groq speech 2",uniqueName("Groq speech",listOf("groq speech")))
        assertEquals("Groq speech 3",uniqueName("Groq speech",listOf("Groq speech","Groq speech 2")))
        assertEquals("Groq speech",uniqueName("Groq speech",listOf("Groq speech 2")))
    }
}
