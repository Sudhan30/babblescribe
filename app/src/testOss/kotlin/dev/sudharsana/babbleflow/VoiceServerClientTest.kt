package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class VoiceServerClientTest {
    private val context get()=RuntimeEnvironment.getApplication()
    /** Robolectric reports no free space for a path it was not told about, and a restore asks before each piece. */
    @org.junit.Before fun room() {org.robolectric.shadows.ShadowStatFs.registerStats(context.cacheDir.path,1_000_000,900_000,800_000)}
    private fun store():VoiceRecordingStore {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return VoiceRecordingStore(File(context.cacheDir,"http-voices-${UUID.randomUUID()}"),AesHistoryCipher {key})
    }
    private fun MockWebServer.json(value:String) {enqueue(MockResponse().setHeader("Content-Type","application/json").setBody(value))}
    @Test fun `verified sync sends chunks and text only to the configured authenticated server`()=runBlocking {
        context.appPrefs().edit().clear().commit()
        val store=store();store.create("sample",16000);val pcm=ByteArray(32000) {3};store.append("sample",pcm)
        store.update(store.get("sample").copy(status="saved"));store.text("sample",0,StudioText("Hello தமிழ்"))
        MockWebServer().use {server->
            server.start();val client=VoiceServerClient(context,ServerConfig(server.url("/").toString(),allowHttp=true),"fixture-token")
            server.json("{\"recording_library\":true}");server.json("{}");server.json("{\"uploaded\":[]}")
            server.json(JSONObject().put("sha256",VoiceRecordingStore.sha(pcm)).toString());server.json("{}");server.json("{}")
            client.sync(store,"sample")
            assertEquals(1,store.get("sample").syncedChunks)
            val paths=mutableListOf<String>()
            repeat(6) {
                val request=server.takeRequest();paths+=request.path!!
                assertEquals("Bearer fixture-token",request.getHeader("Authorization"))
            }
            assertEquals(listOf("/v1/capabilities","/v1/recordings","/v1/recordings/sample","/v1/recordings/sample/chunks/0","/v1/recordings","/v1/recordings/sample/transcript/0"),paths)
            assertArrayEquals(pcm,store.read("sample","audio-0"))
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `sync never sends the recording's language to the paired server`()=runBlocking {
        context.appPrefs().edit().clear().commit()
        val store=store();store.create("tagged",16000);val pcm=ByteArray(32000) {3};store.append("tagged",pcm)
        store.update(store.get("tagged").copy(status="saved",language="ta"));store.text("tagged",0,StudioText("Hello"))
        MockWebServer().use {server->
            server.start();val client=VoiceServerClient(context,ServerConfig(server.url("/").toString(),allowHttp=true),"fixture-token")
            server.json("{\"recording_library\":true}");server.json("{}");server.json("{\"uploaded\":[]}")
            server.json(JSONObject().put("sha256",VoiceRecordingStore.sha(pcm)).toString());server.json("{}");server.json("{}")
            client.sync(store,"tagged")
            val bodies=mutableListOf<String>()
            repeat(6) {val request=server.takeRequest();if(request.path=="/v1/recordings")bodies+=request.body.readUtf8()}
            assertEquals(2,bodies.size)
            bodies.forEach {body->assertFalse(body,body.contains("language"));assertTrue(body,body.contains("\"id\":\"tagged\""))}
            // The phone itself keeps it.
            assertEquals("ta",store.get("tagged").language)
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `wrong acknowledgement preserves local original and leaves sync retryable`()=runBlocking {
        context.appPrefs().edit().clear().commit()
        val store=store();store.create("sample",16000);val pcm=ByteArray(32000) {5};store.append("sample",pcm);store.update(store.get("sample").copy(status="saved"))
        MockWebServer().use {server->
            server.start();val client=VoiceServerClient(context,ServerConfig(server.url("/").toString(),allowHttp=true),"fixture-token")
            server.json("{\"recording_library\":true}");server.json("{}");server.json("{\"uploaded\":[]}");server.json("{\"sha256\":\"incorrect\"}")
            try {client.sync(store,"sample");fail("Expected verification failure")} catch(_:IllegalStateException) {}
            assertEquals(0,store.get("sample").syncedChunks);assertArrayEquals(pcm,store.read("sample","audio-0"))
            assertEquals(RecordingMessages.SYNC_PENDING,store.get("sample").message)
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `private-server credentials never follow redirects`()=runBlocking {
        MockWebServer().use {source->MockWebServer().use {destination->
            source.start();destination.start()
            source.enqueue(MockResponse().setResponseCode(302).setHeader("Location",destination.url("/capture")))
            val client=VoiceServerClient(context,ServerConfig(source.url("/").toString(),allowHttp=true),"private-fixture-token")
            try {client.capabilities();fail("Expected redirect rejection")} catch(_:IllegalStateException) {}
            assertEquals(0,destination.requestCount)
        }}
    }
    private fun manifest(rate:Int=16000,chunks:Int=1,frames:Long=16000,revision:String="") = VoiceRecording("remote",1_000L,rate,chunks,frames,0,"saved",0,0,0,"","",revision,0,if(revision.isEmpty())"none" else "cleaned","")
    private fun hostileClient(server:MockWebServer)=VoiceServerClient(context,ServerConfig(server.url("/").toString(),allowHttp=true),"fixture-token")
    @Test fun `a hostile manifest is refused before any segment is requested`()=runBlocking {
        val hostile=listOf(manifest(rate=0),manifest(rate=-5),manifest(rate=8000),manifest(chunks=Int.MAX_VALUE,frames=1),manifest(chunks=-1),
            manifest(frames=-1),manifest(frames=Long.MAX_VALUE),manifest(revision="not-a-revision"),manifest(revision="../".repeat(30)))
        for(record in hostile) {
            val store=store()
            MockWebServer().use {server->
                server.start()
                try {hostileClient(server).restore(store,record);fail("Expected refusal for $record")} catch(_:IllegalArgumentException) {}
                assertEquals(0,server.requestCount);assertTrue(store.entries().isEmpty())
            }
            store.root.deleteRecursively()
        }
    }
    @Test fun `a restore whose audio does not add up to the manifest leaves nothing behind`()=runBlocking {
        val store=store()
        MockWebServer().use {server->
            server.start()
            server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(32_000) {1})))
            try {hostileClient(server).restore(store,manifest(frames=99));fail("Expected incomplete recording to be refused")} catch(_:IllegalArgumentException) {}
            assertTrue(store.entries().isEmpty());assertFalse(File(store.root,"remote").exists())
            assertTrue(store.root.parentFile!!.listFiles().orEmpty().none {it.name.startsWith("voice-restore-")})
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `a restore with oversize or odd segments is refused`()=runBlocking {
        val store=store()
        MockWebServer().use {server->
            server.start()
            server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(16_001) {1})))
            try {hostileClient(server).restore(store,manifest(frames=8_000));fail("Expected odd segment to be refused")} catch(_:Exception) {}
            assertTrue(store.entries().isEmpty())
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `a good restore commits only after verification`()=runBlocking {
        val store=store()
        MockWebServer().use {server->
            server.start()
            server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(32_000) {1})))
            hostileClient(server).restore(store,manifest(frames=16_000))
            assertEquals("saved",store.get("remote").status);assertEquals(32_000,store.read("remote","audio-0").size)
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `a restore keeps no language a server sent, so the recording recovers as it always did`()=runBlocking {
        val store=store()
        MockWebServer().use {server->
            server.start()
            server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(32_000) {1})))
            hostileClient(server).restore(store,manifest(frames=16_000).copy(language="ta"))
            assertEquals("saved",store.get("remote").status);assertEquals("",store.get("remote").language)
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `a bad language from the server does not fail the restore, it is cleared first`()=runBlocking {
        val store=store()
        MockWebServer().use {server->
            server.start()
            server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(32_000) {1})))
            hostileClient(server).restore(store,manifest(frames=16_000).copy(language="xx"))
            assertEquals("saved",store.get("remote").status);assertEquals("",store.get("remote").language)
        }
        store.root.deleteRecursively();Unit
    }
    @Test fun `the remote list drops hostile entries instead of crashing`()=runBlocking {
        MockWebServer().use {server->
            server.start()
            val good=manifest().json();val bad=manifest(rate=0).json()
            server.json(JSONObject().put("data",org.json.JSONArray().put(bad).put(good)).put("total",2).toString())
            assertEquals(listOf("remote"),hostileClient(server).remoteRecordings().map {it.id})
        }
    }
    @Test fun `server text is stripped, shortened and labelled`() {
        val shown=serverSays("bad\u0000\u001B[31m"+"x".repeat(500))
        assertTrue(shown.startsWith("Server says: bad"));assertFalse(shown.any {it<' '});assertEquals("Server says: ".length+200,shown.length)
    }
    @Test fun `an error body from the server reaches the user truncated`()=runBlocking {
        MockWebServer().use {server->
            server.start();server.enqueue(MockResponse().setResponseCode(500).setBody(JSONObject().put("detail","y".repeat(900)).toString()))
            try {hostileClient(server).capabilities();fail()} catch(e:VoiceServerError) {assertTrue(e.message!!.startsWith("Server says: "));assertEquals(213,e.message!!.length)}
        }
    }
    @Test fun `cleanup budget fields are capped`() {
        val b=CleanupBudget.parse(JSONObject().put("startup_seconds",1e9).put("generation_base_seconds",9999).put("generation_seconds_per_kchar",700).put("generation_seconds_max",1e12))
        assertTrue(b.startupS<=600.0 && b.baseS<=600.0 && b.perKcharS<=600.0 && b.maxS<=600.0)
    }
    @Test fun `server text loses C1 controls and bidi overrides`() {
        val shown=serverSays("a\u0085b\u202Ec\u2067d")
        assertEquals("Server says: abcd",shown)
    }
    @Test fun `an oversize error body is not buffered`()=runBlocking {
        MockWebServer().use {server->
            server.start();server.enqueue(MockResponse().setResponseCode(500).setBody("z".repeat(200_000)))
            try {hostileClient(server).capabilities();fail()} catch(e:VoiceServerError) {assertEquals("My GPU server had a problem. Try again later.",e.message);assertEquals(500,e.status)}
        }
    }
    @Test fun `a server that lists more entries than the cap is refused by entries seen`()=runBlocking {
        MockWebServer().use {server->
            server.start()
            server.json(JSONObject().put("data",org.json.JSONArray().put(manifest(rate=0).json())).put("total",20_000).toString())
            server.json(JSONObject().put("data",org.json.JSONArray()).put("total",20_000).toString())
            val seen=hostileClient(server).remoteRecordings()
            assertTrue(seen.isEmpty())
        }
    }
    @Test fun `leftover restore staging is deleted on open`() {
        val dir=File(context.cacheDir,"staging-${UUID.randomUUID()}").apply {mkdirs()}
        File(dir,"voice-restore-abc/x").apply {parentFile!!.mkdirs();writeText("x")};File(dir,"voice-library").mkdirs()
        VoiceRecordingStore.deleteLeftoverStaging(dir)
        assertFalse(File(dir,"voice-restore-abc").exists());assertTrue(File(dir,"voice-library").exists())
        dir.deleteRecursively()
    }
}
