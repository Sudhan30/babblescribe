package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The note page must not jump when its title line loads. Where a title suggestion would go is read on an IO thread, and the line saying why Suggest
 * title is off (`title-note`) is inserted between the title and the text only when that read says "nothing to ask". Before the fix everything under the
 * title (the polish tabs, the text, what sits under it) moved down by that line a moment after the page opened. Each test holds the read behind a gate, measures the
 * text and the meta line under it, lets the read land and measures again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteTitleLineStaysPutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private lateinit var repo: TranscriptRepository
    private lateinit var note: TranscriptEntry
    private val savedRead = TitleButtonRoute.pageRead
    private var gate = CountDownLatch(0)
    private var readDone = CountDownLatch(0)

    private val ready = TitleButtonRoute.Ready(DictationCleanupRoute(profile = ProviderProfile("t", "T", "text", "chat", "https://t.example/v1", "m", allowNoKey = true)))

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        TitleButtonRoute.resetPageReadMemory(app)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ntl-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "ntlv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Plan")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }

    @After fun restore() { TitleButtonRoute.pageRead = savedRead; TitleButtonRoute.resetPageReadMemory(RuntimeEnvironment.getApplication()); gate.countDown(); RuntimeEnvironment.setFontScale(1f) }

    /** Holds the page's read until [release]. The read runs on the IO thread, so the gate blocks that thread and never the screen. */
    private fun hold(result: TitleButtonRoute) {
        gate = CountDownLatch(1); readDone = CountDownLatch(1)
        val mine = gate; val done = readDone
        TitleButtonRoute.pageRead = { _, _ -> check(mine.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)) { "the title route read was never released" }; result.also { done.countDown() } }
    }
    private fun release() = gate.countDown()
    /** Bumping this opens the note again from scratch: a new composition, so the read starts over. */
    private val opening = mutableIntStateOf(0)
    private var shown = false
    private fun open() {
        if (shown) { reopen(); compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle(); return }
        shown = true
        compose.setContent { BabbleFlowTheme(false) { key(opening.intValue) { NotePage(app, repo, listOf(note), note.id, {}, {}) } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }
    private fun reopen() { compose.runOnIdle { opening.intValue++ }; compose.waitForIdle() }
    /** Where the node starts and how big it is, as laid out: not clipped to the window, so a node below the fold is measured too. */
    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().let { Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
    private fun lineShown() = compose.onAllNodesWithTag("title-note").fetchSemanticsNodes().isNotEmpty()
    private fun landed() { release(); compose.waitUntilIdling { readDone.count == 0L }; compose.waitForIdle() }

    private fun assertNothingMovesWhenTheLineLoads(reason: String = TitleButtonRoute.NOTHING_CHOSEN) {
        hold(TitleButtonRoute.Unavailable(reason)); open()
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        assertFalse("the line must still be waiting for its read", lineShown())
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        assertEquals("the text moved when the title line loaded (reason: $reason)", text, bounds("transcript-text"))
        assertEquals("what sits under the text moved when the title line loaded (reason: $reason)", below, bounds("note-meta"))
        compose.onNodeWithTag("title-note").assertTextEquals(reason)
    }

    @Test fun `the text and what sits under it stay put when the title line loads on first open`() = assertNothingMovesWhenTheLineLoads()
    @Test fun `they stay put at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertNothingMovesWhenTheLineLoads() }
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `they stay put in landscape`() = assertNothingMovesWhenTheLineLoads()
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `they stay put in landscape at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertNothingMovesWhenTheLineLoads() }

    /**
     * The stand in holds the room of the line the read gives most often: the words for an unset connection, or the "paused" words while On this phone only is
     * on (a setting the page knows at once). The other reasons depend on what the read finds in the key store, so the page cannot know them first.
     */
    private fun assertTheLikelyReasonsFit() {
        assertNothingMovesWhenTheLineLoads(TitleButtonRoute.NOTHING_CHOSEN)
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        try { assertNothingMovesWhenTheLineLoads(TitleButtonRoute.PHONE_ONLY) } finally { app.appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit() }
    }
    @Test fun `the unset connection and the phone only reasons are as tall as the stand in`() = assertTheLikelyReasonsFit()
    @Test fun `the unset connection and the phone only reasons are as tall as the stand in at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertTheLikelyReasonsFit() }

    /** A rarer reason is a different length, so the page moves by the difference, once, and the line still says the real reason. Never by the whole line. */
    @Test fun `a rarer reason shows its own words and moves the page by the difference only`() {
        val full = run { hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open(); val t = bounds("note-meta").top; landed(); t }
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.CLOUD_OFF)); open()
        val waiting = bounds("note-meta").top
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        compose.onNodeWithTag("title-note").assertTextEquals(TitleButtonRoute.CLOUD_OFF)
        assertEquals("the stand in is the same room whatever the read will say", full, waiting, 0.5f)
        val shift = Math.abs(bounds("note-meta").top - waiting)
        assertTrue("a rarer reason must move the page by less than a whole line (moved $shift px)", shift < 73f)
    }

    /**
     * A person whose route is ready sees no line. With nothing stored (the first open after an install or after this update) the page cannot know that,
     * so it holds the row and gives it back once. This test names that one rise, so nobody mistakes it for a leftover; the next tests show it never happens again.
     */
    @Test fun `with a route ready no line is shown and the very first open with nothing stored gives the reserved row back once`() {
        hold(ready); open()
        val waiting = bounds("note-meta")
        landed(); compose.waitUntilIdling { compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(lineShown())
        assertTrue("the loaded page must not keep the reserved row", bounds("note-meta").top < waiting.top)
    }

    /** After one read found a route ready, every later open of the page reserves nothing and moves nothing when its read lands. */
    @Test fun `once a route was read ready the next opens move nothing`() {
        hold(ready); open(); landed()
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle()
        val loaded = bounds("note-meta")
        repeat(2) {
            hold(ready); open()
            assertEquals("a later open must not reserve the row", loaded, bounds("note-meta"))
            assertEquals(loaded.top, bounds("note-meta").top, 0f)
            landed(); compose.waitUntilIdling { compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle()
            assertEquals("the page moved when the read landed on a later open", loaded, bounds("note-meta"))
            assertFalse(lineShown())
        }
    }

    /** Where the last read found nothing to ask, the next open still holds the row, so the line arrives without moving anything. */
    @Test fun `once a route was read unavailable the next open still holds the row`() {
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open(); landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        assertNothingMovesWhenTheLineLoads()
    }

    /** The memory is one yes or no kept in the process: a setup that changed from ready to unavailable moves the page once, by the line, and the next open holds it. */
    @Test fun `a setup that stops being ready shows its line once and the next open holds the room`() {
        hold(ready); open(); landed(); compose.waitUntilIdling { compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle()
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open()
        val before = bounds("note-meta").top
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        assertTrue("the line is inserted once, pushing the page down", bounds("note-meta").top > before)
        assertNothingMovesWhenTheLineLoads()
    }

    private fun readyLoaded() { compose.waitUntilIdling { compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle() }
    private fun stored(): Any? = app.appPrefs().all[TitleButtonRoute.LAST_READ_READY_PREF]
    /** A start of the app: the process forgets what it held in memory, the preferences stay. */
    private fun startOfTheApp() { TitleButtonRoute.forgetMemoryOnly() }

    /** What is kept is only a yes or no, never the route it came from (a route carries the connection to a provider), and it is the one key this answer owns. */
    @Test fun `what is kept is a yes or no and not the route`() {
        assertNull(TitleButtonRoute.lastPageReadWasReady(app)); assertNull(stored())
        hold(ready); open(); landed()
        assertEquals(true, TitleButtonRoute.lastPageReadWasReady(app)); assertEquals(true, stored())
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open(); landed()
        assertEquals(false, TitleButtonRoute.lastPageReadWasReady(app)); assertEquals(false, stored())
        assertTrue("the stored answer must be a boolean and nothing else", app.appPrefs().all.filterKeys { it == TitleButtonRoute.LAST_READ_READY_PREF }.values.all { it is Boolean })
    }

    /** The point of keeping it: after a start of the app a person whose route is ready sees no rise on the first note they open. */
    @Test fun `after a start of the app a ready route's first open moves nothing`() {
        hold(ready); open(); landed(); readyLoaded()
        val loaded = bounds("note-meta")
        startOfTheApp()
        hold(ready); reopen(); compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle()
        assertEquals("the first open after a start must not reserve the row", loaded, bounds("note-meta"))
        landed(); readyLoaded()
        assertEquals("the page moved when the read landed on the first open after a start", loaded, bounds("note-meta"))
        assertFalse(lineShown())
    }

    /** An answer of unavailable also survives a start: the row is still held, so the line arrives without moving anything. */
    @Test fun `after a start of the app an unavailable answer still holds the row`() {
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open(); landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        startOfTheApp()
        assertNothingMovesWhenTheLineLoads()
    }

    /** A setup that changes across a start moves the page once (the old answer was wrong), and the open after that follows the new answer. */
    @Test fun `a setup that changed since the last start moves once and then follows`() {
        hold(ready); open(); landed(); readyLoaded()
        startOfTheApp()
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open()
        val before = bounds("note-meta").top
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        assertTrue("the line is inserted once, pushing the page down", bounds("note-meta").top > before)
        assertEquals(false, stored())
        startOfTheApp()
        assertNothingMovesWhenTheLineLoads()
    }

    /** The preference is written only when the answer changes: an unchanged answer leaves it alone (it is removed behind the cache here, and must stay removed). */
    @Test fun `an unchanged answer writes nothing`() {
        TitleButtonRoute.notePageRead(app, ready)
        assertEquals(true, stored())
        app.appPrefs().edit().remove(TitleButtonRoute.LAST_READ_READY_PREF).commit()
        TitleButtonRoute.notePageRead(app, ready)
        assertNull("an unchanged answer was written again", stored())
        TitleButtonRoute.notePageRead(app, TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN))
        assertEquals(false, stored())
    }

    /** It is a layout hint and never part of a backup: the backup writes an allowlist of settings, and none of it is this key. */
    @Test fun `the hint never reaches a backup and a restore leaves it alone`() {
        TitleButtonRoute.notePageRead(app, ready)
        val json = BackupArchive.settings(app.appPrefs()).toString()
        assertFalse("the layout hint leaked into the backup", json.contains(TitleButtonRoute.LAST_READ_READY_PREF))
        assertTrue(BackupArchive.applySettings(app.appPrefs(), org.json.JSONObject().put(TitleButtonRoute.LAST_READ_READY_PREF, false)))
        assertEquals("a restore must not apply the hint", true, stored())
    }

    /** The page is the same once loaded whether or not the read was slow: the first open and an open after the answer is known meet at the same place. */
    @Test fun `once loaded the page is where it would be with no wait`() {
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open()
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        val slow = bounds("note-meta")
        TitleButtonRoute.pageRead = { _, _ -> TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN) }
        reopen()
        compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        assertEquals(slow, bounds("note-meta"))
    }

    /** What the screen reader walks holds the line only when it is real. */
    @Test fun `the stand in is invisible to the screen reader`() {
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open()
        assertFalse(lineShown())
        compose.onAllNodesWithText(TitleButtonRoute.NOTHING_CHOSEN, substring = true).assertCountEquals(0)
        landed(); compose.waitUntilIdling { lineShown() }
        compose.onNodeWithTag("title-note").assertTextEquals(TitleButtonRoute.NOTHING_CHOSEN)
    }

    /** The stand in takes the line's room but draws nothing: where the line will be, the pending page is the plain background. */
    @Test fun `the stand in draws nothing where the line will be`() {
        hold(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)); open()
        val pending = compose.onRoot().captureToImage().let { img -> IntArray(img.width * img.height).also { img.readPixels(it) } to img.width }
        landed(); compose.waitUntilIdling { lineShown() }; compose.waitForIdle()
        val box = bounds("title-note")
        val (px, width) = pending
        val background = px[box.top.toInt() * width + 1]
        var inked = 0
        for (y in box.top.toInt() until box.bottom.toInt()) for (x in box.left.toInt() until box.right.toInt()) if (px[y * width + x] != background) inked++
        assertEquals("the stand in drew $inked pixels where the line goes", 0, inked)
        val real = compose.onRoot().captureToImage().let { img -> IntArray(img.width * img.height).also { img.readPixels(it) } }
        assertTrue("the real line draws ink in its box", (box.top.toInt() until box.bottom.toInt()).any { y -> (box.left.toInt() until box.right.toInt()).any { x -> real[y * width + x] != background } })
    }
}
