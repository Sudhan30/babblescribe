package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LabelsClientTest {
    private val server=MockWebServer()
    private lateinit var route:LabelRoute
    @Before fun start() {bindPhoneOnlyOff();server.start();route=LabelRoute(server.url("/v1").toString().trimEnd('/'),"sekret-key");LabelsClient.clearCache()}
    @After fun stop() {server.shutdown()}
    private fun client()=LabelsClient(route)
    private fun caps(block:String="""{"enabled":true,"endpoint":"/v1/text/labels","prompt_version":"themes-tone-v1","max_notes":8,"max_chars":6000}""")=
        MockResponse().setBody("""{"labels":$block}""")

    @Test fun `request carries only prompt version and numbered text with the key in a header`()=runBlocking {
        server.enqueue(MockResponse().setBody("""{"notes":[{"n":1,"themes":[{"area":"work","topic":"sprint planning"}],"tone":"calm","register":"casual"}],"model":"gemma","prompt_version":"themes-tone-v1"}"""))
        val out=client().label(listOf(LabelRequestNote(1,"en","We planned the sprint today")),30)
        val request=server.takeRequest();val body=request.body.readUtf8()
        assertEquals("POST",request.method);assertEquals("/v1/text/labels",request.path)
        assertEquals("Bearer sekret-key",request.getHeader("Authorization"))
        assertFalse(body.contains("sekret-key"));assertFalse(request.path!!.contains("sekret"))
        val json=JSONObject(body)
        assertEquals(setOf("prompt_version","notes"),json.keys().asSequence().toSet())
        assertEquals("themes-tone-v1",json.getString("prompt_version"))
        val note=json.getJSONArray("notes").getJSONObject(0)
        assertEquals(setOf("n","language","text"),note.keys().asSequence().toSet())
        assertEquals(ParsedLabels(listOf(LabelTheme("work","sprint planning")),"calm","casual"),out.notes[1]);assertEquals("gemma",out.model)
    }
    @Test fun `capability needs an enabled labels block with this prompt and is cached for a minute`()=runBlocking {
        server.enqueue(caps())
        val c=client().capability()!!
        assertEquals(8,c.maxNotes);assertEquals(6000,c.maxChars)
        assertEquals("Bearer sekret-key",server.takeRequest().getHeader("Authorization"))
        assertNotNull(client().capability());assertEquals(1,server.requestCount)      // second answer came from the cache
    }
    @Test fun `a server without the block or with another prompt has no capability`()=runBlocking {
        server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""));assertNull(client().capability())
        LabelsClient.clearCache();server.enqueue(caps("""{"enabled":false}"""));assertNull(client().capability())
        LabelsClient.clearCache();server.enqueue(caps("""{"enabled":true,"prompt_version":"themes-tone-v9"}"""));assertNull(client().capability())
    }
    @Test fun `a positive answer is kept for the session and a no is remembered for ten minutes`()=runBlocking {
        server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
        assertFalse(client().advertised());assertFalse(client().advertised());assertEquals(1,server.requestCount)      // the no was remembered
        LabelsClient.clearCache();server.enqueue(caps())
        assertTrue(client().advertised());assertTrue(client().advertised());assertNotNull(client().capability());assertEquals(2,server.requestCount)
    }
    @Test fun `a network failure is remembered by the passive check but a run asks again`()=runBlocking<Unit> {
        server.shutdown()
        assertFalse(client().advertised())
        assertThrows(java.io.IOException::class.java) {runBlocking {client().capability()}}       // a run is never held back by the remembered failure
    }
    @Test fun `health says available busy or cannot tell`()=runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("""{"status":"available"}"""));assertEquals(true,client().available())
        val request=server.takeRequest();assertEquals("/v1/health",request.path);assertEquals("Bearer sekret-key",request.getHeader("Authorization"))
        server.enqueue(MockResponse().setBody("""{"status":"busy"}"""));assertEquals(false,client().available())
        server.enqueue(MockResponse().setBody("""{"status":"warming"}"""));assertNull(client().available())
        server.enqueue(MockResponse().setBody("not json"));assertNull(client().available())
    }
    @Test fun `a redirect to the login page is never followed and means cannot tell`()=runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","https://auth.example/login"))
        assertNull(client().available());assertEquals(1,server.requestCount)
    }
    @Test fun `an older server without health and other errors mean cannot tell`()=runBlocking<Unit> {
        listOf(404,401,403,500).forEach {server.enqueue(MockResponse().setResponseCode(it));assertNull("$it",client().available())}
    }
    @Test fun `a dead network means cannot tell`()=runBlocking<Unit> {server.shutdown();assertNull(client().available())}
    @Test fun `refusal reasons are read from either error envelope`() {
        assertEquals("unavailable",LabelsClient.outcomeOf("""{"error":{"message":{"outcome":"unavailable","reason":"x"}}}"""))
        assertEquals("unconfigured",LabelsClient.outcomeOf("""{"detail":{"outcome":"unconfigured","reason":"x"}}"""))
        assertEquals("",LabelsClient.outcomeOf("""{"error":{"message":"plain"}}"""));assertEquals("",LabelsClient.outcomeOf("<html>"))
    }
    @Test fun `http failures keep their status code`()=runBlocking {
        listOf(401,403,422,429,503,504).forEach {code->
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"secret reason"}}"""))
            val e=runCatching {client().label(listOf(LabelRequestNote(1,"en","text")),30)}.exceptionOrNull() as LabelHttpException
            assertEquals(code,e.code);assertFalse(e.message!!.contains("secret reason"))
        }
    }
    @Test fun `redirects are never followed`()=runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location","http://127.0.0.1:1/steal"))
        assertEquals(302,(runCatching {client().label(listOf(LabelRequestNote(1,"en","text")),30)}.exceptionOrNull() as LabelHttpException).code)
        assertEquals(1,server.requestCount)
    }

    private fun parse(body:String,vararg sent:Int)=LabelsClient.parse(body,sent.toSet())
    @Test fun `fenced json is unwrapped`() {
        val out=parse("```json\n{\"notes\":[{\"n\":1,\"themes\":[{\"area\":\"money\",\"topic\":\"school fees\"}],\"tone\":\"urgent\",\"register\":null}]}\n```",1)
        assertEquals(ParsedLabels(listOf(LabelTheme("money","school fees")),"urgent",null),out.notes[1])
    }
    @Test fun `a missing note and an error entry both come back null`() {
        val out=parse("""{"notes":[{"n":2,"error":"invalid"},{"n":3,"themes":[],"tone":"calm","register":"casual"}]}""",1,2,3)
        assertNull(out.notes[1]);assertNull(out.notes[2]);assertEquals(ParsedLabels(emptyList(),"calm","casual"),out.notes[3])
    }
    @Test fun `unknown or repeated note numbers break the whole response`() {
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":[{"n":9,"themes":[]}]}""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":[{"n":1,"themes":[]},{"n":1,"themes":[]}]}""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":[{"n":"1","themes":[]}]}""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":[5]}""",1)}
    }
    @Test fun `garbage deep or huge bodies are malformed`() {
        assertThrows(LabelMalformed::class.java) {parse("not json at all",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"a":{"b":{"c":{"d":{"e":{}}}}},"notes":[]}""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"notes":[],"pad":"${"x".repeat(70_000)}"}""",1)}
        assertThrows(LabelMalformed::class.java) {parse("""{"other":[]}""",1)}
        // Braces inside strings do not count towards depth.
        assertNotNull(parse("""{"notes":[{"n":1,"themes":[{"area":"work","topic":"a {{{{{{ b"}]}]}""",1))
    }
    @Test fun `labels are validated on the phone as well`() {
        val body="""{"notes":[{"n":1,"themes":[{"area":"spy","topic":"fine topic"},{"area":"work","topic":"see http://x.example"},{"area":"work","topic":"bidi‮evil"},
            {"area":"home","topic":"kitchen"},{"area":"home","topic":"garden"},{"area":"home","topic":"roof"}],"tone":"furious","register":"rude"}]}"""
        val out=parse(body,1).notes.getValue(1)!!
        assertEquals(listOf(LabelTheme("other","fine topic"),LabelTheme("home","kitchen"),LabelTheme("home","garden")),out.themes)
        assertNull(out.tone);assertNull(out.register)
    }
    @Test fun `another prompt version means the server needs an update`() {
        assertThrows(LabelUnsupported::class.java) {parse("""{"prompt_version":"themes-tone-v9","notes":[]}""",1)}
    }
    @Test fun `the route never prints its key`() {assertFalse(route.toString().contains("sekret"))}
}
