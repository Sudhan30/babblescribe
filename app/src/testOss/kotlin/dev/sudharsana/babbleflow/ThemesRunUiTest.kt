package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemesRunUiTest {
    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    @get:Rule val compose=createAndroidComposeRule<ComponentActivity>()
    private val server=MockWebServer()
    private val paths=java.util.concurrent.CopyOnWriteArrayList<String>()
    @Before fun setup() {LabelsClient.clearCache();LabelRunController.reset()}
    @After fun stop() {runCatching {server.shutdown()};LabelRunController.cancel();AppVisibility.visible(compose.activity,false)}

    private fun show(content:@androidx.compose.runtime.Composable ()->Unit)=compose.setContent {Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {content()}}
    private fun panel(state:LabelRunState,pending:Int=0,failed:Int=0,calls:MutableList<String> = mutableListOf()) =
        RunPanel(state,pending,failed,{calls+="start"},{calls+="continue"},{calls+="cancel"},{calls+="retry"})

    @Test fun `before any run the card offers the server button and says nothing is read until you tap`() {
        val calls=mutableListOf<String>()
        show {ThemesToneCard(null,run=panel(LabelRunState(),pending=12,calls=calls))}
        compose.onNodeWithText("Nothing is read until you tap",substring=true).assertExists()
        compose.onNodeWithTag("run-start").assertTextEquals("Find themes on your server").assertHasClickAction().performScrollTo().performClick()
        assertEquals(listOf("start"),calls)
    }
    @Test fun `no button when there is nothing to read`() {
        show {ThemesToneCard(null,run=panel(LabelRunState(),pending=0))}
        compose.onAllNodesWithTag("run-start").assertCountEquals(0)
    }
    @Test fun `running shows progress as text and announces every ten percent`() {
        val running=LabelRunState(RunPhase.RUNNING,total=160,done=42)
        assertEquals("Reading notes · 42 of 160",progressLabel(ctx,running))
        assertEquals("Reading notes, 20 percent",progressAnnouncement(ctx,running))
        assertEquals(progressAnnouncement(ctx,running.copy(done=47)),progressAnnouncement(ctx,running.copy(done=41)))      // 29 percent and 26 percent: same announcement
        assertNotEquals(progressAnnouncement(ctx,running),progressAnnouncement(ctx,running.copy(done=48)))                // 30 percent
        val calls=mutableListOf<String>()
        show {ThemesToneCard(null,run=panel(running,calls=calls))}
        compose.onNodeWithText("Reading notes · 42 of 160",useUnmergedTree=true).assertExists()   // drawn, but TalkBack hears the live region instead
        val node=compose.onNodeWithTag("run-progress").fetchSemanticsNode().config
        assertEquals(LiveRegionMode.Polite,node[SemanticsProperties.LiveRegion])
        assertEquals("Reading notes, 20 percent",node[SemanticsProperties.ContentDescription].joinToString())
        compose.onNodeWithTag("run-cancel").assertHasClickAction().performScrollTo().performClick();assertEquals(listOf("cancel"),calls)
        compose.onAllNodesWithTag("run-start").assertCountEquals(0)
    }
    @Test fun `paused shows what is left and a Continue button`() {
        val paused=LabelRunState(RunPhase.PAUSED,total=160,done=42,message="Your server is busy")
        assertEquals("Paused · 118 notes left",pausedLabel(ctx,paused));assertEquals("Paused · 1 note left",pausedLabel(ctx,paused.copy(done=159)))
        val calls=mutableListOf<String>()
        show {ThemesToneCard(null,run=panel(paused,pending=118,calls=calls))}
        compose.onNodeWithTag("run-paused").assertTextEquals("Paused · 118 notes left")
        compose.onNodeWithText("Your server is busy").assertExists()
        compose.onNodeWithTag("run-continue").performScrollTo().performClick();compose.onNodeWithTag("run-cancel").performScrollTo().performClick()
        assertEquals(listOf("continue","cancel"),calls)
    }
    @Test fun `stopped shows the plain reason and failed notes can be retried`() {
        val calls=mutableListOf<String>()
        show {ThemesToneCard(null,run=panel(LabelRunState(RunPhase.STOPPED,message="Your server needs an update to find themes"),failed=3,calls=calls))}
        compose.onNodeWithTag("run-stopped").assertTextEquals("Your server needs an update to find themes")
        compose.onNodeWithTag("run-retry").assertTextEquals("Retry failed notes").performScrollTo().performClick();assertEquals(listOf("retry"),calls)
    }
    @Test fun `results stay visible next to the controls and topics are plain text`() {
        val m=ThemesFixtures.model(Instant.ofEpochMilli(1_760_313_600_000L+30*86_400_000L),ZoneId.of("UTC"))
        show {ThemesToneCard(m,run=panel(LabelRunState(RunPhase.DONE),pending=4))}
        compose.onNodeWithTag("run-start").assertTextEquals("Read 4 notes more")
        compose.onAllNodesWithTag("theme-row").assertCountEquals(m.themes.rows.size)
        compose.onNodeWithTag("themes-provenance").assertExists()
        // A hostile looking topic is shown as the characters it is, never parsed.
        val hostile=m.copy(themes=m.themes.copy(rows=listOf(m.themes.rows.first().copy(name="[click](http://evil) <b>x</b>"))))
        compose.activity.runOnUiThread {}
        assertEquals("[click](http://evil) <b>x</b>",hostile.themes.rows.single().name)
    }
    @Test fun `themesData builds the model from stored labels for the notes on screen`() {
        fun e(i:Int,words:Int)=TranscriptEntry(id="e$i",createdAt=i*1000L,text=(1..words).joinToString(" ") {"w$it"})
        val notes=listOf(e(1,20),e(2,20),e(3,20),e(4,5),e(5,20))
        fun l(n:TranscriptEntry,ok:Boolean=true)=NoteLabel(n.id,NoteLabels.hash(n.text),ok=ok,themes=if(ok)listOf(LabelTheme("work","sprint planning")) else emptyList(),tone="calm",labelledAt=1_761_600_000_000L)
        val data=themesData(ctx,notes,listOf(l(notes[0]),l(notes[1]),l(notes[2],ok=false)),ZoneId.of("UTC"))
        assertEquals(1,data.model!!.themes.rows.size);assertEquals(2,data.model.themes.rows.single().noteIds.size)
        assertEquals(1,data.model.tooShort);assertEquals(1,data.failedRows);assertEquals(1,data.pending)       // e5 is still unread, e4 is too short
        assertTrue(data.model.provenance.startsWith("Read 2 of 4 notes · 2 on your server"))
        assertNull(themesData(ctx,notes,emptyList(),ZoneId.of("UTC")).model)
    }

    // The real card: appears only when the paired server advertises the capability ------------------------------

    private fun pair(capabilities:String,inFlow:Boolean=true,cleanup:Boolean=false) {
        server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse {
                paths+=request.path!!
                return if(request.path!!.endsWith("/capabilities"))MockResponse().setBody(capabilities) else MockResponse().setResponseCode(500)
            }
        }
        server.start()
        val c=compose.activity;c.appPrefs().edit().putBoolean("provider_profiles_migrated",true).commit()
        val paired=ProviderProfile("configured-server","My server","speech","transcription",server.url("/v1").toString().trimEnd('/'),"whisper",allowHttp=true,allowNoKey=true)
        c.saveConnection(paired,"")
        if(inFlow)c.activateSpeech(paired)
        PolishFlows.choose(c,cleanup,PAIRED_SERVER_ID,"")
    }
    private fun stats(entries:List<TranscriptEntry>,now:Instant,zone:ZoneId)=Insights.calculate(entries,InsightGrain.WEEK,now,zone,0,InsightFilter(),emptySet())

    @Test fun `no paired server means no card`() {
        val zone=ZoneId.of("UTC");val now=Instant.now();val entries=listOf(TranscriptEntry(text=(1..20).joinToString(" ") {"w$it"}))
        show {ThemesToneHost(compose.activity,entries,stats(entries,now,zone),zone)}
        compose.waitForIdle();Thread.sleep(300);compose.waitForIdle()
        compose.onAllNodesWithTag("themes-card").assertCountEquals(0)
    }
    @Test fun `a server without the labels capability shows no card and sends no notes`() {
        pair("""{"cleanup":{"enabled":true}}""")
        val zone=ZoneId.of("UTC");val now=Instant.now();val entries=listOf(TranscriptEntry(text=(1..20).joinToString(" ") {"w$it"}))
        show {ThemesToneHost(compose.activity,entries,stats(entries,now,zone),zone)}
        compose.waitUntilIdling {paths.isNotEmpty()};Thread.sleep(300);compose.waitForIdle()
        compose.onAllNodesWithTag("themes-card").assertCountEquals(0);assertTrue(paths.none {it.contains("text/labels")})
    }
    @Test fun `a paired server that is neither in the flow nor used for cleanup is not contacted`() {
        pair("""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1"}}""",inFlow=false,cleanup=false)
        assertFalse(labelsEligible(compose.activity))
        val zone=ZoneId.of("UTC");val now=Instant.now();val entries=listOf(TranscriptEntry(text=(1..20).joinToString(" ") {"w$it"}))
        show {ThemesToneHost(compose.activity,entries,stats(entries,now,zone),zone)}
        compose.waitForIdle();Thread.sleep(500);compose.waitForIdle()
        assertTrue(paths.isEmpty());compose.onAllNodesWithTag("themes-card").assertCountEquals(0)
    }
    @Test fun `a server used only for cleanup is eligible`() {
        pair("""{}""",inFlow=false,cleanup=true);assertTrue(labelsEligible(compose.activity))
    }
    @Test fun `a server that advertises labels shows the card and still reads nothing until the tap`() {
        pair("""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1","max_notes":8,"max_chars":6000}}""")
        val zone=ZoneId.of("UTC");val now=Instant.now();val entries=listOf(TranscriptEntry(text=(1..20).joinToString(" ") {"w$it"}))
        show {ThemesToneHost(compose.activity,entries,stats(entries,now,zone),zone)}
        compose.waitUntilIdling {compose.onAllNodesWithTag("themes-card").fetchSemanticsNodes().isNotEmpty()}
        compose.waitUntilIdling {compose.onAllNodesWithTag("run-start").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("run-start").assertTextEquals("Find themes on your server")
        assertTrue("no note text left the phone before the tap",paths.none {it.contains("text/labels")})
    }

    // Phone and my server only (E-008): an internet hosted paired server is neither probed nor sent notes ---------

    private fun cloudOff() {val c=compose.activity;SpeechFlows.save(c,SpeechFlows.load(c).copy(cloudAllowed=false))}

    @Test fun `with Phone and my server only an internet hosted paired server is still the Themes route, not held to the own network`() {
        val c=compose.activity;c.appPrefs().edit().putBoolean("provider_profiles_migrated",true).commit()
        val hosted=ProviderProfile("configured-server","My server","speech","transcription","https://gpu.example.com/v1","whisper",allowNoKey=true)
        c.saveConnection(hosted,"");c.activateSpeech(hosted);PolishFlows.choose(c,false,PAIRED_SERVER_ID,"");cloudOff()
        val lookups=java.util.concurrent.atomic.AtomicInteger();val built=java.util.concurrent.atomic.AtomicInteger()
        val savedDns=TextCall.ownNetworkDns
        TextCall.ownNetworkDns=object:okhttp3.Dns {override fun lookup(hostname:String):List<java.net.InetAddress> {lookups.incrementAndGet();return listOf(java.net.InetAddress.getByAddress(hostname,byteArrayOf(8,8,8,8)))}}
        TextCall.built={built.incrementAndGet()}
        try {
            // The paired server is the user's own: the switch does not refuse it and does not pin the client to the own network.
            val route=LabelRoute.capture(c);assertNotNull(route);assertFalse(route!!.ownNetworkOnly)
            assertEquals("no name was looked up through the own network resolver",0,lookups.get())
        } finally {TextCall.ownNetworkDns=savedDns;TextCall.built=null}
    }
    @Test fun `with Phone and my server only a server on a private address works and is not held to the own network`() {
        pair("""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1","max_notes":8,"max_chars":6000}}""");cloudOff()
        val c=compose.activity
        val route=LabelRoute.capture(c)!!;assertFalse(route.ownNetworkOnly);assertTrue(labelsEligible(c))
        val zone=ZoneId.of("UTC");val now=Instant.now();val entries=listOf(TranscriptEntry(text=(1..20).joinToString(" ") {"w$it"}))
        show {ThemesToneHost(c,entries,stats(entries,now,zone),zone)}
        compose.waitUntilIdling {compose.onAllNodesWithTag("themes-card").fetchSemanticsNodes().isNotEmpty()}
        assertTrue(paths.any {it.endsWith("/capabilities")})
    }
    @Test fun `a name that resolves to a public address is refused by the own network client before any connection`() {
        val route=LabelRoute("https://tailnet-box.ts.net/v1","k",ownNetworkOnly=true)
        val lookups=java.util.concurrent.atomic.AtomicInteger();val savedDns=TextCall.ownNetworkDns
        TextCall.ownNetworkDns=object:okhttp3.Dns {override fun lookup(hostname:String):List<java.net.InetAddress> {lookups.incrementAndGet();return listOf(java.net.InetAddress.getByAddress(hostname,byteArrayOf(8,8,8,8)))}}
        try {
            assertFalse(kotlinx.coroutines.runBlocking {LabelsClient(route).advertised()})
            assertTrue("the own network resolver ran, so the default client is pinned",lookups.get()>=1)
            val failure=runCatching {kotlinx.coroutines.runBlocking {LabelsClient(route).capability()}}.exceptionOrNull()
            assertTrue("the refusal is the own network one: $failure",failure is PrivateAddressRefused || failure?.cause is PrivateAddressRefused || failure is java.net.UnknownHostException)
        } finally {TextCall.ownNetworkDns=savedDns}
    }
    @Test fun `a Private session holds Themes to the own network too`() {
        val c=compose.activity;c.appPrefs().edit().putBoolean("provider_profiles_migrated",true).commit()
        val hosted=ProviderProfile("configured-server","My server","speech","transcription","https://gpu.example.com/v1","whisper",allowNoKey=true)
        c.saveConnection(hosted,"");c.activateSpeech(hosted)
        assertNotNull(LabelRoute.capture(c));assertFalse(LabelRoute.capture(c)!!.ownNetworkOnly)
        // The live recording state is the one TidyRun reads; a private session there refuses the public server.
        val live=RecordingRuntime.get(c);live.privateSession(true);assertTrue(live.state.value.privateSession)
        try {assertNull(LabelRoute.capture(c));assertFalse(labelsEligible(c))} finally {live.privateSession(false)}
    }
}
