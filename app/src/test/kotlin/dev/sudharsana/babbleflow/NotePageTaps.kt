package dev.sudharsana.babbleflow

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * True once the note page has read where a title suggestion would go: either the line saying why the Suggest title button is off (`title-note`) is on
 * screen, or the button is on (`suggest-title` enabled). Those are the only two answers the read has.
 *
 * Why a tap on Save waits for this. The route is read on an IO thread when the page opens. Until it lands the page holds an invisible stand in for the
 * line (so the usual answer, "nothing to ask", moves nothing), but a stand in is still a guess: on the first open after an install or after a change of setup that finds a route ready the line is
 * not shown and the page rises by the stand in once (later opens, even after a start of the app, reserve nothing), and a rarer reason of another length moves it by the difference. Before the stand in existed the line was inserted
 * between the title and the text and everything under it (the polish tabs, the text, the Save button) moved down by that line: 73 px at the test's
 * 412 dp xhdpi screen (the line is 65 px high, plus 8 px of spacing; Save top 666 px before, 739 px after). A tap works out where Save is, and the touch
 * reaches the screen a moment later with the main looper idled in between. When the page moves in that moment, the touch comes down where Save was and
 * is released where it is not, so Save never sees a click and nothing is saved. The editor is on from the first frame and Save appears with the first edit, so
 * waiting for them does not wait for this (a test types first, then taps). See `NoteTitleLineStaysPutTest` for what moves and what does not.
 *
 * Measured with the route read held back (a temporary delay in the read, not committed), on a JVM pinned to two cores under two busy loops: the old
 * Save tap lost 3 of 60 taps, every one of them with Save at 666 px before the tap and 739 px after; with this wait first, 0 of 60.
 */
internal fun ComposeTestRule.notePageSettled(): Boolean =
    onAllNodesWithTag("title-note").fetchSemanticsNodes().isNotEmpty() || onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

/** Waits until nothing above the Save button can still move (see [notePageSettled]). The wait names what it is waiting for when it gives up. */
internal fun ComposeTestRule.awaitNotePageSettled() = waitUntilIdling { notePageSettled() }

/** The top of the Save button in the window, in px, or why it could not be read. For the failure message of a tap that saved nothing. */
internal fun ComposeTestRule.saveTop(): String =
    runCatching { onNodeWithTag("note-save").fetchSemanticsNode().boundsInRoot.top.toString() }.getOrElse { "<unreadable: ${it.message?.lineSequence()?.firstOrNull()}>" }

/** What the page held that decides where Save is: the title line (`title-note`) and whether Suggest title is on. For the failure message of a tap that saved nothing. */
internal fun ComposeTestRule.titleState(): String =
    "title-note nodes=${onAllNodesWithTag("title-note").fetchSemanticsNodes().size}, suggest-title enabled nodes=${onAllNodes(hasTestTag("suggest-title") and isEnabled()).fetchSemanticsNodes().size}"

/**
 * Taps Save on the note page once the page stands still, so the position the tap works out is the position the touch lands on. Returns what the page held
 * right before and right after the tap (the title state and Save's top), which a test prints when the tap saved nothing: if the settle wait is not the whole
 * explanation, the next failure shows whether Save moved during the tap.
 */
internal fun ComposeTestRule.tapSaveOnNotePage(): String {
    awaitNotePageSettled()
    val save = onNodeWithTag("note-save").performScrollTo()
    val before = "${titleState()}, Save top=${saveTop()}"
    save.performClick()
    return "before the tap: $before; after the tap: ${titleState()}, Save top=${saveTop()}"
}
