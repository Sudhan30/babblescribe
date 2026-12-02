package dev.sudharsana.babbleflow

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * Share audio design, Technical Plan section 6: a shared note holds another person's voice, so every "me" feature leaves it out. One test per row
 * of the exclusion table. Each has an own voice control, so the test cannot pass by excluding everything. The mutation checks for each guard are
 * listed in the pull request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnVoiceExclusionTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get() = RuntimeEnvironment.getApplication()
    private val controllers = mutableListOf<StudioController>()
    private val audio = TestPcm.speech1s()
    private val now = Instant.parse("2026-10-21T12:00:00Z")
    private val utc = ZoneId.of("UTC")
    private val sharedSources = listOf(TranscriptSource.SHARED, TranscriptSource.SHARED_LOCAL)

    @Before fun setup() {
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
    }
    @After fun cleanup() { controllers.forEach { it.close() }; TranscriptRepository.resetForTest() }

    private fun words(n: Int) = (1..n).joinToString(" ") { "w$it" }
    private fun note(id: String, source: String, at: String = "2026-10-20T10:00:00Z", text: String = words(20)) =
        TranscriptEntry(id = id, createdAt = Instant.parse(at).toEpochMilli(), text = text, durationMs = 60_000, languages = setOf("en"), source = source)

    @Test fun `the helper is false for both shared values and true for every other source`() {
        sharedSources.forEach { assertFalse(it, TranscriptSource.isOwnVoice(it)) }
        listOf("studio", "overlay", "keyboard", "meeting", "", "something_newer").forEach { assertTrue(it, TranscriptSource.isOwnVoice(it)) }
        assertTrue(TranscriptSource.isKeptOffCloud(TranscriptSource.SHARED_LOCAL))
        listOf(TranscriptSource.SHARED, "studio", "meeting").forEach { assertFalse(it, TranscriptSource.isKeptOffCloud(it)) }
    }

    // Row 1: Insights (totals, streaks, pace, top words) and the Home weekly figures

    @Test fun `row 1 insights totals streaks pace and top words do not count a shared note`() {
        sharedSources.forEach { source ->
            val own = note("own", "studio", "2026-10-20T10:00:00Z", "alpha beta gamma delta")
            val shared = note("shared", source, "2026-10-19T10:00:00Z", "zulu ".repeat(300).trim())
            val stats = Insights.calculate(listOf(own, shared), InsightGrain.ALL, now, utc)
            assertEquals(source, 4L, stats.words); assertEquals(source, 1, stats.takes); assertEquals(source, 1, stats.historyTakes)
            assertEquals(source, 1, stats.currentStreak); assertEquals(source, 1, stats.longestStreak)
            assertEquals(source, 60_000L, stats.recordingMs)
            assertEquals(source, listOf("studio"), stats.sources.map { it.label.let { l -> if (l == "Inside BabbleScribe") "studio" else l } })
            val onlyShared = Insights.calculate(listOf(shared), InsightGrain.ALL, now, utc)
            assertEquals(0, onlyShared.takes); assertEquals(0, onlyShared.historyTakes); assertEquals(0L, onlyShared.words)
            assertTrue(Insights.options(listOf(shared)).sources.isEmpty())
            val card = WeeklyScorecard.calculate(listOf(own, shared), now, utc)
            assertEquals(4, card.words); assertEquals(1, card.sessions); assertEquals(1, card.streak); assertEquals("a saved note still counts as a note", 2, card.totalNotes)
        }
    }
    @Test fun `row 1 the weekly recap skips a shared note`() {
        val monday = "2026-10-12T10:00:00Z"
        val recap = InsightRecap.calculate(listOf(note("own", "studio", monday, "one two three"), note("shared", TranscriptSource.SHARED, "2026-10-13T10:00:00Z", words(500))), now, utc)
        assertNotNull(recap); assertEquals(3L, recap!!.words); assertEquals(1, recap.takes)
        assertNull(InsightRecap.calculate(listOf(note("shared", TranscriptSource.SHARED_LOCAL, monday, words(50))), now, utc))
    }

    // Row 2: Themes and tone

    @Test fun `row 2 a shared note is never eligible or pending for themes and tone`() {
        sharedSources.forEach { source ->
            val shared = note("s", source); val own = note("o", "studio")
            assertFalse(source, LabelPacking.eligible(shared)); assertTrue(LabelPacking.eligible(own))
            assertEquals(listOf("o"), LabelPacking.pending(listOf(shared, own), emptyMap()).map { it.id })
            assertTrue(LabelPacking.pending(listOf(shared), emptyMap()).isEmpty())
        }
    }

    // Row 3: the personal voice sample picker

    @Test fun `row 3 a recording whose note is shared is not offered as a voice sample`() {
        val records = listOf("own", "shared-note", "linked").map { VoiceRecording(it, 1, 16_000, frames = 16_000) }
        val notes = listOf(
            note("own", "studio"), note("shared-note", TranscriptSource.SHARED),
            note("other-id", TranscriptSource.SHARED_LOCAL).copy(recordingId = "linked"),
        )
        val shared = sharedRecordingIds(notes)
        assertEquals(setOf("shared-note", "other-id", "linked"), shared)
        assertEquals(listOf("own"), voiceSampleCandidates(records, shared).map { it.id })
    }

    // Rows 4 to 6: the dictation pipeline, entered with a shared source

    private lateinit var repo: TranscriptRepository
    private class Mic : StudioAudioSource {
        lateinit var done: (CapturedAudio) -> Unit
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { done = onComplete }
        override fun stop() {}; override fun cancel() {}
    }
    private class Cleaner : DictationCleaner {
        var calls = 0
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++; return DictationCleanupResult(document.parts().joinToString("\n"), "cleaned", style = PolishStyles.LIGHT)
        }
    }
    private class Titles : TitleService {
        var calls = 0
        override suspend fun suggest(route: DictationCleanupRoute, text: String, language: String): String? { calls++; return "A title" }
    }
    private val link = Snippet("a", "my meeting link", "https://meet.example/abc", 1, 1)
    private fun startUp(spoken: String, cleaner: Cleaner, titles: Titles, index: SnippetIndex? = SnippetIndex.build(listOf(link), "snippet")): Pair<StudioController, Mic> {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ov-h-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "ov-v-${UUID.randomUUID()}.db"), cipher))
        val p = ProviderProfile("cleanup", "Cleanup", "text", "chat", "https://cleanup.local/v1", "model", allowNoKey = true)
        app.saveConnection(p, ""); PolishFlows.choose(app, true, p.id, p.model)
        val mic = Mic()
        val route = StudioRoute(false, "whisper-large-v3", "Fixture GPU", ServerConfig("https://speech.example", "whisper-large-v3", "auto", true, allowNoKey = true), automaticCleanup = CleanupRouting.capture(app))
        val c = main.own(StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText(spoken, language = "en") }, { route }, { true }, cleaner, titles = titles, snippets = { index })).also { controllers += it }
        return c to mic
    }
    private fun waitUntil(what: String, test: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) { dispatcher.scheduler.runCurrent(); if (test()) return; Thread.sleep(5) }
        fail(what)
    }
    private fun StudioController.take(mic: Mic, source: String) {
        start(copyOnReady = true, source = source); mic.done(CapturedAudio(audio)); waitUntil("ready for $source: ${state.value.phase} ${state.value.message}") { state.value.phase == StudioPhase.READY }
    }

    // One controller per test: the recording lease is process wide, so each source gets its own test.
    private fun snippetCase(source: String) = runTest(dispatcher) {
        val (c, mic) = startUp("send the snippet my meeting link now please", Cleaner(), Titles()); c.take(mic, source); repo.pendingWork().joinAll()
        val shared = !TranscriptSource.isOwnVoice(source)
        assertEquals(source, if (shared) 0 else 1, c.state.value.text!!.snippetsUsed)
        assertEquals(source, shared, "meet.example" !in repo.entries().single().text)
        assertEquals(source, repo.entries().single().source)
    }
    @Test fun `row 4 snippets are not expanded in a shared note`() = snippetCase(TranscriptSource.SHARED)
    @Test fun `row 4 snippets are not expanded in a shared note kept off the cloud`() = snippetCase(TranscriptSource.SHARED_LOCAL)
    @Test fun `row 4 snippets are expanded in an own voice note`() = snippetCase("studio")
    @Test fun `row 4 a whole take trigger in a shared note is left as spoken`() = runTest(dispatcher) {
        val (c, mic) = startUp("snippet my meeting link", Cleaner(), Titles()); c.take(mic, TranscriptSource.SHARED); repo.pendingWork().joinAll()
        assertEquals("snippet my meeting link", c.state.value.text!!.text); assertEquals(0, c.state.value.text!!.snippetsUsed)
    }

    private fun commandCase(source: String) = runTest(dispatcher) {
        app.appPrefs().edit().putBoolean("voice_commands_enabled", true).commit()
        val (c, _) = startUp("hello there", Cleaner(), Titles()); c.start(source = source)
        assertEquals(source, TranscriptSource.isOwnVoice(source), c.state.value.commandPhrase != null)
    }
    @Test fun `row 5 no voice command check for a shared note`() = commandCase(TranscriptSource.SHARED)
    @Test fun `row 5 no voice command check for a shared note kept off the cloud`() = commandCase(TranscriptSource.SHARED_LOCAL)
    @Test fun `row 5 the voice command check runs for an own voice note`() = commandCase("studio")

    private fun polishCase(source: String) = runTest(dispatcher) {
        val cleaner = Cleaner(); val (c, mic) = startUp(words(60), cleaner, Titles()); c.take(mic, source); repo.pendingWork().joinAll()
        val shared = !TranscriptSource.isOwnVoice(source)
        assertEquals(source, if (shared) 0 else 1, cleaner.calls)
        assertEquals(source, if (shared) "none" else "cleaned", repo.entries().single().cleanupOutcome)
    }
    @Test fun `row 6 polishing is off for a shared note`() = polishCase(TranscriptSource.SHARED)
    @Test fun `row 6 polishing is off for a shared note kept off the cloud`() = polishCase(TranscriptSource.SHARED_LOCAL)
    @Test fun `row 6 polishing is on for an own voice note`() = polishCase("studio")

    private fun titleCase(source: String) = runTest(dispatcher) {
        val titles = Titles(); val (c, mic) = startUp(words(60), Cleaner(), titles); c.take(mic, source); repo.pendingWork().joinAll()
        val shared = !TranscriptSource.isOwnVoice(source)
        assertEquals(source, if (shared) 0 else 1, titles.calls)
        assertEquals(source, if (shared) "" else "A title", repo.entries().single().title)
    }
    @Test fun `row 6 no automatic title for a shared note`() = titleCase(TranscriptSource.SHARED)
    @Test fun `row 6 no automatic title for a shared note kept off the cloud`() = titleCase(TranscriptSource.SHARED_LOCAL)
    @Test fun `row 6 an automatic title for an own voice note`() = titleCase("studio")

    // Row 7: the home widget's latest title

    @Test fun `row 7 the widget latest title skips shared notes`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.resetForTest()
        val r = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        kotlinx.coroutines.runBlocking {
            r.save(TranscriptEntry(id = "own", createdAt = 1_000, text = "my words", title = "Groceries"), r.policy())
            r.save(TranscriptEntry(id = "s1", createdAt = 2_000, text = "friend words", title = "Shared voice note, 2:00", source = TranscriptSource.SHARED), r.policy())
            r.save(TranscriptEntry(id = "s2", createdAt = 3_000, text = "friend words", title = "Shared voice note, 3 min", source = TranscriptSource.SHARED_LOCAL), r.policy())
        }
        assertEquals("Groceries", QuickWidget.latestTitle(app))
        kotlinx.coroutines.runBlocking { r.delete("own") }
        assertEquals("only shared notes: the widget says there are no notes", null, QuickWidget.latestTitle(app))
    }
}
