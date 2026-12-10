package dev.sudharsana.babbleflow

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * True once the note page is up, which is when nothing above the Save button can still move on its own, provided the class has [FreshNotePageReadMemory].
 *
 * Why a tap on Save waits for the page at all. The Suggest title route is read on an IO thread when the page opens, and a page that changes above Save
 * after a tap has worked out where Save is makes the touch come down where Save was and go up where it is not: Save never sees a click and nothing is
 * saved. That used to happen: the line saying why Suggest title is off was inserted between the title and the text when the read landed and moved
 * everything under it (73 px at the test's 412 dp xhdpi screen). Now nothing is drawn when no title can be written, and the title row keeps its room
 * (invisible) while the read is out and across a route that turns ready or stops being ready, so the read landing moves nothing in the cases a test
 * starts from: nothing kept from an earlier read, or the last read ready. The one rise left is an open after a read that found no route, when the
 * route is now ready: the button appears once, after this returns. `NoteTitleLineStaysPutTest` names it and shows what moves and what does not.
 *
 * That memory is a static that outlives a test class, so a class must not inherit it from the one before. This wait does not look at the read, so it cannot
 * tell the rise from a page that stands still: it is deterministic only because [FreshNotePageReadMemory] starts every test with nothing kept. It fails
 * at once, naming the rule, when a class waits for the page without it.
 * The editor is on from the first frame and Save appears with the first edit, so a test that types first and then taps has the page it needs.
 */
internal fun ComposeTestRule.notePageSettled(): Boolean {
    check(FreshNotePageReadMemory.active) { "A test that waits for the note page needs `@get:Rule val freshPageRead = FreshNotePageReadMemory()`: without it the page can start from a remembered \"no route\" left by an earlier class, and the button row is then inserted after this returns (see notePageSettled)." }
    return onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty()
}

/** Waits until nothing above the Save button can still move (see [notePageSettled]). The wait names what it is waiting for when it gives up. */
internal fun ComposeTestRule.awaitNotePageSettled() = waitUntilIdling { notePageSettled() }

/** The top of the Save button in the window, in px, or why it could not be read. For the failure message of a tap that saved nothing. */
internal fun ComposeTestRule.saveTop(): String =
    runCatching { onNodeWithTag("note-save").fetchSemanticsNode().boundsInRoot.top.toString() }.getOrElse { "<unreadable: ${it.message?.lineSequence()?.firstOrNull()}>" }

/** What the page held that can decide where Save is: the line a tap left under the title (`title-note`) and whether Suggest title is on. For the failure message of a tap that saved nothing. */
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
