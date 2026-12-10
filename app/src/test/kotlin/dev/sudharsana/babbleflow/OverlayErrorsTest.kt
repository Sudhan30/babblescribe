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
    @Test fun `a phone model that did not load says so in its own sentence, and other server errors say the speech service had a problem`() {
        val memory = failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = ModelLoadFailure.MEMORY)) }
        val files = failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = ModelLoadFailure.FILES)) }
        assertEquals(overlayTestText(R.string.speech_model_out_of_memory), OverlayErrors.classify(memory, facts, overlayTestText).sentence)
        assertEquals(overlayTestText(R.string.speech_model_files_unusable), OverlayErrors.classify(files, facts, overlayTestText).sentence)
        for (s in listOf(memory, files)) assertTrue(ErrorAction.RETRY in OverlayErrors.classify(s, facts, overlayTestText).actions)
        assertEquals(overlayTestText(R.string.overlay_err_server_retry), OverlayErrors.classify(failed(FailureKind.SERVER_ERROR), facts, overlayTestText).sentence)
        val runtime = failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = ModelLoadFailure.RUNTIME)) }
        assertEquals(overlayTestText(R.string.overlay_err_server_retry), OverlayErrors.classify(runtime, facts, overlayTestText).sentence)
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
        // The field is what decides what the person can do next, so it is the one sentence.
        assertEquals(overlayTestText(R.string.overlay_err_stale_field), stale.sentence)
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
        assertEquals(ErrorClass.PERMISSION, e.kind);assertNull(e.settingsScreen);assertEquals(overlayTestText(R.string.vk_allow_mic), e.settingsLabel)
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
    @Test fun `the kept audio line and the open label come from resources`() {
        val e = OverlayErrors.classify(failed(FailureKind.OFFLINE), ErrorFacts(audioKept = true), overlayTestText)
        assertEquals(overlayTestText(R.string.notes_audio_kept), e.kept)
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
        assertEquals(overlayTestText(R.string.overlay_err_private_kept), e.kept)
        assertTrue(ErrorAction.RETRY in e.actions)
    }
    @Test fun `a may have been processed failure says the service may have processed the audio and gives no reason line about charges`() {
        val e = OverlayErrors.classify(failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED), facts, overlayTestText)
        assertEquals(ErrorClass.TEMPORARY, e.kind);assertFalse(ErrorAction.RETRY in e.actions)
        // Retry is simply not there. The kept audio line and Open recording say where the audio is.
        assertEquals(overlayTestText(R.string.overlay_err_server_maybe), e.sentence)
        assertEquals(overlayTestText(R.string.notes_audio_kept), e.kept)
        assertEquals(listOf(ErrorAction.OPEN, ErrorAction.DISMISS), e.actions)
    }
    @Test fun `a same failure gives the same sentence every time whatever the controller said`() {
        val a = failed(FailureKind.OFFLINE).copy(message = "Could not reach the speech service. Check your connection, then tap Retry.")
        val b = a.copy(message = "something else entirely")
        assertEquals(OverlayErrors.classify(a, facts, overlayTestText), OverlayErrors.classify(b, facts, overlayTestText))
        assertEquals(overlayTestText(R.string.overlay_err_offline), OverlayErrors.classify(a, facts, overlayTestText).sentence)
    }

    private val everyState = FailureKind.values().flatMap { k -> Delivery.values().map { d -> failed(k, d) } } + StudioFault.values().map { failed(null, null, it) } +
        ModelLoadFailure.values().map { w -> failed(FailureKind.SERVER_ERROR).let { it.copy(failure = it.failure!!.copy(loadFailure = w)) } } + failed(null, null).copy(failure = null)
    private val everyFacts = listOf(facts, ErrorFacts(targetValid = false), ErrorFacts(privateTake = true), ErrorFacts(textSaved = true, hasText = true), ErrorFacts())

    @Test fun `every panel is one sentence plus at most one kept line, every word from a resource`() {
        // A resource lookup that records which ids were asked for: each id the panel uses must be a string resource, never typed text.
        val asked = mutableSetOf<Int>()
        val text: (Int) -> String = { asked += it; overlayTestText(it) }
        for (s in everyState) for (f in everyFacts) {
            val e = OverlayErrors.classify(s, f, text)
            assertTrue("a sentence is always said", e.sentence.startsWith("string#"))
            assertTrue("kept is empty or a resource: ${e.kept}", e.kept.isEmpty() || e.kept.startsWith("string#"))
            assertTrue("labels are resources: ${e.openLabel} ${e.settingsLabel}", (e.openLabel.isEmpty() || e.openLabel.startsWith("string#")) && e.settingsLabel.startsWith("string#"))
            assertEquals("a private take never says where saved audio is, and says only its own line", if (f.privateTake) overlayTestText(R.string.overlay_err_private_kept) else if (f.audioKept) overlayTestText(R.string.notes_audio_kept) else "", e.kept)
        }
        assertTrue(asked.isNotEmpty())
    }
    @Test fun `every failure kind and every setup fault has its own sentence`() {
        val ids = mutableMapOf<String, String>()
        for (k in FailureKind.values()) for (d in Delivery.values()) ids["$k/$d"] = OverlayErrors.sentence(failed(k, d), overlayTestText)
        for (f in StudioFault.values()) ids["fault $f"] = OverlayErrors.sentence(failed(null, null, f), overlayTestText)
        assertTrue(ids.values.all { it.startsWith("string#") })
        // The faults and the kinds an overlay can show are told apart: only the generic fallback is shared, by the kinds that have no better words.
        val faults = StudioFault.values().map { ids.getValue("fault $it") }
        assertEquals(StudioFault.values().size, faults.toSet().size)
    }
    @Test fun `no panel sentence is typed in Kotlin, so a resource id decides each one`() {
        // The same state under a lookup that answers differently gives different text: nothing in the sentence is fixed English.
        val loud: (Int) -> String = { "LOUD$it" }
        for (s in everyState) assertEquals(OverlayErrors.sentence(s, overlayTestText).removePrefix("string#"), OverlayErrors.sentence(s, loud).removePrefix("LOUD"))
    }
}
