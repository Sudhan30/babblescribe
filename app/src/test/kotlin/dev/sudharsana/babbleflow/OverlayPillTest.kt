package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class OverlayPillTest {
    private fun processing(stage:StudioStage=StudioStage.TRANSCRIBING,chunk:Int=0,chunks:Int=0,section:Int=0,sections:Int=0)=
        StudioState(phase=StudioPhase.PROCESSING,source="overlay",stage=stage,chunk=chunk,chunks=chunks,section=section,sections=sections)

    @Test fun `chunked transcription shows index of total and a spinner`() {
        val pill=OverlayPill.forSession(processing(chunk=3,chunks=12))
        assertEquals(PillKind.PROGRESS,pill.kind);assertEquals("Transcribing 3 of 12",pill.text);assertTrue(pill.spinner)
    }
    @Test fun `single chunk and unknown progress use a plain label`() {
        assertEquals("Transcribing…",OverlayPill.forSession(processing(chunk=1,chunks=1)).text)
        assertEquals("Transcribing…",OverlayPill.forSession(processing()).text)
        assertEquals("Polishing…",OverlayPill.forSession(processing(StudioStage.CLEANING,sections=1,section=1)).text)
        assertEquals("Polishing…",OverlayPill.forSession(processing(StudioStage.CLEANING)).text)
    }
    @Test fun `cleanup sections show index of total`() {
        assertEquals("Polishing 2 of 4",OverlayPill.forSession(processing(StudioStage.CLEANING,chunk=12,chunks=12,section=2,sections=4)).text)
    }
    @Test fun `progress index never exceeds the total`() {
        assertEquals("Transcribing 3 of 3",OverlayPill.forSession(processing(chunk=9,chunks=3)).text)
    }
    @Test fun `ready text is a short check label held for one and a half seconds`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("Hello","Hello"))
        val pill=OverlayPill.forSession(ready,"Copied")
        assertEquals(PillState(PillKind.DONE,"Copied",holdMs=1500),pill);assertEquals("Inserted",OverlayPill.forSession(ready,"Inserted").text)
    }
    @Test fun `cleanup notice replaces the plain label and is held longer`() {
        val notice="11 of 12 polished · 1 kept as spoken"
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","b",warning=notice,cleanupOutcome="partial"))
        val pill=OverlayPill.forSession(ready,"Copied")
        assertEquals(PillKind.NOTICE,pill.kind);assertEquals(notice,pill.text);assertEquals(2500,pill.holdMs)
        val fallback=ready.copy(text=StudioText("a","a",warning="Polishing unavailable",cleanupOutcome="raw_fallback"))
        assertEquals("Polishing unavailable",OverlayPill.forSession(fallback,"Copied").text)
    }
    @Test fun `a stale recording message is not a cleanup notice`() {
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("a","b",warning="old",cleanupOutcome="cleaned"))
        assertEquals(PillKind.DONE,OverlayPill.forSession(ready,"Copied").kind)
    }
    @Test fun `blank result explains itself and undelivered text shows nothing`() {
        val empty=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("um","",cleanupOutcome="empty"),message="Only filler sounds · nothing to copy")
        assertEquals("Only filler sounds · nothing to copy",OverlayPill.forSession(empty).text)
        val ready=StudioState(phase=StudioPhase.READY,source="overlay",text=StudioText("Hello","Hello"))
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(ready,null).kind)
    }
    @Test fun `overlay errors show a short reason and studio sessions stay hidden`() {
        val error=StudioState(phase=StudioPhase.ERROR,source="overlay",message="x".repeat(300))
        val pill=OverlayPill.forSession(error);assertEquals(PillKind.ERROR,pill.kind);assertEquals(90,pill.text.length);assertEquals(OverlayPill.ERROR_READ_MS,pill.holdMs)
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(error.copy(source="studio")).kind)
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(StudioState(phase=StudioPhase.RECORDING,source="overlay")).kind)
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(StudioState()).kind)
    }
    @Test fun `a floating mic error is read once and then settles into a chip that never times out`() {
        val error=StudioState(phase=StudioPhase.ERROR,source="overlay",message="No connection")
        val pill=OverlayPill.forSession(error)
        assertTrue(pill.recoverable);assertFalse(pill.collapsed);assertEquals(OverlayPill.ERROR_READ_MS,pill.holdMs)
        val chip=pill.then!!
        // The chip is still an error, still recoverable, has no hold to expire and nothing after it: only the user ends it.
        assertEquals(PillKind.ERROR,chip.kind);assertTrue(chip.collapsed);assertTrue(chip.recoverable)
        assertEquals(0,chip.holdMs);assertNull(chip.then);assertEquals(OverlayPill.CHIP_TEXT,chip.text)
        assertTrue(OverlayPill.terminal(chip))
    }
    @Test fun `the voice keyboard error notice keeps its short hold and has no chip`() {
        val pill=OverlayPill.forSession(StudioState(phase=StudioPhase.ERROR,source="keyboard",message="Nope"),source="keyboard")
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
        assertFalse(OverlayPill.terminal(PillState()));assertFalse(OverlayPill.terminal(OverlayPill.command))
        assertTrue(OverlayPill.terminal(PillState(PillKind.DONE)));assertTrue(OverlayPill.terminal(PillState(PillKind.ERROR)))
    }
    @Test fun `keyboard source maps ready and error and stays hidden for the default source`() {
        val ready=StudioState(phase=StudioPhase.READY,source="keyboard",text=StudioText("Hello","Hello"))
        assertEquals(PillState(PillKind.DONE,"Inserted",holdMs=1500),OverlayPill.forSession(ready,"Inserted","keyboard"))
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(ready,"Inserted").kind)
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(ready.copy(source="overlay"),"Inserted","keyboard").kind)
        val error=StudioState(phase=StudioPhase.ERROR,source="keyboard",message="Nope")
        assertEquals(PillKind.ERROR,OverlayPill.forSession(error,source="keyboard").kind)
        assertEquals(PillKind.HIDDEN,OverlayPill.forSession(error).kind)
        assertEquals(PillKind.PROGRESS,OverlayPill.forSession(processing(chunk=3,chunks=12).copy(source="keyboard"),source="keyboard").kind)
    }
    @Test fun `progress parts match the text`() {
        assertEquals(OverlayPill.PillProgress(false,3,12),OverlayPill.progress(processing(chunk=3,chunks=12)))
        assertEquals(OverlayPill.PillProgress(false,0,0),OverlayPill.progress(processing(chunk=1,chunks=1)))
        assertEquals(OverlayPill.PillProgress(true,2,4),OverlayPill.progress(processing(StudioStage.CLEANING,section=2,sections=4)))
        assertEquals(OverlayPill.PillProgress(true,0,0),OverlayPill.progress(processing(StudioStage.CLEANING)))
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
    @Test fun `the loading words come from the caller, so the pill stays free of Android`() {
        val pill=OverlayPill.forSession(processing().copy(loadingLanguage="ta"),loadingText={"CARGANDO $it"})
        assertEquals("CARGANDO ta",pill.text)
    }
    @Test fun `the pill says which model is loading after a flip, and goes back to Transcribing once it is loaded`() {
        val loading=processing().copy(loadingLanguage="ta")
        val pill=OverlayPill.forSession(loading)
        assertEquals(PillKind.PROGRESS,pill.kind);assertTrue(pill.spinner)
        assertEquals("Loading the ${TranscriptionLanguages.displayName("ta")} model",pill.text)
        assertEquals("Transcribing…",OverlayPill.forSession(loading.copy(loadingLanguage=null)).text)
    }
}
