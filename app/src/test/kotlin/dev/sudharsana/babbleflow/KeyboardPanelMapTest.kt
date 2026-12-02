package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class KeyboardPanelMapTest {
    private val own = "own-1"
    private fun mine(phase: StudioPhase, block: StudioState.() -> StudioState = { this }) =
        StudioState(phase = phase, sessionId = own, source = "keyboard").block()

    private fun map(
        s: StudioState = StudioState(),
        field: FieldPolicy = FieldPolicy(),
        mic: Boolean = true,
        locked: Boolean = false,
        notice: LocalNotice? = null,
        armed: Boolean = false,
        stalled: Boolean = false,
        ownSession: String? = own,
    ) = KeyboardPanel.map(PanelInput(s, ownSession, field, mic, locked, notice, armed, stalled))

    @Test fun `idle shows the start hint and an enabled mic`() {
        val ui = map()
        assertEquals(PanelMode.IDLE, ui.mode); assertEquals(StatusId.HINT_IDLE, ui.status); assertEquals(MicAction.START, ui.mic)
        assertFalse(ui.privateBadge)
    }

    @Test fun `private field or private session shows the badge`() {
        assertTrue(map(field = FieldPolicy(incognito = true)).privateBadge)
        assertTrue(map(StudioState(privateSession = true)).privateBadge)
        // Mid take the switch is spent: the take's own flag still shows the badge.
        assertTrue(map(StudioState(privateSession = false, takePrivate = true)).privateBadge)
    }

    @Test fun `own recording shows the hold hint, then the tap hint once locked, then paused`() {
        assertEquals(StatusId.HINT_HOLD, map(mine(StudioPhase.RECORDING)).status)
        assertEquals(StatusId.HINT_TAP, map(mine(StudioPhase.RECORDING) { copy(locked = true) }).status)
        val paused = map(mine(StudioPhase.RECORDING) { copy(locked = true, paused = true) })
        assertEquals(StatusId.PAUSED, paused.status)
        val ui = map(mine(StudioPhase.RECORDING) { copy(durationMs = 42_000, level = .5f) })
        assertEquals(PanelMode.LISTENING, ui.mode); assertEquals(MicAction.STOP, ui.mic)
        assertEquals("0:42", ui.timer); assertTrue(ui.showDiscard); assertEquals(.5f, ui.level, 0f)
    }

    @Test fun `own processing shows progress, then the cancel prompt, then the stall text`() {
        val s = mine(StudioPhase.PROCESSING) { copy(chunk = 3, chunks = 12) }
        val ui = map(s)
        assertEquals(PanelMode.WORKING, ui.mode); assertEquals(StatusId.TRANSCRIBING_PROGRESS, ui.status)
        assertEquals(3, ui.index); assertEquals(12, ui.total); assertEquals(MicAction.DISABLED, ui.mic); assertTrue(ui.spinner)
        assertEquals(StatusId.TRANSCRIBING, map(mine(StudioPhase.PROCESSING)).status)
        assertEquals(StatusId.POLISHING_PROGRESS, map(mine(StudioPhase.PROCESSING) { copy(stage = StudioStage.CLEANING, section = 2, sections = 4) }).status)
        assertEquals(StatusId.POLISHING, map(mine(StudioPhase.PROCESSING) { copy(stage = StudioStage.CLEANING) }).status)
        assertEquals(StatusId.STALLED, map(s, stalled = true).status)
        assertEquals(StatusId.CONFIRM_CANCEL, map(s, armed = true, stalled = true).status)
    }

    @Test fun `a meeting recording is busy and opens the meeting screen instead of stopping`() {
        val meeting = map(StudioState(phase = StudioPhase.RECORDING, source = "meeting", sessionId = "m"))
        assertEquals(PanelMode.BUSY, meeting.mode); assertEquals(StatusId.BUSY_MEETING, meeting.status)
        assertEquals(MicAction.OPEN_MEETING, meeting.mic); assertEquals(Routes.MEETING, meeting.openApp)
    }

    @Test fun `a foreign recording is busy with a working stop`() {
        val overlay = map(StudioState(phase = StudioPhase.RECORDING, source = "overlay", sessionId = "o"))
        assertEquals(PanelMode.BUSY, overlay.mode); assertEquals(StatusId.BUSY_OVERLAY, overlay.status); assertEquals(MicAction.STOP_OTHER, overlay.mic)
        val studio = map(StudioState(phase = StudioPhase.RECORDING, source = "studio", sessionId = "s"))
        assertEquals(StatusId.BUSY_STUDIO, studio.status)
        // A keyboard session this keyboard does not own is foreign too.
        assertEquals(PanelMode.BUSY, map(StudioState(phase = StudioPhase.RECORDING, source = "keyboard", sessionId = "other")).mode)
    }

    @Test fun `a foreign processing session is busy with the mic disabled`() {
        val ui = map(StudioState(phase = StudioPhase.PROCESSING, source = "overlay", sessionId = "o"))
        assertEquals(PanelMode.BUSY, ui.mode); assertEquals(StatusId.BUSY_PROCESSING, ui.status); assertEquals(MicAction.DISABLED, ui.mic)
    }

    @Test fun `blocked reasons and their precedence`() {
        assertEquals(StatusId.LOCKED, map(locked = true, field = FieldPolicy(password = true)).status)
        assertEquals(StatusId.PASSWORD, map(field = FieldPolicy(password = true)).status)
        assertEquals(StatusId.NO_MIC_FIELD, map(field = FieldPolicy(noMic = true)).status)
        val denied = map(mic = false)
        assertEquals(StatusId.MIC_NEEDED, denied.status); assertEquals(MicAction.ALLOW, denied.mic)
        assertEquals(PanelMode.BLOCKED, denied.mode)
        assertEquals(MicAction.DISABLED, map(field = FieldPolicy(password = true)).mic)
    }

    @Test fun `a notice wins over busy and blocked rows but not over own recording`() {
        val notice = LocalNotice(PillKind.DONE, StatusId.INSERTED, holdMs = 1500)
        val busy = map(StudioState(phase = StudioPhase.RECORDING, source = "overlay", sessionId = "o"), notice = notice)
        assertEquals(PanelMode.RESULT, busy.mode); assertEquals(StatusId.INSERTED, busy.status); assertEquals(PillKind.DONE, busy.icon)
        assertEquals(PanelMode.RESULT, map(field = FieldPolicy(password = true), notice = notice).mode)
        assertEquals(PanelMode.LISTENING, map(mine(StudioPhase.RECORDING), notice = notice).mode)
    }

    @Test fun `a result allows a new take only where dictation is allowed`() {
        val notice = LocalNotice(PillKind.DONE, StatusId.INSERTED)
        assertEquals(MicAction.START, map(notice = notice).mic)
        assertEquals(MicAction.DISABLED, map(notice = notice, field = FieldPolicy(password = true)).mic)
        assertEquals(MicAction.ALLOW, map(notice = notice, mic = false).mic)
    }

    @Test fun `error notices are capped at 90 characters and offer to open the app`() {
        val ui = map(notice = LocalNotice(PillKind.ERROR, StatusId.LITERAL, "x".repeat(300)))
        assertEquals(90, ui.literal.length); assertEquals("studio", ui.openApp)
        assertNull(map(notice = LocalNotice(PillKind.NOTICE, StatusId.KEPT)).openApp)
    }

    @Test fun `ownership needs both the session id and the keyboard source`() {
        assertTrue(KeyboardPanel.own(mine(StudioPhase.RECORDING), own))
        assertFalse(KeyboardPanel.own(mine(StudioPhase.RECORDING), null))
        assertFalse(KeyboardPanel.own(mine(StudioPhase.RECORDING) { copy(source = "overlay") }, own))
        assertFalse(KeyboardPanel.own(mine(StudioPhase.RECORDING), "different"))
    }
}
