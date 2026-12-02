package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADR-010 BW-008 voice keyboard: the pure rules and the token state machine. No Android types beyond the panel render. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class KeyboardUndoTest {
    @get:Rule val retrying = RetryOnComposeRace()
    private val compose get() = retrying.compose
    private val plain = FieldPolicy()

    // mayArm (table)

    @Test fun `a known, collapsed caret in an ordinary field arms`() {
        assertTrue(KeyboardUndoRules.mayArm(Caret(5, 5), plain, 11))
        assertTrue(KeyboardUndoRules.mayArm(Caret(0, 0), plain, 1))
        assertTrue(KeyboardUndoRules.mayArm(Caret(100, 100), plain.copy(incognito = true), KeyboardUndoRules.MAX_UNITS))
    }
    @Test fun `every other situation refuses`() {
        val table = listOf(
            "no caret" to KeyboardUndoRules.mayArm(null, plain, 5),
            "selection" to KeyboardUndoRules.mayArm(Caret(5, 9), plain, 5),
            "negative caret" to KeyboardUndoRules.mayArm(Caret(-1, -1), plain, 5),
            "composing" to KeyboardUndoRules.mayArm(Caret(5, 5, composing = true), plain, 5),
            "password" to KeyboardUndoRules.mayArm(Caret(5, 5), plain.copy(password = true), 5),
            "type null" to KeyboardUndoRules.mayArm(Caret(5, 5), plain.copy(typeNull = true), 5),
            "empty" to KeyboardUndoRules.mayArm(Caret(5, 5), plain, 0),
            "over 8,000" to KeyboardUndoRules.mayArm(Caret(5, 5), plain, KeyboardUndoRules.MAX_UNITS + 1),
        )
        table.forEach { (name, armed) -> assertFalse(name, armed) }
    }

    // the confirming moves (table)

    @Test fun `the insertion is confirmed only by the exact caret and in time`() {
        assertTrue(KeyboardUndoRules.confirmsInsertion(5, 11, 16, 16, 0))
        assertTrue(KeyboardUndoRules.confirmsInsertion(5, 11, 16, 16, KeyboardUndoRules.ARM_MS))
        assertFalse(KeyboardUndoRules.confirmsInsertion(5, 11, 16, 16, KeyboardUndoRules.ARM_MS + 1))
        assertFalse(KeyboardUndoRules.confirmsInsertion(5, 11, 15, 15, 10)); assertFalse(KeyboardUndoRules.confirmsInsertion(5, 11, 17, 17, 10))
        assertFalse(KeyboardUndoRules.confirmsInsertion(5, 11, 16, 17, 10)); assertFalse(KeyboardUndoRules.confirmsInsertion(5, 11, 5, 5, 10))
        assertFalse("a clock that went backwards", KeyboardUndoRules.confirmsInsertion(5, 11, 16, 16, -1))
    }
    @Test fun `the read back must equal the inserted words exactly`() {
        assertTrue(KeyboardUndoRules.matches("Hello there", "Hello there"))
        assertFalse(KeyboardUndoRules.matches(null, "Hello")); assertFalse(KeyboardUndoRules.matches("Hello ", "Hello"))
        assertFalse(KeyboardUndoRules.matches("hello there", "Hello there")); assertFalse(KeyboardUndoRules.matches("ello there", "Hello there"))
        assertFalse(KeyboardUndoRules.matches("", "x")); assertTrue(KeyboardUndoRules.matches("நான் வருவேன் 😀", "நான் வருவேன் 😀"))
    }
    @Test fun `the removal is confirmed by the caret back at the start`() {
        assertTrue(KeyboardUndoRules.confirmsRemoval(5, 5, 5)); assertFalse(KeyboardUndoRules.confirmsRemoval(5, 5, 6)); assertFalse(KeyboardUndoRules.confirmsRemoval(5, 16, 16))
    }

    // the state machine

    private var now = 0L
    private fun machine() = KeyboardUndo { now }.also { now = 0 }

    @Test fun `an insertion arms on the right caret and expires`() {
        val u = machine()
        u.inserted("s1", 5, "Hello there", false)
        assertNull("pending is not armed", u.token()); assertTrue(u.isLive)
        now = 100; assertEquals(UndoEvent.ARMED, u.onSelection(16, 16))
        assertEquals("Hello there", u.token()!!.inserted); assertEquals(5, u.token()!!.start)
        now = 100 + KeyboardUndoRules.UNDO_MS - 1; assertNotNull(u.token())
        now = 100 + KeyboardUndoRules.UNDO_MS; assertNull(u.token()); assertEquals(UndoEvent.DROPPED, u.timedOut()); assertFalse(u.isLive)
    }
    @Test fun `a wrong or late caret never arms`() {
        val u = machine()
        u.inserted("s", 5, "Hello", false); assertEquals(UndoEvent.DROPPED, u.onSelection(9, 9)); assertFalse(u.isLive)
        u.inserted("s", 5, "Hello", false); now = KeyboardUndoRules.ARM_MS + 1; assertEquals(UndoEvent.DROPPED, u.onSelection(10, 10)); assertNull(u.token())
        now = 0; u.inserted("s", 5, "Hello", false); now = KeyboardUndoRules.ARM_MS; assertEquals(UndoEvent.DROPPED, u.timedOut()); assertFalse(u.isLive)
    }
    @Test fun `a pending insertion that hears nothing times out`() {
        val u = machine(); u.inserted("s", 5, "Hello", false)
        now = KeyboardUndoRules.ARM_MS - 1; assertEquals(UndoEvent.NONE, u.timedOut()); assertTrue(u.isLive)
        now = KeyboardUndoRules.ARM_MS; assertEquals(UndoEvent.DROPPED, u.timedOut()); assertFalse(u.isLive)
    }
    @Test fun `any other caret move drops an armed token`() {
        val u = machine(); u.inserted("s", 5, "Hello", false); u.onSelection(10, 10)
        assertEquals(UndoEvent.DROPPED, u.onSelection(3, 3)); assertNull(u.token()); assertEquals(UndoEvent.NONE, u.onSelection(3, 3))
    }
    @Test fun `a second insertion replaces the first token`() {
        val u = machine(); u.inserted("s1", 0, "First", false); u.onSelection(5, 5)
        u.inserted("s2", 5, "Second", true); now = 10; u.onSelection(11, 11)
        val t = u.token()!!; assertEquals("Second", t.inserted); assertEquals(5, t.start); assertTrue(t.ephemeral)
    }
    @Test fun `a removal spends the token and is confirmed by the caret`() {
        val u = machine(); u.inserted("s", 5, "Hello", false); u.onSelection(10, 10)
        val t = u.beginRemoval()!!; assertEquals("Hello", t.inserted); assertNull("spent", u.token()); assertTrue(u.waitingForRemoval)
        assertNull("no second removal", u.beginRemoval())
        now = 100; assertEquals(UndoEvent.REMOVED_CONFIRMED, u.onSelection(5, 5)); assertFalse(u.isLive)
    }
    @Test fun `a removal that the caret does not confirm drops`() {
        val u = machine(); u.inserted("s", 5, "Hello", false); u.onSelection(10, 10); u.beginRemoval()
        assertEquals(UndoEvent.REMOVAL_UNCONFIRMED, u.onSelection(7, 7)); assertFalse(u.isLive)
        u.inserted("s", 5, "Hello", false); u.onSelection(10, 10); u.beginRemoval(); now = KeyboardUndoRules.CONFIRM_MS
        assertEquals(UndoEvent.REMOVAL_UNCONFIRMED, u.timedOut())
    }
    @Test fun `an expired token cannot be removed`() {
        val u = machine(); u.inserted("s", 5, "Hello", false); u.onSelection(10, 10)
        now = KeyboardUndoRules.UNDO_MS; assertNull(u.beginRemoval()); assertFalse(u.isLive)
    }
    @Test fun `the token never prints the words`() {
        assertFalse(InsertToken("s", 1, "SECRET-WORDS", false, 1L).toString().contains("SECRET"))
    }

    // the button

    @Test fun `the panel shows a 48 dp Undo button only when asked and it calls undo`() {
        var undone = 0
        val ui = androidx.compose.runtime.mutableStateOf(PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE, undo = true))
        compose.setContent { BabbleFlowTheme(false) { VoiceKeyboardPanel(ui.value, PanelActions(undo = { undone++ })) } }
        compose.onNodeWithTag("vk-undo").assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
            .assertContentDescriptionEquals("Undo insertion").performClick()
        assertEquals(1, undone)
        ui.value = PanelUi(PanelMode.RESULT, StatusId.INSERTED, icon = PillKind.DONE)
        compose.waitUntilIdling { compose.onAllNodesWithTag("vk-undo").fetchSemanticsNodes().isEmpty() }
    }
    @Test fun `the notice maps to the Undo button`() {
        val ui = KeyboardPanel.map(PanelInput(StudioState(), null, plain, true, false, LocalNotice(PillKind.DONE, StatusId.INSERTED, holdMs = 1, undo = true)))
        assertTrue(ui.undo); assertFalse(KeyboardPanel.map(PanelInput(StudioState(), null, plain, true, false, LocalNotice(PillKind.DONE, StatusId.INSERTED, holdMs = 1))).undo)
    }

    // the connection

    private class Connection(var before: CharSequence?, val expectedLength: Int, var deletes: Boolean = true) {
        val calls = mutableListOf<String>()
        val proxy: android.view.inputmethod.InputConnection = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, method, args ->
            calls += method.name + (if (method.name == "deleteSurroundingText") "(${args[0]},${args[1]})" else "")
            when (method.name) {
                "getTextBeforeCursor" -> { assertEquals("reads exactly the inserted length", expectedLength, args[0]); assertEquals(0, args[1]); before }
                "deleteSurroundingText" -> deletes
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) true else null
            }
        } as android.view.inputmethod.InputConnection
    }
    @Test fun `the connection deletes exactly the inserted length when the read matches, inside one batch edit`() {
        val c = Connection("Hello there", 11)
        assertEquals(UndoOutcome.DELETED, undoOnConnection(c.proxy, "Hello there"))
        assertEquals(listOf("beginBatchEdit", "getTextBeforeCursor", "deleteSurroundingText(11,0)", "endBatchEdit"), c.calls)
    }
    @Test fun `the connection deletes nothing on a mismatch, a missing read or a refusal`() {
        for (read in listOf<CharSequence?>("Hello therX", " Hello there", "ello there", "", null)) {
            val c = Connection(read, 11)
            assertEquals(UndoOutcome.MISMATCH, undoOnConnection(c.proxy, "Hello there"))
            assertFalse(c.calls.any { it.startsWith("deleteSurroundingText") }); assertEquals("endBatchEdit", c.calls.last())
        }
        assertEquals(UndoOutcome.REFUSED, undoOnConnection(Connection("Hi", 2, deletes = false).proxy, "Hi"))
    }
    @Test fun `the tap is allowed only in the same live field that is not a password`() {
        assertTrue(KeyboardUndoRules.mayUndoHere(4, 4, true, plain))
        assertFalse("another field", KeyboardUndoRules.mayUndoHere(4, 5, true, plain))
        assertFalse("input finished", KeyboardUndoRules.mayUndoHere(4, 4, false, plain))
        assertFalse("password", KeyboardUndoRules.mayUndoHere(4, 4, true, plain.copy(password = true)))
        assertFalse("type null", KeyboardUndoRules.mayUndoHere(4, 4, true, plain.copy(typeNull = true)))
    }
    @Test fun `the token keeps the field generation it was made in`() {
        val u = machine(); u.inserted("s", 5, "Hello", false, generation = 9); u.onSelection(10, 10)
        assertEquals(9L, u.token()!!.generation)
    }
}
