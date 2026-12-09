package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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

/** The quick filter chips on Notes: each chip, chip plus search, the empty state with Show all notes, the share flag, TalkBack state and 2.0 text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotesFilterChipsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private val now = System.currentTimeMillis()

    private fun note(id: String, source: String = "studio", pinned: Boolean = false, text: String = "words of $id") =
        TranscriptEntry(id = id, createdAt = now - 1_000, text = text, source = source, pinned = pinned)
    private val entries = listOf(
        note("plain", text = "grocery list"), note("pin", pinned = true, text = "pinned idea"),
        note("meet", source = "meeting", text = "budget meeting"), note("share", source = TranscriptSource.SHARED, text = "shared grocery clip"),
        note("local", source = TranscriptSource.SHARED_LOCAL, text = "kept off cloud"),
    )

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nf-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }

    private fun show(list: List<TranscriptEntry> = entries, shareAudio: Boolean = true) {
        val app = compose.activity
        compose.setContent {
            BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, list, WeeklyScorecard(), false, "", {}, shareAudioEnabled = shareAudio) }
        }
        compose.waitForIdle()
    }
    private fun showLive(list: MutableState<List<TranscriptEntry>>, shareAudio: Boolean = true) {
        val app = compose.activity
        compose.setContent {
            BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, list.value, WeeklyScorecard(), false, "", {}, shareAudioEnabled = shareAudio) }
        }
        compose.waitForIdle()
    }
    private fun chip(name: String) = compose.onNodeWithTag("notes-filter-$name")
    private fun shown(vararg texts: String) = texts.forEach { compose.onNodeWithText(it, substring = true).assertExists() }
    private fun hidden(vararg texts: String) = texts.forEach { compose.onNodeWithText(it, substring = true).assertDoesNotExist() }

    @Test fun allIsTheDefaultAndShowsEveryNote() {
        show()
        chip("all").assertIsSelected();chip("pinned").assertIsNotSelected()
        shown("grocery list", "pinned idea", "budget meeting", "shared grocery clip", "kept off cloud")
    }
    @Test fun pinnedShowsOnlyPinnedNotes() {
        show();chip("pinned").performClick();compose.waitForIdle()
        shown("pinned idea");hidden("grocery list", "budget meeting", "shared grocery clip")
        chip("pinned").assertIsSelected();chip("all").assertIsNotSelected()
    }
    @Test fun meetingsShowsOnlyMeetingNotes() {
        show();chip("meetings").performClick();compose.waitForIdle()
        shown("budget meeting");hidden("grocery list", "pinned idea", "shared grocery clip")
    }
    @Test fun sharedAudioShowsBothSharedSourcesAndNothingElse() {
        show();chip("shared").performClick();compose.waitForIdle()
        shown("shared grocery clip", "kept off cloud");hidden("grocery list", "pinned idea", "budget meeting")
    }
    @Test fun aChipCombinesWithTheSearchText() {
        show();chip("shared").performClick()
        compose.onNodeWithText("Search your notes").performTextInput("grocery");compose.waitForIdle()
        shown("shared grocery clip");hidden("kept off cloud", "grocery list")
    }
    @Test fun aFilterThatMatchesNothingSaysSoAndShowAllNotesRestoresTheList() {
        val list = mutableStateOf(listOf(note("a", text = "alpha"), note("b", pinned = true, text = "beta")))
        showLive(list)
        chip("pinned").performClick();compose.waitForIdle()
        shown("beta");hidden("alpha")
        // The pinned note is unpinned (or deleted) while the Pinned chip is chosen.
        list.value = listOf(note("a", text = "alpha"), note("b", text = "beta"))
        compose.waitForIdle()
        compose.onNodeWithText("No notes match this filter.").assertExists()
        hidden("alpha", "beta")
        chip("pinned").assertExists().assertIsSelected();chip("all").assertExists()
        compose.onNodeWithTag("filter-show-all").performClick();compose.waitForIdle()
        shown("alpha", "beta")
        compose.onNodeWithText("No notes match this filter.").assertDoesNotExist()
        // Back on All with nothing pinned: the chip row is gone, there is nothing left to choose between.
        compose.onNodeWithTag("notes-filter-chips").assertDoesNotExist()
    }
    @Test fun aChosenChipWhoseNotesWereDeletedStaysAndAllSwitchesBack() {
        val list = mutableStateOf(listOf(note("a", text = "alpha"), note("m", source = "meeting", text = "standup")))
        showLive(list)
        chip("meetings").performClick();compose.waitForIdle()
        list.value = listOf(note("a", text = "alpha"))
        compose.waitForIdle()
        chip("meetings").assertExists().assertIsSelected()
        chip("all").performClick();compose.waitForIdle()
        shown("alpha");chip("meetings").assertDoesNotExist();compose.onNodeWithTag("notes-filter-chips").assertDoesNotExist()
    }
    @Test fun onlyPlainNotesShowNoChipRowAtAll() {
        show(listOf(note("a", text = "alpha"), note("b", text = "beta")))
        compose.onNodeWithTag("notes-filter-chips").assertDoesNotExist()
        listOf("all", "pinned", "meetings", "shared").forEach { chip(it).assertDoesNotExist() }
        shown("alpha", "beta")
    }
    @Test fun aPinnedNoteShowsAllAndPinnedButNotMeetings() {
        show(listOf(note("a", text = "alpha"), note("b", pinned = true, text = "beta")))
        chip("all").assertExists();chip("pinned").assertExists();chip("meetings").assertDoesNotExist();chip("shared").assertDoesNotExist()
    }
    @Test fun aMeetingNoteShowsTheMeetingsChipOnly() {
        show(listOf(note("a", text = "alpha"), note("m", source = "meeting", text = "standup")))
        chip("all").assertExists();chip("meetings").assertExists();chip("pinned").assertDoesNotExist();chip("shared").assertDoesNotExist()
    }
    @Test fun theSharedChipNeedsBothTheFlagAndASharedNote() {
        val withShared = listOf(note("a", text = "alpha"), note("s", source = TranscriptSource.SHARED, text = "clip"))
        show(withShared, shareAudio = true)
        chip("shared").assertExists()
    }
    @Test fun theSharedChipIsAbsentWithTheFlagOnButNoSharedNote() {
        show(listOf(note("a", text = "alpha"), note("b", pinned = true, text = "beta")), shareAudio = true)
        chip("shared").assertDoesNotExist();chip("pinned").assertExists()
    }
    @Test fun searchPlusChipWithNoMatchOffersShowAllNotes() {
        show();chip("pinned").performClick()
        compose.onNodeWithText("Search your notes").performTextInput("zzz");compose.waitForIdle()
        compose.onNodeWithText("Show all notes").performClick();compose.waitForIdle()
        chip("all").assertIsSelected();shown("grocery list", "pinned idea")
    }
    @Test fun theSharedAudioChipIsHiddenWhenShareAudioIsOff() {
        show(shareAudio = false)
        chip("shared").assertDoesNotExist()
        listOf("all", "pinned", "meetings").forEach { chip(it).assertExists() }
        shown("shared grocery clip")
    }
    @Test fun theSharedAudioChipShowsWhenShareAudioIsOn() { show(); chip("shared").assertExists() }

    @Config(fontScale = 2f)
    @Test fun chipsWrapWithoutClippingAtTwiceTheTextSize() {
        show()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val density = compose.activity.resources.displayMetrics.density
        listOf("all", "pinned", "meetings", "shared").forEach { name ->
            chip(name).assertIsDisplayed()
            val b = chip(name).fetchSemanticsNode().boundsInRoot
            assertTrue("$name chip inside the screen width", b.left >= root.left - 0.5f && b.right <= root.right + 0.5f)
            assertTrue("$name chip is at least 48dp tall: ${b.height / density}", b.height / density >= 47.5f)
        }
        val tops = listOf("all", "pinned", "meetings", "shared").map { chip(it).fetchSemanticsNode().boundsInRoot.top }.toSet()
        assertTrue("chips wrap onto more than one row at 2.0 text", tops.size > 1)
    }
}
