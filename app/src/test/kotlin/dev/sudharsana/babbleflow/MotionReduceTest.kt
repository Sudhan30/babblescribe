package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.animation.core.SnapSpec
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.rememberReducedMotion
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.BabbleMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

/** Motion rules (docs/UI-THEME.md, Motion): every spec snaps under reduce motion, swipe to pin pins and unpins with named actions, and audio only rows cannot be pinned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MotionReduceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var repo: TranscriptRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val now = System.currentTimeMillis()
    private var entries by mutableStateOf<List<TranscriptEntry>>(emptyList())

    private class Fake : NotesIndexSource {
        val recs = linkedMapOf<String, VoiceRecording>()
        override suspend fun notes(): List<TranscriptEntry> = emptyList()
        override fun recordingIds() = recs.keys.toList()
        override fun stamp(id: String) = recs[id]?.hashCode()?.toLong() ?: 0L
        override fun read(id: String) = recs[id]
        override fun repair(id: String): VoiceRecording? = recs[id]
        override fun meetings(): Map<String, MeetingRecord> = emptyMap()
        override fun liveIds() = emptySet<String>()
        override val changes: Flow<Long> = MutableSharedFlow(extraBufferCapacity = 8)
        override val recording: StateFlow<Boolean> = MutableStateFlow(false)
    }

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "mr-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
    }
    @After fun stop() { scope.cancel() }

    private fun note(i: Int) = TranscriptEntry(id = "n$i", createdAt = now - i * 3_600_000L, text = "words of n$i")
    private fun store(vararg notes: TranscriptEntry) = runBlocking { notes.forEach { repo.save(it, repo.policy()) } }
    private fun show(index: NotesIndexHolder? = null) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { HistoryScreen(app, app.appPrefs(), repo, entries, WeeklyScorecard(), false, "", {}, index = index) } }
        compose.waitForIdle()
    }
    private fun pinnedInStore(id: String) = runBlocking { repo.entries() }.first { it.id == id }.pinned
    private fun refresh() { entries = runBlocking { repo.entries() } }
    private fun swipeRight(tag: String) = compose.onNodeWithTag(tag).performTouchInput { swipeRight() }
    private fun actionLabels(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    @Test fun `every new spec snaps with reduce motion on`() {
        assertNull("animateItem gets no spec", BabbleMotion.listItem<Float>(true))
        assertTrue(BabbleMotion.button<Float>(true) is SnapSpec)
        assertTrue(BabbleMotion.spatial<Float>(true) is SnapSpec)
        assertTrue(BabbleMotion.effects<Float>(true) is SnapSpec)
        assertNotNull(BabbleMotion.listItem<Float>(false))
        assertFalse(BabbleMotion.button<Float>(false) is SnapSpec)
    }

    @Test fun `the Android animator scale of zero reads as reduce motion`() {
        android.provider.Settings.Global.putFloat(compose.activity.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        var reduced = false
        compose.setContent { reduced = rememberReducedMotion() }
        compose.waitForIdle()
        assertTrue(reduced)
    }

    @Test fun `swiping a note row pins it and swiping again unpins it`() {
        store(note(0), note(1))
        refresh()
        show()
        assertFalse(pinnedInStore("n1"))
        swipeRight("swipe-note:n1")
        compose.waitUntilIdling { pinnedInStore("n1") }
        refresh()
        compose.waitForIdle()
        compose.onAllNodesWithText("Pinned").filter(!hasTestTag("notes-filter-pinned")).assertCountEquals(1)
        swipeRight("swipe-note:n1")
        compose.waitUntilIdling { !pinnedInStore("n1") }
    }

    @Test fun `a note row names Pin and Unpin for TalkBack and the action works`() {
        store(note(0), note(1))
        refresh()
        show()
        assertEquals(listOf("Pin"), actionLabels("transcript-n0"))
        val action = compose.onNodeWithTag("transcript-n0").fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        compose.runOnUiThread { action.action() }
        compose.waitUntilIdling { pinnedInStore("n0") }
        refresh()
        compose.waitForIdle()
        assertEquals(listOf("Unpin"), actionLabels("transcript-n0"))
    }

    @Test fun `an audio only row cannot be swiped to pin and offers no pin action`() {
        val source = Fake().apply { recs["r1"] = VoiceRecording("r1", now - 5_000, 16000, frames = 16000L * 12, status = "saved") }
        val holder = NotesIndexHolder(scope, source, 10, Dispatchers.Unconfined).also { it.start(); runBlocking { it.refresh() } }
        store(note(0))
        refresh()
        show(holder)
        compose.waitUntilIdling { compose.onAllNodesWithTag("take-r1").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithTag("swipe-take:r1").assertCountEquals(0)
        assertEquals(emptyList<String>(), actionLabels("take-r1"))
        swipeRight("take-r1")
        compose.waitForIdle()
        assertFalse(pinnedInStore("n0"))
    }

    @Test fun `removing a row above the reader with animation on keeps the scroll position`() {
        store(*Array(60) { note(it) })
        refresh()
        show()
        compose.onNode(hasScrollAction()).performScrollToNode(SemanticsMatcher("n40") { it.config.getOrNull(SemanticsProperties.TestTag) == "transcript-n40" })
        compose.onNodeWithTag("transcript-n40").assertIsDisplayed()
        entries = entries.filter { it.id != "n39" }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("transcript-n40").assertIsDisplayed()
    }

    /** True when the row below a removed row is still sliding two frames after the removal: it is not yet where it ends up. */
    private fun rowStillSlides(reduce: Boolean): Boolean {
        android.provider.Settings.Global.putFloat(
            compose.activity.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, if (reduce) 0f else 1f,
        )
        store(note(0), note(1), note(2))
        refresh()
        show()
        fun top() = compose.onNodeWithTag("transcript-n2").fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { entries = entries.filter { it.id != "n1" }; androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        val early = top()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        return top() != early
    }

    @Test fun `with reduce motion on the row below a removed row jumps to its place`() {
        assertFalse(rowStillSlides(reduce = true))
    }

    @Test fun `with reduce motion off the same row slides`() {
        assertTrue(rowStillSlides(reduce = false))
    }
}
