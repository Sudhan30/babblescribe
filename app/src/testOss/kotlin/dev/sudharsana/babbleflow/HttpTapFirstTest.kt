package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.Collections
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * A paired server with an http address is asked nothing before a tap; the phone itself (and https) is asked as before. In the oss tests because
 * the fake server is plain HTTP. The fake server is on this machine, so "elsewhere" is set through the address check's seam.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HttpTapFirstTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val c get() = compose.activity
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var health = "available"
    private val oldAnswers = SharedNoteLines.serverAnswers
    private var controller: StudioController? = null

    @Before fun start() {
        PairedForgets.resetForTest(); LabelsClient.clearCache(); LabelRunController.reset(); RewriteCapability.clearCache(); LabelGate.release()
        FakeAndroidKeyStore.install()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.path!!.substringAfter("/v1")
                return MockResponse().setBody(when {
                    request.path!!.endsWith("/health") -> "{\"status\":\"$health\"}"
                    request.path!!.endsWith("/text/rewrites") -> "{\"text\":\"drafted\"}"
                    else -> "{}"
                })
            }
        }
        server.start()
        awaitStartupStamp(c)
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.pairServer(c, "GPU", server.url("/").toString(), "token", true, "m", "auto")
    }

    @After fun stop() {
        SharedNoteLines.serverAnswers = oldAnswers; UnattendedSync.resetForTest(); LabelGate.release(); controller?.close()
        server.shutdown(); VoiceRecordingStore.resetForTest(); FakeAndroidKeyStore.remove(); PairedForgets.resetForTest(); RewriteCapability.clearCache()
    }

    private fun elsewhere() { UnattendedSync.isThisPhone = { false } }
    private fun settle() { repeat(5) { compose.waitForIdle(); Thread.sleep(100) } }
    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) =
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { content() } }

    private fun themes() {
        val zone = ZoneId.of("UTC"); val now = Instant.now()
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
        val entries = listOf(TranscriptEntry(text = (1..20).joinToString(" ") { "w$it" }))
        show { ThemesToneHost(c, entries, Insights.calculate(entries, InsightGrain.WEEK, now, zone, 0, InsightFilter(), emptySet()), zone) }
    }

    @Test fun `Insights offers themes on an http server without asking it`() {
        elsewhere(); themes()
        compose.waitUntilIdling { compose.onAllNodesWithTag("themes-card").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `Insights still asks a server on the phone`() {
        themes()
        compose.waitUntilIdling { requests.isNotEmpty() }
        assertEquals(listOf("/capabilities"), requests.toList())
    }

    private fun speech(): () -> Boolean {
        var on = false
        compose.setContent { val enabled = rememberSpeechEnabled(c); SideEffect { on = enabled } }
        return { on }
    }

    @Test fun `speech is offered for an http server without asking it`() {
        elsewhere(); val on = speech()
        compose.waitUntilIdling { on() }
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `speech still asks a server on the phone`() {
        val on = speech()
        compose.waitUntilIdling { requests.isNotEmpty() }
        settle()
        assertEquals(listOf("/capabilities"), requests.toList())
        assertFalse(on())
    }

    private var navigated: String? = null

    private fun sharedNote() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = AesHistoryCipher { key }
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "tap-h-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(c, "tap-v-${UUID.randomUUID()}.db"), cipher))
        val store = VoiceRecordingStore.createForTest(File(c.cacheDir, "tap-${UUID.randomUUID()}"), cipher)
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        val entry = TranscriptEntry(id = "n", text = "a note", original = "a note", title = "Mine", reportedLanguage = "de",
            source = TranscriptSource.SHARED_LOCAL, speechMode = "phone", recordingId = id)
        runBlocking { repo.save(entry, repo.policy()) }
        val studio = StudioController(c, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
        controller = studio
        val model = StudioViewModel(studio, false)
        compose.setContent { BabbleFlowTheme(false) { NotePage(c, repo, listOf(entry), entry.id, { navigated = it }, {}, controller = model) } }
        compose.awaitTag("transcript-text")
        compose.awaitNotePageSettled()
        compose.awaitTag("shared-better")
    }
    private fun tapBetter() {
        compose.waitUntilIdling { compose.onNodeWithTag("shared-better").fetchSemanticsNode().config.contains(SemanticsProperties.Disabled).not() }
        compose.onNodeWithTag("shared-better").performClick()
    }

    @Test fun `a shared note offers the better transcript without asking an http server, and the tap asks first`() {
        elsewhere(); sharedNote(); settle()
        assertEquals(emptyList<String>(), requests.toList())
        tapBetter()
        compose.waitUntilIdling { navigated == Routes.STUDIO }
        assertEquals("/health", requests.first())
    }

    @Test fun `nothing is run when the http server does not answer the tap`() {
        elsewhere(); health = "?"; sharedNote()
        tapBetter()
        compose.waitUntilIdling { requests.isNotEmpty() }
        settle()
        assertEquals(listOf("/health"), requests.toList())
        assertNull(navigated)
    }

    @Test fun `a shared note still asks a server on the phone when it opens`() {
        sharedNote()
        assertEquals(listOf("/health"), requests.toList())
    }

    private fun plan(format: String, language: String? = null) = runBlocking { RewriteRun.plan(c, format, false, language) }
    private fun useServerForWriting() { c.appPrefs().edit().putBoolean("rewrite_use_server", true).commit() }

    @Test fun `a note's rewrite actions are offered without asking an http server, and a tap asks`() {
        elsewhere(); useServerForWriting()
        assertTrue(plan(DraftFormat.CONCISE.id) is RewritePlan.Ready)
        assertTrue(plan(PolishedIn.FORMAT, "de") is RewritePlan.Ready)
        assertEquals(emptyList<String>(), requests.toList())
        val result = runBlocking { RewriteRun.run(c, DraftFormat.CONCISE.id, "a note to shorten", false) }
        assertEquals(TranscriptRewrite.SERVER_CANNOT, result.line)
        assertEquals(listOf("/capabilities"), requests.toList())
    }

    @Test fun `a server on the phone is still asked what it can rewrite`() {
        useServerForWriting()
        assertTrue(plan(DraftFormat.CONCISE.id) is RewritePlan.Refused)
        assertEquals(listOf("/capabilities"), requests.toList())
    }

    private fun draft() = runBlocking { TranscriptRewrite.rewrite(c, "a note to draft", "clean", true, "email", "", false) }

    @Test fun `a draft on an http server asks for its cold start time after the tap`() {
        elsewhere()
        assertEquals("drafted", draft())
        assertEquals(listOf("/capabilities", "/text/rewrites"), requests.toList())
    }

    @Test fun `a draft on a server on the phone adds no request of its own`() {
        assertEquals("drafted", draft())
        assertEquals(listOf("/text/rewrites"), requests.toList())
    }

    private fun shareProbe(): Boolean? {
        ShareImportDeps.create(c, { false }) { false }.gate.holdServer(60_000)
        return runBlocking { LabelGate.probe!!.invoke() }
    }

    @Test fun `a shared file's wait does not ask an http server for its health`() {
        elsewhere()
        assertNull(shareProbe())
        assertEquals(emptyList<String>(), requests.toList())
    }

    @Test fun `a shared file's wait still asks a server on the phone`() {
        assertEquals(true, shareProbe())
        assertEquals(listOf("/health"), requests.toList())
    }
}
