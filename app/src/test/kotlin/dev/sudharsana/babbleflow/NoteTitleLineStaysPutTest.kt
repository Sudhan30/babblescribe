package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
 * The note page must not jump when its Suggest title row comes or goes. Where a title suggestion would go is read on an IO thread. With a route ready the
 * row shows the button; with none it shows nothing (no greyed out button and no reason line, ADR-006 section 3 as amended 2026-12-09). The page keeps the
 * row's room, drawn invisible with nothing for the screen reader, while the read is out and the last read was ready or never kept, while the page
 * was opened in a Private session, and for the rest of an open once the row was drawn or held. So the text and what sits under it stay where they are when the read lands and when
 * the route turns ready or stops being ready with the page open. Each test holds the read behind a gate, measures, lets the read land and measures again.
 * The one rise left is named in `a setup that became ready since the last read shows its button once`; its other form, a setup that becomes ready while a page
 * that found none stays open, is pinned in `a route that turns ready while the page is open, after a kept no, shows its button once`.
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
    private var notes by mutableStateOf(listOf<TranscriptEntry>())

    private val ready = TitleButtonRoute.Ready(DictationCleanupRoute(profile = ProviderProfile("t", "T", "text", "chat", "https://t.example/v1", "m", allowNoKey = true)))
    private val none = TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN)

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        TitleButtonRoute.resetPageReadMemory(app)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ntl-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "ntlv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Plan")
        notes = listOf(note)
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
    private var vm: StudioViewModel? = null
    private fun open() {
        if (shown) { reopen(); compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle(); return }
        shown = true
        compose.setContent { BabbleFlowTheme(false) { key(opening.intValue) { NotePage(app, repo, notes, note.id, {}, {}, controller = vm) } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }
    private fun reopen() { compose.runOnIdle { opening.intValue++ }; compose.waitForIdle() }
    /** Where the node starts and how big it is, as laid out: not clipped to the window, so a node below the fold is measured too. */
    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().let { Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
    private fun lineShown() = compose.onAllNodesWithTag("title-note").fetchSemanticsNodes().isNotEmpty()
    private fun buttonShown() = compose.onAllNodesWithTag("suggest-title").fetchSemanticsNodes().isNotEmpty()
    private fun buttonOn() = compose.onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    private fun landed() { release(); compose.waitUntilIdling { readDone.count == 0L }; compose.waitForIdle() }
    private fun readyLoaded() { compose.waitUntilIdling { buttonOn() }; compose.waitForIdle() }
    private fun stored(): Any? = app.appPrefs().all[TitleButtonRoute.LAST_READ_READY_PREF]
    /** A start of the app: the process forgets what it held in memory, the preferences stay. */
    private fun startOfTheApp() { TitleButtonRoute.forgetMemoryOnly() }
    /** Nothing about why a title cannot be written is drawn or read out, whatever the reason. */
    private fun assertNothingSaysWhy() {
        assertFalse("a reason line is drawn", lineShown())
        for (why in listOf(TitleButtonRoute.NOTHING_CHOSEN, TitleButtonRoute.CLOUD_OFF, TitleButtonRoute.PHONE_ONLY))
            compose.onAllNodesWithText(why, substring = true).assertCountEquals(0)
    }

    /** With nothing kept, the row's room is held from the first frame, so a read that finds no route moves nothing and draws nothing. */
    private fun assertNothingMovesWhenTheReadLands(reason: TitleButtonRoute.Unavailable = none) {
        hold(reason); open()
        val title = bounds("transcript-title"); val text = bounds("transcript-text"); val below = bounds("note-meta")
        assertFalse("no button before the read", buttonShown()); assertNothingSaysWhy()
        landed(); compose.waitForIdle()
        assertFalse("no button when no route can write a title (reason: ${reason.reason})", buttonShown()); assertNothingSaysWhy()
        assertEquals("the title moved when the read landed (reason: ${reason.reason})", title, bounds("transcript-title"))
        assertEquals("the text moved when the read landed (reason: ${reason.reason})", text, bounds("transcript-text"))
        assertEquals("what sits under the text moved when the read landed (reason: ${reason.reason})", below, bounds("note-meta"))
    }

    @Test fun `no button and no reason are drawn when nothing can write a title and nothing moves when the read lands`() = assertNothingMovesWhenTheReadLands()
    @Test fun `the same at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertNothingMovesWhenTheReadLands() }
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `the same in landscape`() = assertNothingMovesWhenTheReadLands()
    @Test @Config(qualifiers = "w892dp-h412dp-xhdpi") fun `the same in landscape at font scale 2`() { RuntimeEnvironment.setFontScale(2f); assertNothingMovesWhenTheReadLands() }
    @Test fun `every reason is the same room and none is drawn`() {
        for (r in listOf(TitleButtonRoute.Unavailable(TitleButtonRoute.NOTHING_CHOSEN), TitleButtonRoute.Unavailable(TitleButtonRoute.CLOUD_OFF), TitleButtonRoute.Unavailable(TitleButtonRoute.PHONE_ONLY))) {
            TitleButtonRoute.resetPageReadMemory(app); assertNothingMovesWhenTheReadLands(r)
        }
    }

    /** With nothing kept and a route ready, the invisible stand in becomes the button in the same place: nothing moves. */
    @Test fun `with nothing kept a route that is ready shows its button and moves nothing`() {
        hold(ready); open()
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        assertFalse(buttonShown())
        landed(); readyLoaded()
        assertEquals(text, bounds("transcript-text")); assertEquals("the page moved when the button came", below, bounds("note-meta"))
        assertFalse(lineShown())
    }

    /** After one read found a route ready, every later open draws the button (off until the read lands) and moves nothing when the read lands. */
    @Test fun `once a route was read ready the next opens move nothing`() {
        hold(ready); open(); landed(); readyLoaded()
        val loaded = bounds("note-meta")
        repeat(2) {
            hold(ready); open()
            assertTrue("the button is drawn from the first frame", buttonShown()); compose.onNodeWithTag("suggest-title").assertIsNotEnabled()
            assertEquals("a later open must not move the page", loaded, bounds("note-meta"))
            landed(); readyLoaded()
            assertEquals("the page moved when the read landed on a later open", loaded, bounds("note-meta"))
            assertFalse(lineShown())
        }
    }

    /** A setup that stopped being ready: the button goes and the page keeps the room for this open, so nothing moves. */
    @Test fun `a route that stops being ready takes the button away and moves nothing`() {
        hold(ready); open(); landed(); readyLoaded()
        val loaded = bounds("note-meta")
        hold(none); open()
        assertTrue(buttonShown()); assertEquals(loaded, bounds("note-meta"))
        landed(); compose.waitUntilIdling { !buttonShown() }; compose.waitForIdle()
        assertEquals("the page moved when the button went", loaded, bounds("note-meta"))
        assertNothingSaysWhy()
        assertEquals(false, stored())
    }

    /** Where the last read found nothing, the next open draws nothing and holds nothing: the page is one row shorter than the held one, and still moves nothing. */
    @Test fun `once a route was read unavailable the next open holds no room and moves nothing`() {
        hold(none); open(); landed(); compose.waitForIdle()
        val held = bounds("note-meta")
        hold(none); open()
        val shorter = bounds("note-meta")
        assertTrue("the row's room must be given back on the next open (held ${held.top}, now ${shorter.top})", shorter.top < held.top)
        landed(); compose.waitForIdle()
        assertEquals("the page moved when the read landed", shorter, bounds("note-meta"))
        assertFalse(buttonShown()); assertNothingSaysWhy()
    }

    /** The one rise: a read that found no route last time and a route ready now. The button comes once, the answer is kept, and the next open moves nothing. */
    @Test fun `a setup that became ready since the last read shows its button once`() {
        hold(none); open(); landed(); compose.waitForIdle()
        hold(ready); open()
        val before = bounds("note-meta").top
        assertFalse("nothing is drawn while the read is out", buttonShown())
        landed(); readyLoaded()
        assertTrue("the button is drawn once, pushing the page down", bounds("note-meta").top > before)
        assertEquals(true, stored())
        val loaded = bounds("note-meta")
        hold(ready); open(); assertEquals(loaded, bounds("note-meta")); landed(); readyLoaded(); assertEquals(loaded, bounds("note-meta"))
    }

    /**
     * Nothing was kept from an earlier read (a first open), so the room is held from the first frame and stays held for the rest of the open: a route that
     * turns ready later (the title changed, so the page reads again) takes the held room and moves nothing. This is not the usual state of a person with no
     * route, whose last read is a kept no: see `a route that turns ready while the page is open, after a kept no, shows its button once`.
     */
    @Test fun `with nothing kept a route that turns ready while the page is open moves nothing`() {
        hold(none); open(); landed(); compose.waitForIdle()
        assertFalse(buttonShown())
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        TitleButtonRoute.pageRead = { _, _ -> ready }
        notes = listOf(note.copy(title = "Plan B")); compose.waitForIdle()
        readyLoaded()
        assertEquals(text, bounds("transcript-text")); assertEquals("the page moved when the route turned ready", below, bounds("note-meta"))
    }

    /**
     * The limit of the above, pinned so the page text and the code agree. The usual state of a person with no route: the last read was a kept no, so the
     * page holds nothing. If the setup becomes ready while that page stays open and the title then changes (the only time the page reads again), the button
     * row is inserted once, between the title and the text, and the text and what is under it move down by that row. Rare (the setup must change under an open note), and the
     * room is not held in the usual state on purpose: holding it would leave a blank row under every note for everyone who has no route.
     */
    @Test fun `a route that turns ready while the page is open, after a kept no, shows its button once`() {
        TitleButtonRoute.notePageRead(app, none)
        TitleButtonRoute.pageRead = { _, _ -> none }
        open(); compose.waitForIdle()
        assertFalse(buttonShown()); assertNothingSaysWhy()
        val title = bounds("transcript-title"); val text = bounds("transcript-text"); val below = bounds("note-meta")
        TitleButtonRoute.pageRead = { _, _ -> ready }
        notes = listOf(note.copy(title = "Plan B")); compose.waitForIdle()
        readyLoaded()
        assertEquals("the title must not move", title, bounds("transcript-title"))
        assertTrue("the button row is inserted once, between the title and the text, pushing both down", bounds("transcript-text").top > text.top)
        assertTrue("what is under the text moves with it", bounds("note-meta").top > below.top)
        assertFalse(lineShown())
        assertEquals(true, stored())
    }

    /** The same for a route that stops being ready while the page is open. */
    @Test fun `a route that stops being ready while the page is open moves nothing`() {
        hold(ready); open(); landed(); readyLoaded()
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        TitleButtonRoute.pageRead = { _, _ -> none }
        notes = listOf(note.copy(title = "Plan B")); compose.waitUntilIdling { !buttonShown() }; compose.waitForIdle()
        assertEquals(text, bounds("transcript-text")); assertEquals("the page moved when the route stopped being ready", below, bounds("note-meta"))
        assertNothingSaysWhy()
    }

    private fun studio(): StudioViewModel {
        val c = StudioController(app, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
        return StudioViewModel(c, false)
    }

    /**
     * A Private session makes the route unavailable and ending it may make it ready again, so the room is held while one is on even when the last read found
     * none. Here the last read found none (the page holds nothing otherwise), the page opens in a Private session, and the session ends with the page open.
     */
    @Test fun `a route that turns ready when a Private session ends moves nothing`() {
        TitleButtonRoute.notePageRead(app, none)
        val v = studio(); v.privateSession(true); vm = v
        TitleButtonRoute.pageRead = { _, privateTake -> if (privateTake) none else ready }
        open(); compose.waitForIdle()
        assertFalse(buttonShown())
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        compose.runOnIdle { v.privateSession(false) }
        readyLoaded()
        assertEquals(text, bounds("transcript-text")); assertEquals("the page moved when the Private session ended", below, bounds("note-meta"))
    }

    /**
     * The room for a Private session is held only for a page opened in one. Where the last read found none and the page opened outside a session, a session
     * that starts with the page open holds nothing (a route that was ready had already drawn the row), so nothing under the title moves, now or when it ends.
     */
    @Test fun `a Private session that starts while the page is open with no route moves nothing`() {
        TitleButtonRoute.notePageRead(app, none)
        val v = studio(); vm = v
        TitleButtonRoute.pageRead = { _, _ -> none }
        open(); compose.waitForIdle()
        val text = bounds("transcript-text"); val below = bounds("note-meta")
        compose.runOnIdle { v.privateSession(true) }; compose.waitForIdle()
        assertFalse(buttonShown()); assertNothingSaysWhy()
        assertEquals(text, bounds("transcript-text")); assertEquals("the page moved when a Private session started", below, bounds("note-meta"))
        compose.runOnIdle { v.privateSession(false) }; compose.waitForIdle()
        assertEquals("the page moved when the Private session ended", below, bounds("note-meta"))
    }

    /** What is kept is only a yes or no, never the route it came from (a route carries the connection to a provider), and it is the one key this answer owns. */
    @Test fun `what is kept is a yes or no and not the route`() {
        assertNull(TitleButtonRoute.lastPageReadWasReady(app)); assertNull(stored())
        hold(ready); open(); landed()
        assertEquals(true, TitleButtonRoute.lastPageReadWasReady(app)); assertEquals(true, stored())
        hold(none); open(); landed()
        assertEquals(false, TitleButtonRoute.lastPageReadWasReady(app)); assertEquals(false, stored())
        assertTrue("the stored answer must be a boolean and nothing else", app.appPrefs().all.filterKeys { it == TitleButtonRoute.LAST_READ_READY_PREF }.values.all { it is Boolean })
    }

    /** The point of keeping it: after a start of the app a person whose route is ready sees no change on the first note they open. */
    @Test fun `after a start of the app a ready route's first open moves nothing`() {
        hold(ready); open(); landed(); readyLoaded()
        val loaded = bounds("note-meta")
        startOfTheApp()
        hold(ready); reopen(); compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle()
        assertEquals("the first open after a start must not move", loaded, bounds("note-meta"))
        landed(); readyLoaded()
        assertEquals("the page moved when the read landed on the first open after a start", loaded, bounds("note-meta"))
    }

    /** An answer of unavailable also survives a start: the next open holds no room and draws nothing. */
    @Test fun `after a start of the app an unavailable answer still holds no room`() {
        hold(none); open(); landed(); compose.waitForIdle()
        val held = bounds("note-meta").top
        startOfTheApp()
        hold(none); open()
        assertTrue(bounds("note-meta").top < held)
        landed(); compose.waitForIdle()
        assertFalse(buttonShown()); assertNothingSaysWhy()
    }

    /** The preference is written only when the answer changes: an unchanged answer leaves it alone (it is removed behind the cache here, and must stay removed). */
    @Test fun `an unchanged answer writes nothing`() {
        TitleButtonRoute.notePageRead(app, ready)
        assertEquals(true, stored())
        app.appPrefs().edit().remove(TitleButtonRoute.LAST_READ_READY_PREF).commit()
        TitleButtonRoute.notePageRead(app, ready)
        assertNull("an unchanged answer was written again", stored())
        TitleButtonRoute.notePageRead(app, none)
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

    /** What the screen reader walks holds the button only when it is real: the held room says nothing and offers nothing to tap. */
    @Test fun `the held room is invisible to the screen reader`() {
        hold(none); open(); landed(); compose.waitForIdle()
        compose.onAllNodesWithText(app.getString(R.string.note_suggest_title)).assertCountEquals(0)
        assertFalse(buttonShown())
        assertNothingSaysWhy()
    }

    /** The held room takes the button's place but draws nothing: where the button would be, the page is the plain background. */
    @Test fun `the held room draws nothing`() {
        hold(none); open(); landed(); compose.waitForIdle()
        val title = bounds("transcript-title"); val text = bounds("transcript-text")
        val dp = app.resources.displayMetrics.density
        val top = title.bottom.toInt() + (4 * dp).toInt() + 1; val bottom = top + (44 * dp).toInt()
        assertTrue("the page keeps a row between the title and the text", text.top - title.bottom >= 48 * dp)
        val img = compose.onRoot().captureToImage(); val px = IntArray(img.width * img.height).also { img.readPixels(it) }
        val background = px[top * img.width + 1]
        var inked = 0
        for (y in top until bottom) for (x in 0 until img.width) if (px[y * img.width + x] != background) inked++
        assertEquals("the held room drew $inked pixels", 0, inked)
    }
}
