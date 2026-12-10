package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class OverlayErrorsTest {
    private fun failed(kind: FailureKind?, delivery: Delivery? = Delivery.NOT_SENT, fault: StudioFault? = null, retry: Boolean = true) =
        StudioState(phase = StudioPhase.ERROR, source = "overlay", sessionId = "s1", message = "msg", retry = retry,
            failure = StudioFailure(kind, delivery, fault))
    private val facts = ErrorFacts(targetValid = true, audioKept = true)
    @Test fun `the Models button opens Models itself when the language is known`() {
        val target = OverlayErrors.appTarget(Routes.MODELS, "en")
        assertEquals("models?language=en", target)
        assertEquals(target, Routes.resolve(target))
        assertEquals(Routes.MODELS, Routes.base(Routes.resolve(target)))
        // Without a known language the plain name still opens Models.
        assertEquals(Routes.MODELS, Routes.resolve(OverlayErrors.appTarget(Routes.MODELS, null)))
        assertEquals(Routes.MODELS, Routes.resolve(OverlayErrors.appTarget(Routes.MODELS, "zz")))
        assertEquals(Routes.PROVIDERS, OverlayErrors.appTarget(Routes.PROVIDERS, "en"))
    }

    private fun actions(s: StudioState, f: ErrorFacts = facts) = OverlayErrors.classify(s, f, overlayTestText).actions

    @Test fun `retry is offered for each passing failure only when nothing was sent`() {
        for (kind in listOf(FailureKind.OFFLINE, FailureKind.RATE_LIMITED, FailureKind.SERVER_ERROR, FailureKind.DEADLINE_OR_BAD_RESPONSE, FailureKind.CANCELLED)) {
            assertTrue("$kind not sent", ErrorAction.RETRY in actions(failed(kind)))
            assertFalse("$kind maybe processed", ErrorAction.RETRY in actions(failed(kind, Delivery.MAYBE_PROCESSED)))
        }
    }
    @Test fun `no retry for configuration or permanent failures whatever was sent`() {
        for (kind in listOf(FailureKind.KEY_REJECTED, FailureKind.QUOTA_EXHAUSTED, FailureKind.BAD_REQUEST, FailureKind.TOO_LONG, FailureKind.EMPTY, FailureKind.REJECTED))
            for (d in Delivery.values()) assertFalse("$kind $d", OverlayErrors.retrySafe(StudioFailure(kind, d)))
    }
    @Test fun `unknown failures and setup faults never unlock retry`() {
        assertFalse(OverlayErrors.retrySafe(null))
        assertFalse(OverlayErrors.retrySafe(StudioFailure()))
        assertFalse(OverlayErrors.retrySafe(StudioFailure(delivery = Delivery.NOT_SENT)))
        for (fault in StudioFault.values()) assertFalse("$fault", OverlayErrors.retrySafe(StudioFailure(FailureKind.OFFLINE, Delivery.NOT_SENT, fault)))
    }
    @Test fun `a phone model that did not load keeps the speech service sentence out of the panel, and other server errors keep it`() {
        val speechService = "speech service"
        for (why in listOf(ModelLoadFailure.MEMORY, ModelLoadFailure.FILES)) {
            val s = failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = why)) }
            val e = OverlayErrors.classify(s, facts, overlayTestText)
            assertFalse("$why: ${e.detail}", e.detail.contains(speechService))
            assertTrue(ErrorAction.RETRY in e.actions)
        }
        assertTrue(OverlayErrors.classify(failed(FailureKind.SERVER_ERROR), facts, overlayTestText).detail.contains(speechService))
        val runtime = failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = ModelLoadFailure.RUNTIME)) }
        assertTrue(OverlayErrors.classify(runtime, facts, overlayTestText).detail.contains(speechService))
    }
    @Test fun `retry also needs the session to offer one`() {
        assertFalse(ErrorAction.RETRY in actions(failed(FailureKind.OFFLINE, retry = false)))
    }
    @Test fun `dismiss is always last and always there`() {
        val cases = listOf(failed(FailureKind.OFFLINE), failed(FailureKind.KEY_REJECTED), failed(null, null), failed(null, null, StudioFault.MIC_PERMISSION),
            failed(null, null, StudioFault.NO_SPEECH), failed(FailureKind.OFFLINE).copy(failure = null))
        for (s in cases) for (f in listOf(facts, ErrorFacts(targetValid = false), ErrorFacts(privateTake = true, hasText = true, textSaved = true))) {
            val a = actions(s, f);assertEquals(ErrorAction.DISMISS, a.last());assertEquals(1, a.count { it == ErrorAction.DISMISS })
        }
    }
    @Test fun `a changed field offers copy or open and never retry`() {
        val s = failed(FailureKind.OFFLINE).copy(text = StudioText("hello"), entryId = "e1")
        val stale = OverlayErrors.classify(s, ErrorFacts(targetValid = false, hasText = true, textSaved = true), overlayTestText)
        assertEquals(ErrorClass.STALE_FIELD, stale.kind)
        assertEquals(listOf(ErrorAction.COPY, ErrorAction.OPEN, ErrorAction.DISMISS), stale.actions)
        assertEquals(Routes.HISTORY, stale.openScreen);assertEquals("e1", stale.openNoteId)
        assertTrue(stale.detail.contains("text field changed"))
        val live = OverlayErrors.classify(s, ErrorFacts(targetValid = true, hasText = true, textSaved = true), overlayTestText)
        assertEquals(ErrorClass.TEMPORARY, live.kind);assertTrue(ErrorAction.RETRY in live.actions)
    }
    @Test fun `configuration problems point at provider settings and offer no retry`() {
        val e = OverlayErrors.classify(failed(FailureKind.KEY_REJECTED), facts, overlayTestText)
        assertEquals(ErrorClass.CONFIGURATION, e.kind);assertEquals(Routes.PROVIDERS, e.settingsScreen)
        assertEquals(listOf(ErrorAction.OPEN, ErrorAction.SETTINGS, ErrorAction.DISMISS), e.actions)
        assertEquals(Routes.HISTORY, e.openScreen)
        assertEquals(ErrorClass.CONFIGURATION, OverlayErrors.classify(failed(null, null, StudioFault.NOT_CONFIGURED), ErrorFacts(), overlayTestText).kind)
    }
    @Test fun `a missing microphone permission offers the permission prompt`() {
        val e = OverlayErrors.classify(failed(null, null, StudioFault.MIC_PERMISSION), ErrorFacts(), overlayTestText)
        assertEquals(ErrorClass.PERMISSION, e.kind);assertNull(e.settingsScreen);assertEquals("Allow microphone", e.settingsLabel)
        assertEquals(listOf(ErrorAction.SETTINGS, ErrorAction.DISMISS), e.actions)
    }
    @Test fun `copy needs text and open needs something saved`() {
        val s = failed(FailureKind.TOO_LONG)
        assertEquals(listOf(ErrorAction.OPEN, ErrorAction.DISMISS), actions(s))
        assertEquals(listOf(ErrorAction.DISMISS), actions(s, ErrorFacts()))
        assertEquals(listOf(ErrorAction.COPY, ErrorAction.DISMISS), actions(s, ErrorFacts(hasText = true)))
        // Audio kept beats nothing, a saved note beats audio.
        assertEquals(Routes.HISTORY, OverlayErrors.classify(s, ErrorFacts(audioKept = true, textSaved = true), overlayTestText).openScreen)
    }
    @Test fun `the kept audio sentence and the open label come from resources`() {
        val e = OverlayErrors.classify(failed(FailureKind.OFFLINE), ErrorFacts(audioKept = true), overlayTestText)
        assertTrue(e.detail, e.detail.contains(overlayTestText(R.string.notes_audio_kept)))
        assertEquals(overlayTestText(R.string.notes_open_recording), e.openLabel)
    }
    @Test fun `Open recording opens Notes on that take by note id or by recording id, and never on a private take`() {
        val s = failed(FailureKind.OFFLINE).copy(sessionId = "take-1")
        val kept = OverlayErrors.classify(s, ErrorFacts(audioKept = true), overlayTestText)
        assertEquals(Routes.HISTORY, kept.openScreen);assertEquals("a take without words is named by its recording id", "take-1", kept.openNoteId)
        val saved = OverlayErrors.classify(s.copy(entryId = "note-1"), ErrorFacts(textSaved = true, audioKept = true), overlayTestText)
        assertEquals(Routes.HISTORY, saved.openScreen);assertEquals("note-1", saved.openNoteId)
        assertNull("no session id, no row to open: the list opens", OverlayErrors.classify(s.copy(sessionId = ""), ErrorFacts(audioKept = true), overlayTestText).openNoteId)
        val private = OverlayErrors.classify(s, ErrorFacts(privateTake = true, audioKept = true), overlayTestText)
        assertNull(private.openScreen);assertNull(private.openNoteId)
    }
    @Test fun `a private take never offers open and says where its audio lives`() {
        val e = OverlayErrors.classify(failed(FailureKind.OFFLINE), ErrorFacts(privateTake = true, audioKept = true, textSaved = true), overlayTestText)
        assertNull(e.openScreen);assertFalse(ErrorAction.OPEN in e.actions)
        assertTrue(e.detail.contains("Private take: kept encrypted on this phone only until you dismiss this."));assertFalse(e.detail.contains("Recordings"));assertFalse(e.detail.contains("memory"))
        assertTrue(ErrorAction.RETRY in e.actions)
    }
    @Test fun `a may have been processed failure explains why retry is off`() {
        val e = OverlayErrors.classify(failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED), facts, overlayTestText)
        assertEquals(ErrorClass.TEMPORARY, e.kind);assertFalse(ErrorAction.RETRY in e.actions)
        assertTrue(e.detail.contains("charged twice"))
    }
    @Test fun `the panel text has no dashes`() {
        val all = FailureKind.values().flatMap { k -> Delivery.values().map { d -> failed(k, d) } } + StudioFault.values().map { failed(null, null, it) }
        for (s in all) for (f in listOf(facts, ErrorFacts(targetValid = false), ErrorFacts(privateTake = true))) {
            val e = OverlayErrors.classify(s, f, overlayTestText)
            assertFalse(e.detail, e.detail.any { it == '-' || it == '–' || it == '—' })
        }
    }
}
