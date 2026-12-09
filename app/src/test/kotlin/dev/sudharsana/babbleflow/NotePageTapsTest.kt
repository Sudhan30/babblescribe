package dev.sudharsana.babbleflow

import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A line that lands above the Save button after the page opened (the note page's title line, see [notePageSettled]) moves the button; a tap that worked
 * out its place before the line landed is released after it and does nothing. These tests use a small page of their own whose late line lands at a moment
 * the test chooses (the next idle of the main looper, where an IO result reaches the screen under Robolectric, or the press itself), so the timing is the
 * test's and not a machine's: no sleep, no repeat, no starved JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotePageTapsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private var late by mutableStateOf(false)
    private var up by mutableStateOf(true)
    private var saved = 0
    private var landsOnPress = false

    private fun showPage(lateLine: String = "title-note") {
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("A title")
                if (up) Text("The note text", Modifier.testTag("transcript-text"))
                if (late) Text("What a tap on Suggest title said", Modifier.testTag(lateLine).height(200.dp))
                Button({ saved++ }, Modifier.testTag("note-save").pointerInput(Unit) {
                    // The late line lands the moment the finger is down: the tap has worked out where Save is, and the layout moves before the finger is up.
                    awaitPointerEventScope { while (true) { if (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } && landsOnPress) late = true } }
                }) { Text("Save changes") }
            }
        }
        compose.waitForIdle()
    }
    /** The late answer: queued on the paused main looper, it is applied when the looper is next idled, in the middle of a tap or of a wait. */
    private fun landsAtNextIdle(block: () -> Unit = { late = true }) { Handler(Looper.getMainLooper()).post(block) }

    @Test fun `a tap that works out Save's place before the line lands is lost`() {
        showPage()
        landsOnPress = true
        compose.onNodeWithTag("note-save").performClick()
        assertTrue("the line landed during the tap", late)
        assertEquals("the touch came down where Save was and went up where it is not", 0, saved)
    }

    /**
     * What this proves: a Save tap through the helper saves once, and its message records the title state and Save's top on both sides of the tap. It does NOT
     * cover the wait itself: the paused looper delivers the late line at the first idle, which the tap's own steps (the scroll, the idle before the press)
     * also run, so this passes with the wait removed. The wait is only exercised by a line that lands on an IO thread's schedule, measured in [notePageSettled].
     */
    @Test fun `tapping Save through the helper saves once and the tap message records the page on both sides`() {
        showPage()
        landsOnPress = true // were the helper to tap before the line is there, the press would land it, as in the test above
        landsAtNextIdle()
        val tap = compose.tapSaveOnNotePage()
        assertTrue(late)
        assertEquals(1, saved)
        // What a failure message shows: the title line was there before the tap, and Save's top is read on both sides of it.
        val top = Regex("Save top=([0-9.]+)")
        assertTrue(tap, tap.contains("before the tap: title-note nodes=1"))
        assertEquals(tap, 2, top.findAll(tap).count())
        assertEquals("Save did not move during the tap: $tap", top.findAll(tap).map { it.groupValues[1] }.distinct().count(), 1)
    }

    @Test fun `the page is settled once its text is up, and not before`() {
        up = false
        showPage()
        assertFalse("the text is not up", compose.notePageSettled())
        landsAtNextIdle { up = true }
        compose.awaitNotePageSettled()
        assertTrue(compose.notePageSettled())
    }
}
