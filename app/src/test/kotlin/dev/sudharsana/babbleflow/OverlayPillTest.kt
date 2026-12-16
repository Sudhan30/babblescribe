package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class OverlayPillTest {
    private fun processing(stage:StudioStage=StudioStage.TRANSCRIBING,chunk:Int=0,chunks:Int=0,section:Int=0,sections:Int=0)=
        StudioState(phase=StudioPhase.PROCESSING,source="overlay",stage=stage,chunk=chunk,chunks=chunks,section=section,sections=sections)
    private fun pill(s:StudioState,done:PillDone?=null,source:String="overlay")=OverlayPill.forSession(s,overlayTestWords,done,source)

    @Test fun `chunked transcription shows index of total and a spinner`() {
        val pill=pill(processing(chunk=3,chunks=12))
        assertEquals(PillKind.PROGRESS,pill.kind);assertEquals(said(R.string.vk_transcribing_progress,3,12),pill.text);assertTrue(pill.spinner)
    }
    @Test fun `single chunk and unknown progress use a plain label`() {
        assertEquals(said(R.string.vk_transcribing),pill(processing(chunk=1,chunks=1)).text)
        assertEquals(said(R.string.vk_transcribing),pill(processing()).text)
        assertEquals(said(R.string.vk_polishing),pill(processing(StudioStage.CLEANING,sections=1,section=1)).text)
        assertEquals(said(R.string.vk_polishing),pill(processing(StudioStage.CLEANING)).text)
    }
    @Test fun `cleanup sections show index of total`() {
        assertEquals(said(R.string.vk_polishing_progress,2,4),pill(processing(StudioStage.CLEANING,chunk=12,chunks=12,section=2,sections=4)).text)
    }
    @Test fun `progress index never exceeds the total`() {
        assertEquals(said(R.string.vk_transcribing_progress,3,3),pill(processing(chunk=9,chunks=3)).text)
    }
    @Test fun `inserted text is a short check label held for one and a half seconds`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("Hello","Hello"))
        assertEquals(PillState(PillKind.DONE,said(R.string.vk_inserted),holdMs=1500),pill(ready,PillDone.INSERTED))
    }
    @Test fun `words that could not be inserted say they are copied and tell the person to paste`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("Hello","Hello"))
        val pill=pill(ready,PillDone.NOT_INSERTED)
        // A notice, not the check label: nothing was typed, so the person has something to do.
        assertEquals(PillState(PillKind.NOTICE,said(R.string.overlay_pill_copied_paste),holdMs=OverlayPill.NOTICE_MS),pill)
        assertNull(pill.then)
    }
    @Test fun `cleanup notice replaces the plain label and is held longer`() {
        val notice="11 of 12 polished · 1 kept as spoken"
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","b",warning=notice,cleanupOutcome="partial"))
        val pill=pill(ready,PillDone.INSERTED)
        // The stored key goes through the phone's words, so a frozen English key never reaches the screen as written.
        assertEquals(PillKind.NOTICE,pill.kind);assertEquals(overlayTestWords.stored(notice),pill.text);assertEquals(2500,pill.holdMs)
        val fallback=ready.copy(text=StudioText("a","a",warning="Polishing unavailable",cleanupOutcome="raw_fallback"))
        assertEquals(overlayTestWords.stored("Polishing unavailable"),pill(fallback,PillDone.INSERTED).text)
    }
    @Test fun `a raw fallback with no warning still says polishing did not run, once`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","a",warning=null,cleanupOutcome="raw_fallback"))
        for (done in listOf(PillDone.INSERTED,null)) {
            val pill=pill(ready,done)
            assertEquals(PillState(PillKind.NOTICE,said(R.string.note_polish_unavailable),holdMs=OverlayPill.NOTICE_MS),pill)
            assertNull(pill.then)
        }
        // A partial result with no words to say stays a plain label: only a raw fallback has nothing else to tell the person.
        assertEquals(PillKind.DONE,pill(ready.copy(text=StudioText("a","a",warning=null,cleanupOutcome="partial")),PillDone.INSERTED).kind)
    }
    @Test fun `a copy that needs a paste says so before the polishing notice`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","a",warning="Server busy · original words kept",cleanupOutcome="raw_fallback"))
        val first=pill(ready,PillDone.NOT_INSERTED)
        assertEquals(said(R.string.overlay_pill_copied_paste),first.text)
        assertEquals(PillState(PillKind.NOTICE,overlayTestWords.stored("Server busy · original words kept"),holdMs=OverlayPill.NOTICE_MS),first.then)
        assertNull(first.then!!.then)
    }
    @Test fun `a stale recording message is not a cleanup notice`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","b",warning="old",cleanupOutcome="cleaned"))
        assertEquals(PillKind.DONE,pill(ready,PillDone.INSERTED).kind)
    }
    @Test fun `blank result explains itself and undelivered text shows nothing`() {
        val empty=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("um","",cleanupOutcome="empty"),message="Only filler sounds · nothing to copy")
        assertEquals(overlayTestWords.stored("Only filler sounds · nothing to copy"),pill(empty).text)
        assertEquals(said(R.string.overlay_pill_nothing_to_copy),pill(empty.copy(message="")).text)
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("Hello","Hello"))
        assertEquals(PillKind.HIDDEN,pill(ready,null).kind)
    }
    @Test fun `overlay errors show a short reason and studio sessions stay hidden`() {
        val error=StudioState(phase=StudioPhase.ERROR,source="overlay",message="x".repeat(300))
        val pill=pill(error);assertEquals(PillKind.ERROR,pill.kind);assertEquals(90,pill.text.length);assertEquals(OverlayPill.ERROR_READ_MS,pill.holdMs)
        assertEquals(PillKind.HIDDEN,pill(error.copy(source="studio")).kind)
        assertEquals(PillKind.HIDDEN,pill(StudioState(phase=StudioPhase.RECORDING,source="overlay")).kind)
        assertEquals(PillKind.HIDDEN,pill(StudioState()).kind)
        assertEquals(said(R.string.vk_error_generic),pill(error.copy(message="")).text)
    }
    @Test fun `a floating mic error is read once and then settles into a chip that never times out`() {
        val error=StudioState(phase=StudioPhase.ERROR,source="overlay",message="No connection")
        val pill=pill(error)
        assertTrue(pill.recoverable);assertFalse(pill.collapsed);assertEquals(OverlayPill.ERROR_READ_MS,pill.holdMs)
        val chip=pill.then!!
        // The chip is still an error, still recoverable, has no hold to expire and nothing after it: only the user ends it.
        assertEquals(PillKind.ERROR,chip.kind);assertTrue(chip.collapsed);assertTrue(chip.recoverable)
        assertEquals(0,chip.holdMs);assertNull(chip.then);assertEquals(said(OverlayPill.CHIP_RES),chip.text)
        assertTrue(OverlayPill.terminal(chip))
    }
    @Test fun `the voice keyboard error notice keeps its short hold and has no chip`() {
        val pill=pill(StudioState(phase=StudioPhase.ERROR,source="keyboard",message="Nope"),source="keyboard")
        assertEquals(OverlayPill.ERROR_MS,pill.holdMs);assertFalse(pill.recoverable);assertNull(pill.then)
    }
    @Test fun `a second error for the same session is a new result but the same one is not`() {
        val a=StudioState(phase=StudioPhase.ERROR,source="overlay",sessionId="s1",message="No connection")
        assertEquals(OverlayPill.terminalKey(a),OverlayPill.terminalKey(a.copy(level=.2f)))
        assertNotEquals(OverlayPill.terminalKey(a),OverlayPill.terminalKey(a.copy(message="Speech connection settings changed. Record again to use your new selection.")))
        assertEquals("s1:READY",OverlayPill.terminalKey(a.copy(phase=StudioPhase.READY)))
    }
    @Test fun `progress key changes only when real progress is made`() {
        val a=processing(chunk=1,chunks=3);assertEquals(OverlayPill.progressKey(a),OverlayPill.progressKey(a.copy(message="again")))
        assertNotEquals(OverlayPill.progressKey(a),OverlayPill.progressKey(a.copy(chunk=2)))
        assertNotEquals(OverlayPill.progressKey(a),OverlayPill.progressKey(a.copy(stage=StudioStage.CLEANING)))
    }
    @Test fun `only result pills are terminal`() {
        assertFalse(OverlayPill.terminal(PillState()));assertFalse(OverlayPill.terminal(OverlayPill.command(overlayTestWords)))
        assertTrue(OverlayPill.terminal(PillState(PillKind.DONE)));assertTrue(OverlayPill.terminal(PillState(PillKind.ERROR)))
        assertEquals(said(R.string.overlay_pill_command),OverlayPill.command(overlayTestWords).text)
    }
    @Test fun `keyboard source maps ready and error and stays hidden for the default source`() {
        val ready=StudioState(phase=StudioPhase.READY,source="keyboard",text=StudioText("Hello","Hello"))
        assertEquals(PillState(PillKind.DONE,said(R.string.vk_inserted),holdMs=1500),pill(ready,PillDone.INSERTED,"keyboard"))
        assertEquals(PillKind.HIDDEN,pill(ready,PillDone.INSERTED).kind)
        assertEquals(PillKind.HIDDEN,pill(ready.copy(source="overlay"),PillDone.INSERTED,"keyboard").kind)
        val error=StudioState(phase=StudioPhase.ERROR,source="keyboard",message="Nope")
        assertEquals(PillKind.ERROR,pill(error,source="keyboard").kind)
        assertEquals(PillKind.HIDDEN,pill(error).kind)
        assertEquals(PillKind.PROGRESS,pill(processing(chunk=3,chunks=12).copy(source="keyboard"),source="keyboard").kind)
    }
    @Test fun `progress parts match the text`() {
        assertEquals(OverlayPill.PillProgress(false,3,12),OverlayPill.progress(processing(chunk=3,chunks=12)))
        assertEquals(OverlayPill.PillProgress(false,0,0),OverlayPill.progress(processing(chunk=1,chunks=1)))
        assertEquals(OverlayPill.PillProgress(true,2,4),OverlayPill.progress(processing(StudioStage.CLEANING,section=2,sections=4)))
        assertEquals(OverlayPill.PillProgress(true,0,0),OverlayPill.progress(processing(StudioStage.CLEANING)))
    }

    // ---- stall hint ---------------------------------------------------------------------------------------------------------------
    @Test fun `the stall hint comes after one minute on one step and uses the keyboard's own wording`() {
        // Decided on 2026-12-10 (the owner delegated the decision): 60 seconds, not 180.
        assertEquals(60_000L,OverlayPill.STALL_MS)
        assertEquals(R.string.vk_stalled,OverlayPill.STALLED_RES)
        assertEquals(R.string.vk_confirm_cancel,OverlayPill.CONFIRM_RES)
    }

    // ---- provider notice, said once -----------------------------------------------------------------------------------------------
    private val notice=FlowNotice(FlowNotice.Kind.SWITCHED,"Groq","ElevenLabs",FlowNotice.Reason.UNAVAILABLE)
    @Test fun `a provider notice rides on its pill as a value and is found by value, never by its words`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("hello"),flowNotice=notice)
        val inserted=pill(ready,PillDone.INSERTED)
        assertEquals(notice,inserted.flow);assertTrue(OverlayPill.says(inserted,notice))
        assertEquals(said(R.string.overlay_pill_with_notice,said(R.string.vk_inserted),overlayTestWords.flow(notice)),inserted.text)
        assertFalse(OverlayPill.says(pill(ready.copy(flowNotice=null),PillDone.INSERTED),notice))
        // A different notice with the same words is still not this one.
        assertFalse(OverlayPill.says(inserted,notice.copy(producer="Other")))
    }
    @Test fun `a copy with a provider notice says paste first and the notice after, each once`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("hello"),flowNotice=notice)
        val first=pill(ready,PillDone.NOT_INSERTED)
        assertEquals(said(R.string.overlay_pill_copied_paste),first.text)
        assertEquals(PillState(PillKind.NOTICE,overlayTestWords.flow(notice),holdMs=OverlayPill.FLOW_NOTICE_MS,flow=notice),first.then)
        assertTrue(OverlayPill.says(first,notice))
    }

    // ---- language toggle (design language-toggle, P4) ---------------------------------------------------------------------------
    private val pair=PairState("en","ta","en")
    @Test fun `the language label shows the shown language when the pair is on and nothing when it is off`() {
        assertNull(OverlayPill.languageLabel(StudioState()))
        assertEquals("en",OverlayPill.languageLabel(StudioState(pair=pair)))
        assertEquals("ta",OverlayPill.languageLabel(StudioState(pair=pair,nextLanguage="ta")))
        assertEquals("ta",OverlayPill.languageLabel(StudioState(pair=PairState("en","ta","ta"))))
    }
    @Test fun `while recording the label is the recording's language, not the next one`() {
        val recording=StudioState(phase=StudioPhase.RECORDING,pair=pair,takeLanguage="ta",nextLanguage="en")
        assertEquals("ta",OverlayPill.languageLabel(recording))
        assertEquals("en",OverlayPill.languageLabel(recording.copy(phase=StudioPhase.IDLE)))
    }
    @Test fun `a meeting, a take with no language of its own and a language outside the pair get no label`() {
        assertNull(OverlayPill.languageLabel(StudioState(phase=StudioPhase.RECORDING,pair=pair,source="meeting",takeLanguage="en")))
        assertNull(OverlayPill.languageLabel(StudioState(phase=StudioPhase.RECORDING,pair=pair,takeLanguage=null)))
        assertNull(OverlayPill.languageLabel(StudioState(phase=StudioPhase.RECORDING,pair=pair,takeLanguage="fr")))
        assertEquals("ta",OverlayPill.languageLabel(StudioState(phase=StudioPhase.RECORDING,pair=pair,takeLanguage="ta")))
    }
    @Test fun `the pill says which model is loading after a flip, and goes back to Transcribing once it is loaded`() {
        val loading=processing().copy(loadingLanguage="ta")
        val pill=pill(loading)
        assertEquals(PillKind.PROGRESS,pill.kind);assertTrue(pill.spinner)
        assertEquals(said(R.string.speech_loading_language_model,TranscriptionLanguages.displayName("ta")),pill.text)
        assertEquals(said(R.string.vk_transcribing),pill(loading.copy(loadingLanguage=null)).text)
    }
}
