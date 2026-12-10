package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.UnknownHostException

/** M1: "Phone and my server only" judges a private step by where its name resolves, not by the name alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class OwnNetworkOnlyTest {
    private val request=SpeechRequest(ByteArray(3200) {if(it%2==0)0 else 8},setOf("en"),emptyList())
    private val quick=StepDeadline(connectMs=400,callMs=2000)
    private fun ip(host:String,vararg b:Int)=InetAddress.getByAddress(host,ByteArray(b.size) {b[it].toByte()})
    private val publicIp=ip("x",93,184,216,34)

    /** [answers] maps a host to what "DNS" says; a missing host fails to resolve. */
    private fun dns(answers:Map<String,List<InetAddress>>)=object:Dns {
        override fun lookup(hostname:String)=answers[hostname] ?: throw UnknownHostException(hostname)
    }

    private fun engine(url:String,dns:Dns,verify:Boolean=true)=OpenAiTranscriptionEngine(
        ServerConfig(url,"whisper-large-v3","auto",true,true,true),"k",
        client=OkHttpClient.Builder().dns(dns).followRedirects(false).retryOnConnectionFailure(false).build(),
        network=EngineNetwork.PRIVATE,verifyPrivate=verify,dns=dns)

    private fun send(e:OpenAiTranscriptionEngine,privateOnly:Boolean=true)=runBlocking {
        e.transcribe(if(privateOnly)request.privateOnly() else request,quick)
    }

    // Address rules.
    @Test fun `a public address behind a local lan or ts net name is refused and nothing connects`() {
        listOf("stt.local","stt.lan","stt.tail1.ts.net","stt.home.arpa").forEach {host->
            val out=send(engine("http://$host:9/v1",dns(mapOf(host to listOf(publicIp)))))
            assertTrue(host,out is SpeechOutcome.Failed && out.addressRefused)
            out as SpeechOutcome.Failed
            assertEquals(Delivery.NOT_SENT,out.delivery);assertEquals(FailureKind.BAD_REQUEST,out.kind)
            assertTrue(out.note.contains("Nothing was sent"))
        }
    }
    @Test fun `100 64 is refused for a non ts net name and passes the gate for a ts net name`() {
        val cgnat=listOf(ip("h",100,100,1,1))
        val lan=send(engine("http://stt.lan:9/v1",dns(mapOf("stt.lan" to cgnat)))) as SpeechOutcome.Failed
        assertTrue(lan.addressRefused)
        // Past the gate it tries to connect to an unroutable address, so it fails as unreachable rather than refused.
        val tail=send(engine("http://stt.tail1.ts.net:9/v1",dns(mapOf("stt.tail1.ts.net" to cgnat)))) as SpeechOutcome.Failed
        assertFalse(tail.addressRefused)
    }
    @Test fun `one public answer among private ones refuses the whole name`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}"""));server.start()
            val out=send(engine("http://stt.local:${server.port}/v1",dns(mapOf("stt.local" to listOf(ip("stt.local",127,0,0,1),publicIp)))))
            assertTrue(out is SpeechOutcome.Failed && out.addressRefused)
            assertEquals(0,server.requestCount)
        }
    }
    @Test fun `a resolver failure is refused and sends nothing`() {
        val out=send(engine("http://stt.local:9/v1",dns(emptyMap()))) as SpeechOutcome.Failed
        assertEquals(Delivery.NOT_SENT,out.delivery);assertEquals(FailureKind.OFFLINE,out.kind)
        val empty=send(engine("http://stt.local:9/v1",dns(mapOf("stt.local" to emptyList())))) as SpeechOutcome.Failed
        assertTrue(empty.addressRefused)
    }
    @Test fun `a private answer is accepted and the audio is sent`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}"""));server.start()
            val out=send(engine("http://stt.local:${server.port}/v1",dns(mapOf("stt.local" to listOf(ip("stt.local",127,0,0,1))))))
            assertEquals("hi",(out as SpeechOutcome.Text).text);assertEquals(1,server.requestCount)
        }
    }
    @Test fun `an IP literal is judged without DNS`() {
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}"""));server.start()
            assertTrue(send(engine("http://127.0.0.1:${server.port}/v1",dns(emptyMap()))) is SpeechOutcome.Text)
        }
        listOf("https://93.184.216.34:9/v1","http://100.100.1.1:9/v1","https://[2606:4700::1]:9/v1").forEach {url->
            val out=send(engine(url,dns(emptyMap())))
            assertTrue(url,out is SpeechOutcome.Failed && out.addressRefused)
        }
    }
    @Test fun `without Phone and my server only the name is not checked`() {
        // Same public answer as the refused case, but the request is not marked private only: it tries to connect.
        val out=send(engine("http://stt.local:9/v1",dns(mapOf("stt.local" to listOf(publicIp)))),privateOnly=false) as SpeechOutcome.Failed
        assertFalse(out.addressRefused)
    }
    @Test fun `the paired server keeps its identity even behind a public address`() {
        val out=send(engine("https://paired.example.com:9/v1",dns(mapOf("paired.example.com" to listOf(publicIp))),verify=false)) as SpeechOutcome.Failed
        assertFalse(out.addressRefused)
    }

    @Test fun `a strict call never reuses a pooled connection made by a non strict call to the same host`() {
        MockWebServer().use {server->
            repeat(2) {server.enqueue(MockResponse().setBody("""{"text":"hi"}"""))};server.start()
            val url="http://pool.local:${server.port}/v1"
            val loopback=dns(mapOf("pool.local" to listOf(ip("pool.local",127,0,0,1))))
            val shared=OkHttpClient.Builder().dns(loopback).followRedirects(false).retryOnConnectionFailure(false).build()
            fun e(verify:Boolean,d:Dns)=OpenAiTranscriptionEngine(ServerConfig(url,"m","auto",true,true,true),"k",client=shared,network=EngineNetwork.PRIVATE,verifyPrivate=verify,dns=d)
            // Non strict: the name resolves (here to loopback so a socket opens) and the connection goes back to the shared pool.
            assertTrue(send(e(false,loopback),privateOnly=false) is SpeechOutcome.Text)
            assertEquals(1,shared.connectionPool.connectionCount())
            // Strict: the same host now resolves public. A reused pooled connection would send audio; it must be refused instead.
            val out=send(e(true,dns(mapOf("pool.local" to listOf(publicIp)))),privateOnly=true)
            assertTrue(out is SpeechOutcome.Failed && out.addressRefused)
            assertEquals(1,server.requestCount)
        }
    }

    @Test fun `numeric looking hosts are parsed as literals or refused and never reach DNS`() {
        val asked=mutableListOf<String>()
        val spy=object:Dns {override fun lookup(hostname:String):List<InetAddress> {asked+=hostname;throw UnknownHostException(hostname)}}
        listOf("https://167772161/v1","https://010.0.0.1/v1","https://[::ffff:8.8.8.8]/v1","https://8.8.8.8./v1","https://10.0.0.1./v1").forEach {url->
            val out=send(engine(url,spy))
            assertTrue(url,out is SpeechOutcome.Failed && out.addressRefused)
        }
        // These parse to a private literal, so they pass the gate and fail later as plain unreachable, still without DNS.
        listOf("https://[::ffff:10.0.0.1]:9/v1").forEach {url->
            val out=send(engine(url,spy)) as SpeechOutcome.Failed
            assertFalse(url,out.addressRefused)
        }
        assertEquals(emptyList<String>(),asked)
        // A hex dotted name is not an IP to OkHttp: it goes to the injected DNS, which here has no answer, so nothing is sent.
        val hex=send(engine("https://0x0a.0.0.1/v1",spy)) as SpeechOutcome.Failed
        assertEquals(Delivery.NOT_SENT,hex.delivery);assertEquals(listOf("0x0a.0.0.1"),asked)
    }
    @Test fun `the engine itself refuses a private marked numeric host with a trailing dot`() {
        val e=engine("https://10.0.0.1./v1",dns(emptyMap()))
        val out=send(e) as SpeechOutcome.Failed
        assertTrue(out.addressRefused);assertEquals(Delivery.NOT_SENT,out.delivery)
    }
    @Test fun `a trailing dot numeric host is not a private http host`() {
        assertFalse(PrivateNetwork.isPrivateHost("10.0.0.1."))
        assertFalse(PrivateNetwork.isPrivateHost("167772161."))
        assertTrue(PrivateNetwork.isPrivateHost("10.0.0.1"))
        assertTrue(PrivateNetwork.isPrivateHost("nas.local."))
    }

    // The routing layer: who is asked to verify.
    @Test fun `the executor marks only private network steps and only while cloud is off`() {
        val seen=mutableMapOf<String,Boolean>()
        class Spy(val tag:String,network:EngineNetwork):SpeechEngine {
            override val caps=EngineCaps(null,null,true,true,null,network)
            override suspend fun transcribe(req:SpeechRequest,deadline:StepDeadline):SpeechOutcome {seen[tag]=req.privateOnly;return failed(FailureKind.OFFLINE)}
        }
        fun run(cloudAllowed:Boolean) {
            seen.clear()
            val steps=listOf("mine" to EngineNetwork.PRIVATE,"phone" to EngineNetwork.NONE,"cloud" to EngineNetwork.CLOUD).map {(tag,net)->
                RouteStep(FlowStep(tag,addedAt=1),tag,"m",Spy(tag,net))
            }
            val route=StudioRoute(false,"m","p",steps=steps,run=FlowRun(),cloudAllowed=cloudAllowed)
            runBlocking {FlowExecutor {}.execute(route,steps,route.run!!,request,1)}
        }
        run(cloudAllowed=false);assertEquals(mapOf("mine" to true,"phone" to false),seen)
        run(cloudAllowed=true);assertEquals(mapOf("mine" to false,"phone" to false,"cloud" to false),seen)
    }
    @Test fun `a refused address is traced as skipped and the flow moves on`() {
        val refusing=object:SpeechEngine {
            override val caps=EngineCaps(null,null,true,true,null,EngineNetwork.PRIVATE)
            override suspend fun transcribe(req:SpeechRequest,deadline:StepDeadline)=OpenAiTranscriptionEngine.addressRefused("nas.local")
        }
        val next=FakeEngine(EngineNetwork.NONE)
        val steps=listOf(RouteStep(FlowStep("nas",addedAt=1),"nas","m",refusing),RouteStep(FlowStep("phone",addedAt=1),"phone","m",next))
        val route=StudioRoute(false,"m","p",steps=steps,run=FlowRun(),cloudAllowed=false)
        assertTrue(runBlocking {FlowExecutor {}.execute(route,steps,route.run!!,request,1)} is SpeechOutcome.Text)
        val row=route.run!!.trace().first()
        assertEquals(SpeechStepRow.SKIPPED,row.outcome);assertEquals("private_address",row.failure);assertFalse(row.maybePaid)
        assertEquals("Part 1 · nas · m · Skipped, its address is not on your own network",speechStepLine(org.robolectric.RuntimeEnvironment.getApplication(),row))
    }

    // Phone and my server only is enforced in routing, not only in the UI.
    @Test fun `capture carries the switch into the route and a cloud step is never called`() {
        val c=org.robolectric.RuntimeEnvironment.getApplication()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val cloud=ProviderProfile("cloud","Cloud","speech","transcription","https://api.example.com/v1","m",allowNoKey=true)
        c.saveConnection(cloud,"")
        SpeechFlows.save(c, SpeechFlow(steps=listOf(FlowStep("cloud",addedAt=1,model="m")))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val route=StudioRoute.capture(c)
        assertFalse(route.cloudAllowed)
        val engine=FakeEngine(EngineNetwork.CLOUD)
        val held=route.copy(steps=listOf(RouteStep(FlowStep("cloud",addedAt=1),"Cloud","m",engine)))
        val e=assertThrows(IllegalStateException::class.java) {
            runBlocking {RoutedSpeech(c).transcribe(CapturedAudio(ByteArray(32000) {if(it%2==0)0 else 8}),held)}
        }
        assertTrue(e.message!!.contains("Phone and my server only"));assertEquals(0,engine.calls)
    }
    @Test fun `a paired server step is classed private but is not address checked`() {
        val c=org.robolectric.RuntimeEnvironment.getApplication()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val paired=ProviderProfile(PAIRED_SERVER_ID,"My GPU server","speech","transcription","https://gpu.example.com/v1","m",allowNoKey=true)
        val named=ProviderProfile("nas","NAS","speech","transcription","https://nas.local/v1","m",allowNoKey=true)
        val plain=ProviderProfile("cloud","Cloud","speech","transcription","https://api.example.com/v1","m",allowNoKey=true)
        val steps=listOf(paired,named,plain).map {SpeechFlows.routeStep(c,FlowStep(it.id,addedAt=1,model=it.model),listOf(paired,named,plain).map {p->p.toConnection()})}
        assertEquals(listOf(EngineNetwork.PRIVATE,EngineNetwork.PRIVATE,EngineNetwork.CLOUD),steps.map {it.engine.caps.network})
        val verify=steps.map {(it.engine as OpenAiTranscriptionEngine).verifyPrivate}
        assertEquals(listOf(false,true,false),verify)
    }
}
