package dev.sudharsana.babbleflow

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class VoiceKeyboardPolicyTest {
    private val text = InputType.TYPE_CLASS_TEXT

    private fun field(inputType: Int, ime: Int = 0, priv: String? = null) = FieldPolicy.from(inputType, ime, priv)

    @Test fun `every password variation is a password field`() {
        assertTrue(field(text or InputType.TYPE_TEXT_VARIATION_PASSWORD).password)
        assertTrue(field(text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD).password)
        assertTrue(field(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD).password)
        assertTrue(field(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD).password)
    }

    @Test fun `ordinary fields are not passwords`() {
        assertFalse(field(text).password)
        assertFalse(field(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS).password)
        assertFalse(field(InputType.TYPE_CLASS_NUMBER).password)
        assertFalse(field(InputType.TYPE_NULL).password)
        // The numeric password variation value equals a text variation, so the class must be checked too.
        assertFalse(field(InputType.TYPE_CLASS_PHONE or InputType.TYPE_TEXT_VARIATION_PASSWORD).password)
    }

    @Test fun `multi line and type null are detected`() {
        assertTrue(field(text or InputType.TYPE_TEXT_FLAG_MULTI_LINE).multiLine)
        assertFalse(field(text).multiLine)
        assertTrue(field(InputType.TYPE_NULL).typeNull)
        assertFalse(field(text).typeNull)
    }

    @Test fun `no personalised learning marks an incognito field`() {
        assertTrue(field(text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEARCH).incognito)
        assertFalse(field(text, EditorInfo.IME_ACTION_SEARCH).incognito)
    }

    @Test fun `no microphone tokens disable the mic`() {
        assertTrue(field(text, priv = "nm").noMic)
        assertTrue(field(text, priv = "com.x.noMicrophoneKey").noMic)
        assertTrue(field(text, priv = "a=1,nm").noMic)
        assertFalse(field(text, priv = "nmx").noMic)
        assertFalse(field(text, priv = null).noMic)
        assertFalse(field(text, priv = "").noMic)
    }

    @Test fun `enter key follows the editor action`() {
        assertEquals(EnterAction.Kind.NEWLINE, EnterKey.resolve(EditorInfo.IME_ACTION_SEND, text or InputType.TYPE_TEXT_FLAG_MULTI_LINE, null).kind)
        assertEquals(EnterAction.Kind.KEY_EVENT, EnterKey.resolve(EditorInfo.IME_ACTION_NONE, text, null).kind)
        assertEquals(EnterAction.Kind.KEY_EVENT, EnterKey.resolve(EditorInfo.IME_ACTION_UNSPECIFIED, text, null).kind)
        assertEquals(EnterAction.Kind.KEY_EVENT, EnterKey.resolve(EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION, text, null).kind)
        assertEquals(EnterAction.Kind.KEY_EVENT, EnterKey.resolve(0, InputType.TYPE_NULL, null).kind)
        val send = EnterKey.resolve(EditorInfo.IME_ACTION_SEND, text, null)
        assertEquals(EnterAction.Kind.EDITOR_ACTION, send.kind)
        assertEquals(EditorInfo.IME_ACTION_SEND, send.action)
        assertNull(send.label)
        assertEquals("Reply", EnterKey.resolve(EditorInfo.IME_ACTION_SEND, text, "Reply").label)
        assertNull(EnterKey.resolve(EditorInfo.IME_ACTION_SEND, text, "  ").label)
    }

    @Test fun `joinSpace adds one space only between words`() {
        assertEquals("hello", joinSpace(null, "hello"))
        assertEquals("hello", joinSpace("", "hello"))
        assertEquals(" world", joinSpace("o", "world"))
        assertEquals("world", joinSpace(" ", "world"))
        assertEquals("world", joinSpace("\n", "world"))
        assertEquals("world", joinSpace("(", "world"))
        assertEquals("world", joinSpace("“", "world"))
        assertEquals(", and", joinSpace("o", ", and"))
        assertEquals(".", joinSpace("o", "."))
        assertEquals(")", joinSpace("o", ")"))
        assertEquals(" 42", joinSpace(".", "42"))
        assertEquals("", joinSpace("o", ""))
    }

    @Test fun `long transcripts are cut under the binder limit without splitting a surrogate pair`() {
        assertEquals(listOf("short"), chunkForCommit("short"))
        val long = "a".repeat(8_000) + "😀" + "b".repeat(100)
        val pieces = chunkForCommit(long)
        assertEquals(long, pieces.joinToString(""))
        assertTrue(pieces.all { it.length <= 8_000 })
        assertTrue(pieces.none { it.isNotEmpty() && Character.isHighSurrogate(it.last()) })
        assertEquals(13, chunkForCommit("x".repeat(100_000)).size)
    }

    @Test fun `a tap locks and the next tap stops`() {
        val g = MicGesture()
        assertEquals(MicCommand.START, g.down(0))
        assertEquals(MicCommand.LOCK, g.up(120))
        assertTrue(g.locked)
        assertEquals(MicCommand.STOP, g.down(5_000))
        assertFalse(g.locked)
        assertEquals(MicCommand.NONE, g.up(5_050))
    }

    @Test fun `holding and releasing stops`() {
        val g = MicGesture()
        assertEquals(MicCommand.START, g.down(0))
        assertEquals(MicCommand.STOP, g.up(MicGesture.HOLD_MS))
        assertFalse(g.locked)
    }

    @Test fun `cancel while held discards but a locked recording is left alone`() {
        val g = MicGesture()
        g.down(0)
        assertEquals(MicCommand.CANCEL, g.cancel())
        assertEquals(MicCommand.NONE, g.cancel())
        g.down(10); g.up(60)
        assertTrue(g.locked)
        assertEquals(MicCommand.NONE, g.cancel())
        assertTrue(g.locked)
    }

    @Test fun `a second finger down while held does nothing`() {
        val g = MicGesture()
        g.down(0)
        assertEquals(MicCommand.NONE, g.down(10))
    }

    @Test fun `screen reader click toggles`() {
        val g = MicGesture()
        assertEquals(MicCommand.START, g.click())
        assertTrue(g.locked)
        assertEquals(MicCommand.STOP, g.click())
        assertFalse(g.locked)
    }

    @Test fun `reset clears a stuck gesture`() {
        val g = MicGesture()
        g.down(0); g.up(10)
        g.reset()
        assertFalse(g.locked)
        assertEquals(MicCommand.START, g.down(20))
    }

    @Test fun `backspace repeats after 400 ms then every 50 ms`() {
        assertEquals(400, RepeatSchedule.delayBefore(0))
        assertEquals(50, RepeatSchedule.delayBefore(1))
        assertEquals(50, RepeatSchedule.delayBefore(30))
    }

    @Test fun `the link to the app stays set while an error notice with no timeout shows`() {
        val idle = StudioState(phase = StudioPhase.IDLE)
        val error = LocalNotice(PillKind.ERROR, StatusId.LITERAL, "Could not reach your speech connection")
        assertEquals(0L, error.holdMs)
        val ui = KeyboardPanel.map(PanelInput(idle, null, FieldPolicy(), true, false, error))
        assertEquals(PillKind.ERROR, ui.icon)
        assertEquals("studio", ui.openApp)
        assertFalse(ui.audioKept)
        assertEquals("studio", KeyboardPanel.map(PanelInput(idle, null, FieldPolicy(), true, false, error.copy(audioKept = true))).openApp)
        // The same state without the notice has no link.
        assertNull(KeyboardPanel.map(PanelInput(idle, null, FieldPolicy(), true, false, null)).openApp)
    }

    @Test fun `the kept line is carried only by an error notice`() {
        val idle = StudioState(phase = StudioPhase.IDLE)
        assertTrue(KeyboardPanel.map(PanelInput(idle, null, FieldPolicy(), true, false, LocalNotice(PillKind.ERROR, StatusId.ERROR_GENERIC, audioKept = true))).audioKept)
        assertFalse(KeyboardPanel.map(PanelInput(idle, null, FieldPolicy(), true, false, LocalNotice(PillKind.NOTICE, StatusId.KEPT, audioKept = true))).audioKept)
    }
}
