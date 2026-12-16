package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** ADR-006 T1: the Suggest title button and chip in note detail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SuggestTitleUiTest {
    @get:Rule val retrying=RetryOnComposeRace()
    @get:Rule val freshPageRead=FreshNotePageReadMemory()
    private val compose get()=retrying.compose
    private val app get()=compose.activity
    private lateinit var repo:TranscriptRepository
    private val sent=java.util.Collections.synchronizedList(mutableListOf<Triple<DictationCleanupRoute,String,String>>())
    /** Read on an IO thread and written by the test thread, so it must be visible across them. */
    @Volatile private var answer:String?="Rent and repairs"

    @Before fun setup() {
        sent.clear();answer="Rent and repairs"
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey();val cipher=AesHistoryCipher {key}
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"stu-h-${UUID.randomUUID()}.db"),cipher),null,NoteVersions(NoteVersionDatabase(app,"stu-v-${UUID.randomUUID()}.db"),cipher))
        val saved=TitleSuggester.serviceFor
        TitleSuggester.serviceFor={TitleService {route,text,language->sent+=Triple(route,text,language);answer}}
        restore=saved
    }
    private var restore:((android.content.Context)->TitleService)?=null
    private val savedRead=TitleButtonRoute.pageRead
    /** How many times the page has read its route; counted so a test can tell the read has landed when nothing on screen says so. */
    private val reads=java.util.concurrent.atomic.AtomicInteger()
    @Before fun countReads() {
        TitleButtonRoute.resetPageReadMemory(app)
        reads.set(0);TitleButtonRoute.pageRead={c,p->savedRead(c,p).also {reads.incrementAndGet()}}
    }
    @After fun cleanup() {restore?.let {TitleSuggester.serviceFor=it};TitleButtonRoute.pageRead=savedRead;TitleButtonRoute.resetPageReadMemory(app)}

    private fun connect() {
        val p=ProviderProfile("cleanup","Cleanup","text","chat","https://cleanup.local/v1","model",allowNoKey=true)
        app.saveConnection(p,"");PolishFlows.choose(app,true,p.id,p.model)
    }
    private fun show(title:String="",source:String?=null):TranscriptEntry {
        val note=TranscriptEntry(id="n",text="We need to pay the rent and fix the tap.",title=title,titleSource=source,reportedLanguage="en")
        runBlocking {repo.save(note,repo.policy())}
        compose.setContent {NotePage(app, repo, listOf(note), note.id, {}, {})}
        compose.waitForIdle();return note
    }
    /** The route is read off the main thread, so the button settles a moment after the note opens. */
    private fun ready() = compose.waitUntilIdling {runCatching {compose.onNodeWithTag("suggest-title").assertIsEnabled()}.isSuccess}
    private fun titleField()=compose.onNodeWithTag("transcript-title")
    private fun stored()=runBlocking {repo.entry("n")!!}

    @Test fun `with no title the button fills it as a suggestion`() {
        connect();show();ready()
        compose.onNodeWithTag("suggest-title").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntilIdling {stored().title.isNotBlank()}
        assertEquals("Rent and repairs",stored().title);assertEquals(TranscriptEntry.TITLE_SUGGESTED,stored().titleSource)
        // The title state is set on the main thread after the save returns, so idle the looper until the field shows it.
        compose.waitUntilIdling {runCatching {titleField().assertTextContains("Rent and repairs")}.isSuccess};titleField().assertTextContains("Rent and repairs")
        // The page counts a title it just wrote as saved, so Save does not flash on for a moment (the list passed in here is fixed, so the page cannot lean on a refreshed note).
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertEquals("the saved text and its language went",Triple("cleanup","We need to pay the rent and fix the tap.","en"),sent.single().let {Triple(it.first.profile?.id,it.second,it.third)})
        assertEquals("a button call is its own run",false,sent.single().first.report?.privateTake)
    }
    @Test fun `a suggestion is replaced by a new one from the button`() {
        connect();show("Old idea",TranscriptEntry.TITLE_SUGGESTED);answer="New idea";ready()
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitUntilIdling {stored().title=="New idea"}
        assertEquals(TranscriptEntry.TITLE_SUGGESTED,stored().titleSource)
    }
    @Test fun `a typed title is kept and the suggestion is a chip that applies it as typed`() {
        connect();show("My own title");ready()
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitUntilIdling {compose.onAllNodesWithTag("title-chip").fetchSemanticsNodes().isNotEmpty()}
        assertEquals("My own title",stored().title)
        compose.onNodeWithText("Use ‘Rent and repairs’").assertExists()
        compose.onNodeWithTag("title-chip").performClick()
        compose.waitUntilIdling {stored().title=="Rent and repairs"}
        assertNull("the chip makes it typed",stored().titleSource)
        // The store is updated before the screen drops the chip (the page clears it on the main looper afterwards), so wait for the chip to be gone, then assert.
        // The chip goes in the same step that sets the page's own title, so Save is checked only after that step has run.
        compose.waitUntilIdling {compose.onAllNodesWithTag("title-chip").fetchSemanticsNodes().isEmpty()}
        compose.onAllNodesWithTag("title-chip").assertCountEquals(0)
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
    }
    @Test fun `a title typed in the field but not saved also gets only the chip`() {
        connect();show();ready()
        titleField().performTextReplacement("Half typed")
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitUntilIdling {compose.onAllNodesWithTag("title-chip").fetchSemanticsNodes().isNotEmpty()}
        assertEquals("",stored().title)
    }
    @Test fun `no answer says so and changes nothing`() {
        connect();show();answer=null;ready()
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitUntilIdling {compose.onAllNodesWithText("No title suggested").fetchSemanticsNodes().isNotEmpty()}
        assertEquals("",stored().title)
    }
    /** With no route nothing on screen says the read has landed, so wait for the page's read and then for the screen to take its answer. */
    private fun landed() {compose.waitUntilIdling {reads.get()>0};compose.waitForIdle()}
    private fun assertNoButtonAndNoReason() {
        landed();compose.waitForIdle()
        compose.onAllNodesWithTag("suggest-title").assertCountEquals(0)
        compose.onAllNodesWithTag("title-note").assertCountEquals(0)
        compose.onAllNodesWithText(app.getString(R.string.note_suggest_title)).assertCountEquals(0)
        compose.onAllNodesWithText("Connections",substring=true).assertCountEquals(0)
    }
    @Test fun `with nothing to ask the button and its reason are not drawn`() {
        show();assertNoButtonAndNoReason()
        assertTrue(sent.isEmpty())
    }
    @Test @Config(sdk=[35],qualifiers="fr-w412dp-h892dp-xhdpi") fun `with nothing to ask nothing is drawn in the phone's language either`() {
        show();assertNoButtonAndNoReason()
        compose.onAllNodesWithText(app.getString(R.string.tdy_title_nothing_chosen)).assertCountEquals(0)
    }
    @Test fun `on this phone only no button and no paused line are drawn`() {
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY,true).commit()
        try {
            show();assertNoButtonAndNoReason()
            compose.onAllNodesWithText(app.getString(R.string.tdy_title_paused)).assertCountEquals(0)
        } finally {app.appPrefs().edit().putBoolean(PhoneOnly.KEY,false).commit()}
    }
    @Test fun `Phone and my server only turns a hosted step off for the button`() {
        val hosted=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true)
        app.saveConnection(hosted,"");PolishFlows.choose(app,true,"or","m")
        app.saveConnection(ProviderProfile("sp","Speech box","speech","transcription","https://speech.local/v1","w",allowNoKey=true),"")
        SpeechFlows.save(app, SpeechFlow(2,listOf(FlowStep("sp",addedAt=1,model="w")))); assertTrue(SpeechFlows.setCloudAllowed(app, false))
        assertEquals(TitleButtonRoute.Unavailable(TitleButtonRoute.CLOUD_OFF),TitleButtonRoute.capture(app))
        show();assertNoButtonAndNoReason()
        compose.onAllNodesWithText(app.getString(R.string.tdy_title_cloud_off)).assertCountEquals(0)
        // A private address is not cloud, so it still qualifies and is held to the own network.
        val nas=ProviderProfile("nas","NAS","text","chat","https://box.ts.net/v1","m",allowNoKey=true);app.saveConnection(nas,"");PolishFlows.choose(app,true,"nas","m")
        val route=(TitleButtonRoute.capture(app) as TitleButtonRoute.Ready).route
        assertTrue(route.ownNetworkOnly);assertEquals("nas",route.profile?.id)
    }
    @Test fun `with polishing off the writing choice is the route`() {
        val writer=ProviderProfile("writer","Writer","text","chat","https://writer.local/v1","wm",allowNoKey=true)
        app.saveConnection(writer,"");WritingChoices.save(app,WritingChoice(1,"writer","wm"))
        val ready=TitleButtonRoute.capture(app) as TitleButtonRoute.Ready
        assertEquals("writer",ready.route.profile?.id);assertEquals("wm",ready.route.profile?.model)
    }
    @Test fun `saving a changed title in the note makes it typed`() {
        show("Rent and repairs",TranscriptEntry.TITLE_SUGGESTED)
        titleField().performTextReplacement("Rent, repairs and tax")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling {stored().title=="Rent, repairs and tax"}
        assertNull(stored().titleSource)
    }

    @Test fun `a title typed and saved while the call runs gets the chip, not a note changed message`() {
        connect();show();ready()
        val gate=kotlinx.coroutines.CompletableDeferred<Unit>()
        TitleSuggester.serviceFor={TitleService {_,_,_->gate.await();answer}}
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitForIdle()
        runBlocking {repo.update("n",stored().text,"Saved while waiting",false)}
        gate.complete(Unit)
        compose.waitUntilIdling {compose.onAllNodesWithTag("title-chip").fetchSemanticsNodes().isNotEmpty()}
        assertEquals("Saved while waiting",stored().title)
        compose.onAllNodesWithText("The note changed", substring=true).assertCountEquals(0)
    }
    @Test fun `a title typed in the field is not replaced when a suggestion lands from outside`() {
        connect()
        val note=TranscriptEntry(id="n",text="We need to pay the rent and fix the tap.")
        runBlocking {repo.save(note,repo.policy())}
        val shown=androidx.compose.runtime.mutableStateOf(note)
        compose.setContent {NotePage(app, repo, listOf(shown.value), "n", {}, {})}
        compose.waitForIdle()
        titleField().performTextReplacement("Half typed")
        shown.value=note.copy(title="Suggested title",titleSource=TranscriptEntry.TITLE_SUGGESTED);compose.waitForIdle()
        // Typing on shows whether the field was replaced: it joins after what was typed, not after the suggestion.
        titleField().performTextInput(" more")
        titleField().assertTextContains("Half typed more")
    }
    @Test fun `an untouched title field shows a suggestion that lands from outside`() {
        connect()
        val note=TranscriptEntry(id="n",text="We need to pay the rent and fix the tap.")
        runBlocking {repo.save(note,repo.policy())}
        val shown=androidx.compose.runtime.mutableStateOf(note)
        compose.setContent {NotePage(app, repo, listOf(shown.value), "n", {}, {})}
        compose.waitForIdle()
        shown.value=note.copy(title="Suggested title",titleSource=TranscriptEntry.TITLE_SUGGESTED);compose.waitForIdle()
        compose.waitUntilIdling {compose.onAllNodes(hasTestTag("transcript-title") and hasText("Suggested title")).fetchSemanticsNodes().isNotEmpty()}
        titleField().assertTextContains("Suggested title")
    }
    @Test fun `the chip keeps text saved after the screen opened`() {
        connect();show("My own title");ready()
        compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
        compose.waitUntilIdling {compose.onAllNodesWithTag("title-chip").fetchSemanticsNodes().isNotEmpty()}
        runBlocking {repo.update("n","text saved later","My own title",false)}
        compose.onNodeWithTag("title-chip").performClick()
        compose.waitUntilIdling {stored().title=="Rent and repairs"}
        assertEquals("text saved later",stored().text)
    }

    // A Private session keeps the note off a cloud connection, at the tap and when it starts after the button was ready (audit of #392).

    private fun hostedWriting() {
        val p=ProviderProfile("writer","Writer","text","chat","https://writer.example.com/v1","wm",allowNoKey=true)
        app.saveConnection(p,"");WritingChoices.save(app,WritingChoice(1,"writer","wm"))
    }
    private fun studio():StudioViewModel {
        val c=StudioController(app,repo,{error("no mic")},StudioSpeechProcessor {_,_->StudioText("x")},{error("unused")},{true})
        return StudioViewModel(c,false)
    }
    private fun showWith(vm:StudioViewModel) {
        val note=TranscriptEntry(id="n",text="We need to pay the rent and fix the tap.",title="",reportedLanguage="en")
        runBlocking {repo.save(note,repo.policy())}
        compose.setContent {NotePage(app,repo,listOf(note),note.id,{},{},controller=vm)}
        compose.waitForIdle()
    }
    @Test fun `in a Private session a cloud writing connection is never asked and no button is drawn`() {
        hostedWriting();val built=java.util.concurrent.atomic.AtomicInteger();TextCall.built={built.incrementAndGet()}
        try {
            val vm=studio();vm.privateSession(true);assertTrue(vm.state.value.privateSession)
            showWith(vm);landed()
            compose.onAllNodesWithTag("suggest-title").assertCountEquals(0)
            compose.onAllNodesWithTag("title-note").assertCountEquals(0)
            compose.waitForIdle()
            assertTrue(sent.isEmpty());assertEquals(0,built.get())
        } finally {TextCall.built=null}
    }
    @Test fun `a Private session started after the button was ready stops the tap before any send and the button goes`() {
        hostedWriting();val built=java.util.concurrent.atomic.AtomicInteger();TextCall.built={built.incrementAndGet()}
        try {
            val vm=studio();showWith(vm);ready()
            // The page reads its route again when the session starts; hold that read so the button is still there for the tap, as it is in the moment before the read lands.
            val gate=java.util.concurrent.CountDownLatch(1)
            TitleButtonRoute.pageRead={c,p->gate.await(10,java.util.concurrent.TimeUnit.SECONDS);savedRead(c,p)}
            vm.privateSession(true);assertTrue(vm.state.value.privateSession)
            compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
            gate.countDown()
            // The tap itself finds the route closed and sends nothing; once the page reads again the button goes, with no line about why.
            compose.waitUntilIdling {compose.onAllNodesWithTag("suggest-title").fetchSemanticsNodes().isEmpty()}
            compose.onAllNodesWithTag("title-note").assertCountEquals(0)
            assertTrue("no title call was made",sent.isEmpty());assertEquals(0,built.get());assertEquals("",stored().title)
        } finally {TextCall.built=null}
    }

    @Test fun `a polishing step never agreed to is not the title route and the writing choice is tried next`() {
        val never=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true)
        app.saveConnection(never,"")
        val writer=ProviderProfile("writer","Writer","text","chat","https://writer.local/v1","wm",allowNoKey=true)
        app.saveConnection(writer,"");WritingChoices.save(app,WritingChoice(1,"writer","wm"))
        app.appPrefs().edit().putString(PolishFlows.KEY,PolishFlow(1,true,listOf(FlowStep("or",addedAt=0,model="m"))).json().toString()).commit()
        val ready=TitleButtonRoute.capture(app) as TitleButtonRoute.Ready
        assertEquals("writer",ready.route.profile?.id)
    }
    @Test fun `a polishing step never agreed to alone leaves the title route with nothing chosen`() {
        val never=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true)
        app.saveConnection(never,"")
        app.appPrefs().edit().putString(PolishFlows.KEY,PolishFlow(1,true,listOf(FlowStep("or",addedAt=0,model="m"))).json().toString()).commit()
        assertTrue(TitleButtonRoute.capture(app) is TitleButtonRoute.Unavailable)
    }
}
