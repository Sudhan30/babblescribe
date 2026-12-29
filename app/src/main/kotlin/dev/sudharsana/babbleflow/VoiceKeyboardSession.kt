package dev.sudharsana.babbleflow

import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the session needs from the input method service. Keeps the coordinator testable on the JVM. */
internal interface KeyboardHost {
    /** One batch edit, chunked. False when the connection is gone or refused the edit. */
    fun commit(text: String): Boolean
    /** getTextBeforeCursor(1, 0): one character, to add a joining space. The only other read is [undoInsert], on an Undo tap. */
    fun textBeforeCursor(): CharSequence?
    fun panelVisible(): Boolean
    fun switchBack(): Boolean
    fun openMicPermission()
    fun openApp(screen: String)
    /** Opens the app on the Models screen filtered to [language]. Nothing is downloaded from the keyboard. */
    fun openModels(language: String) {}
    /** Refused-model notice for [stepId] when a speech step's model was refused, or null. */
    fun refusedNotice(stepId: String): String? = null
    fun postResultNotification(state: StudioState, kept: Boolean)
    fun micGranted(): Boolean
    fun keyguardLocked(): Boolean
    fun autoReturn(): Boolean
    /**
     * Undo (ADR-010 BW-008): in one batch edit, read the text before the cursor up to the length of [inserted], and delete exactly that
     * many units only when it equals [inserted]. The read text is compared and dropped at once; it is never logged or kept.
     */
    fun undoInsert(inserted: String): UndoOutcome = UndoOutcome.NO_CONNECTION
    /**
     * Whether the audio of take [sessionId] is kept and listed in Notes. It reads the recording store (disk), so the session calls it
     * only off the main thread.
     */
    fun audioKept(sessionId: String): Boolean = false
    /** The phone's words for the notice a finished take leaves ([OverlayPill.forSession]). */
    fun pillWords(): PillWords
}

/**
 * Coordinates one voice keyboard with the shared [StudioController]. All calls happen on the main thread.
 * It never logs, stores or displays dictated text and never touches the clipboard.
 */
internal class VoiceKeyboardSession(
    private val controller: StudioController,
    private val host: KeyboardHost,
    private val scope: CoroutineScope,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val onOwnership: (String?) -> Unit = { VoiceKeyboardPresence.ownedSession = it },
    /** Reads the field's autofill id. Replaceable because the platform getter is missing on older versions. */
    private val autofill: (EditorInfo?) -> android.view.autofill.AutofillId? = ::autofillOf,
    /** Where [KeyboardHost.audioKept] runs. Replaceable so a test can run it on its own clock. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val gesture = MicGesture()
    private val _ui = MutableStateFlow(PanelUi())
    val ui: StateFlow<PanelUi> get() = _ui

    private var field = FieldPolicy()
    private var enter = EnterAction(EnterAction.Kind.KEY_EVENT)
    private var target = EditorTarget(0, null, -1, 0)
    private var inputActive = false
    private var sessionTarget: EditorTarget? = null
    private var ephemeral = false
    private var ownSession: String? = null
    private var notice: LocalNotice? = null
    /** True from the moment the panel is hidden until it is shown again. Starts true: no panel has been shown yet. */
    private var panelHidden = true
    private var cancelArmed = false
    private var stalled = false
    private var delivered = ""
    private var handledError = ""
    private var noticeJob: Job? = null
    private var keptJob: Job? = null
    private var armJob: Job? = null
    private var stallJob: Job? = null
    private var stallKey = ""
    private var returnJob: Job? = null
    private var collector: Job? = null
    private var caret: Caret? = null
    private val undo = KeyboardUndo(clock)
    private var undoJob: Job? = null
    private var undoWaitJob: Job? = null

    fun begin() {
        collector?.cancel()
        collector = scope.launch { controller.state.collect { onState(it) } }
    }

    // --- editor lifecycle ---

    fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        readHostFacts()
        val inputType = info?.inputType ?: 0
        val next = EditorTarget(target.generation, info?.packageName, info?.fieldId ?: -1, inputType, autofill(info))
        val fresh = FieldPolicy.from(inputType, info?.imeOptions ?: 0, info?.privateImeOptions)
        val phase = controller.state.value.phase
        val takeInFlight = own() && (phase == StudioPhase.RECORDING || phase == StudioPhase.PROCESSING)
        // Android restarts input (restarting = true) when focus moves between views in one window, so a restart alone
        // proves nothing. Continuity needs a real field id and matching autofill id, no pending take, and no password.
        val same = restarting && !takeInFlight && !fresh.password &&
            next.packageName == target.packageName && next.fieldId == target.fieldId && next.fieldId != android.view.View.NO_ID &&
            next.autofill == target.autofill
        target = if (same) next else next.copy(generation = target.generation + 1)
        dropUndo()
        // A new field is a new action: the old failure no longer concerns what the person is looking at.
        if (!same) clearStickyError()
        // The caret is known only when the app reported one: -1 means it did not.
        caret = if (info != null && info.initialSelStart >= 0 && info.initialSelEnd >= 0) Caret(info.initialSelStart, info.initialSelEnd) else null
        inputActive = true
        // Moving to another field, or from an incognito field to a normal one, ends the incognito field's language choice.
        if (!(same && fresh.incognito)) releaseIncognitoChoice()
        field = fresh
        enter = EnterKey.resolve(info?.imeOptions ?: 0, inputType, info?.actionLabel)
        if (sessionTarget != null && sessionTarget != target && takeInFlight) {
            if (phase == StudioPhase.RECORDING) stopOrCancel()
            // An incognito take must not keep sending audio to the provider once its field is gone.
            else if (ephemeral) controller.cancel()
        }
        refresh()
    }

    /** The target the next result must match. Exposed for tests. */
    internal val currentTarget: EditorTarget get() = target

    fun onFinishInput() {
        releaseIncognitoChoice()
        dropUndo()
        inputActive = false
        refresh()
    }

    /**
     * The panel is about to be visible. The system also calls this after a restart of the same field while the panel never left the
     * screen (apps such as chat and web views restart input often). That must not wipe a failure the person has not acted on, so a
     * sticky error is cleared only when the panel really was hidden since. A new field clears it in [onStartInput].
     */
    fun onPanelShown() {
        readHostFacts()
        val wasHidden = panelHidden
        panelHidden = false
        dropUndo()
        if (wasHidden || notice?.sticky() != true) clearNotice()
        refresh()
    }

    /** The panel was hidden or the input view finished. Recording never continues unseen. */
    fun onPanelHidden() {
        readHostFacts()
        panelHidden = true
        dropUndo()
        gesture.reset()
        if (own() && controller.state.value.phase == StudioPhase.RECORDING) stopOrCancel()
        refresh()
    }

    fun onDestroy() {
        undo.drop(); undoJob?.cancel(); undoWaitJob?.cancel()
        returnJob?.cancel(); noticeJob?.cancel(); keptJob?.cancel(); armJob?.cancel(); stallJob?.cancel(); collector?.cancel()
        val s = controller.state.value
        if (own() && s.phase in setOf(StudioPhase.RECORDING, StudioPhase.PROCESSING)) {
            if (ephemeral) controller.cancel()
            else {
                if (s.phase == StudioPhase.RECORDING) controller.stop()
                // The take outlives the keyboard. Ownership stays so the app never copies it to the clipboard on its next
                // open, and it is marked orphaned so the "Transcript ready" notification is still posted. The text is
                // kept in History (or the Recorder), never on the clipboard.
                VoiceKeyboardPresence.orphanedSession = s.sessionId
                return
            }
        } else if (own() && ephemeral && s.phase == StudioPhase.READY) controller.cancel()
        // Clear only what this instance set. A later keyboard instance must not clear another instance's orphaned take.
        val mine = ownSession
        ownSession = null
        if (mine != null && VoiceKeyboardPresence.ownedSession == mine) onOwnership(null)
    }

    // --- mic ---

    fun micDown() {
        recheckHostFacts()
        clearStickyError()
        micDownCommand()
    }

    private fun micDownCommand() = act(when (_ui.value.mic) {
        MicAction.START, MicAction.STOP -> gesture.down(clock())
        MicAction.STOP_OTHER -> { stopForeign(); MicCommand.NONE }
        MicAction.ALLOW -> { host.openMicPermission(); MicCommand.NONE }
        MicAction.DISABLED -> MicCommand.NONE
        MicAction.OPEN_MEETING -> { host.openApp(Routes.MEETING); MicCommand.NONE }
    })

    fun micUp() = act(gesture.up(clock()))
    fun micCancel() = act(gesture.cancel())

    /** Screen reader activation: a single click toggles. */
    fun micClick() {
        recheckHostFacts()
        clearStickyError()
        when (_ui.value.mic) {
            MicAction.START, MicAction.STOP -> act(gesture.click())
            MicAction.STOP_OTHER -> stopForeign()
            MicAction.ALLOW -> host.openMicPermission()
            MicAction.DISABLED -> {}
            MicAction.OPEN_MEETING -> host.openApp(Routes.MEETING)
        }
    }

    /** Defence in depth: a meeting is never ended from the keyboard, even if the panel state was stale when the tap landed. */
    private fun stopForeign() { if (controller.state.value.source != "meeting") controller.stop() }

    private fun act(command: MicCommand) {
        when (command) {
            MicCommand.NONE -> {}
            MicCommand.START -> startTake()
            MicCommand.LOCK -> controller.lock()
            MicCommand.STOP -> stopForeign()
            MicCommand.CANCEL -> discardOwn()
        }
        refresh()
    }

    private fun startTake() {
        if (!allowedToStart()) { gesture.reset(); return }
        // Before anything is touched: a result only the shared state holds (unsaved words, an edited draft, a failed take's temporary recording) is not replaced from here.
        // The notice opens the Recorder, where it can be saved, copied or tried again. The refusal clears nothing and starts nothing.
        if (controller.takeHeldFor(SURFACE_KEYBOARD) != TakeHold.NONE) {
            gesture.reset()
            showNotice(LocalNotice(PillKind.ERROR, StatusId.FINISH_LAST_TAKE, holdMs = OverlayPill.ERROR_MS))
            return
        }
        dropUndo()
        clearNotice()
        returnJob?.cancel()
        sessionTarget = target
        ephemeral = field.incognito
        controller.start(copyOnReady = true, source = "keyboard", ephemeral = ephemeral)
        val s = controller.state.value
        if (s.phase == StudioPhase.RECORDING && s.source == "keyboard") {
            ownSession = s.sessionId
            onOwnership(s.sessionId)
        } else {
            gesture.reset()
            ownSession = null
            if (s.phase == StudioPhase.ERROR) showNotice(LocalNotice(PillKind.ERROR, StatusId.LITERAL, s.message.take(90)))
        }
    }

    private fun allowedToStart() = !host.keyguardLocked() && !field.password && !field.noMic && host.micGranted() && inputActive

    private fun stopOrCancel() {
        gesture.reset()
        if (ephemeral) controller.cancel() else controller.stop()
    }

    fun discard() = discardOwn().also { refresh() }

    private fun discardOwn() {
        gesture.reset()
        if (own()) controller.cancel()
    }

    /** Tapping the status while working arms a cancel, a second tap cancels. */
    fun statusTap() {
        val s = controller.state.value
        if (!(own() && s.phase == StudioPhase.PROCESSING)) return
        if (cancelArmed) {
            cancelArmed = false
            // Asked first: a take history no longer allows is deleted in the background, so the store can still have it after the cancel.
            val loses = controller.stopLosesAudio()
            controller.cancel()
            val shown = LocalNotice(PillKind.NOTICE, StatusId.CANCELLED, holdMs = OverlayPill.NOTICE_MS)
            showNotice(shown)
            // History off and a Private session keep temporary audio only, so the store is asked before the notice says it is in Notes.
            if (!ephemeral && !loses) markCancelledKept(shown, s.sessionId)
        } else {
            cancelArmed = true
            armJob?.cancel()
            armJob = scope.launch { delay(OverlayPill.CONFIRM_MS); cancelArmed = false; refresh() }
        }
        refresh()
    }

    fun openApp(screen: String) {
        if (screen == Routes.STUDIO) ui.value.refusedStepId?.let { OpenRefusedStep.request(it, Task.SPEECH) }
        host.openApp(screen)
    }

    /**
     * A tap on a side of the language toggle. While a hold to talk gesture is active the flip sets the next recording, otherwise the one in
     * progress (or the next one when idle). Only the controller decides whether the code is in the pair.
     */
    fun setLanguage(code: String) {
        // Checked live, not from the last drawn panel: a lock or a field change can land between the draw and the tap.
        val s = controller.state.value
        if (host.keyguardLocked() || field.password || field.noMic) return
        if (s.phase == StudioPhase.RECORDING && !KeyboardPanel.own(s, ownSession)) return
        val before = s.nextLanguage
        controller.setLanguage(code, forNext = gesture.holding)
        // A choice made for the next recording while an incognito field is open must not outlive that field.
        if (field.incognito && controller.state.value.nextLanguage == code && before != code) incognitoNext = code
        refresh()
    }

    /** The language chosen for the next recording while an incognito field was open, to be dropped when that field closes. */
    private var incognitoNext: String? = null
    private fun releaseIncognitoChoice() {
        incognitoNext?.let { controller.clearNextLanguage(it) }
        incognitoNext = null
    }

    /** The "not downloaded" marker. Refused during a recording, so a tap can never take the user out of the keyboard and end the take. */
    fun openModels(language: String) {
        // Opening the app would lose a result in progress or cancel an incognito take, and must not happen from a locked phone or a blocked field.
        val phase = controller.state.value.phase
        if (phase == StudioPhase.RECORDING || phase == StudioPhase.PROCESSING) return
        if (host.keyguardLocked() || field.password || field.noMic) return
        if (language !in TranscriptionLanguages.CODES) return
        host.openModels(language)
    }

    // --- undo (ADR-010 BW-008) ---

    /** `onUpdateSelection`: the caret is tracked, and the Undo token learns whether the move was the one it expected. */
    fun onSelection(newStart: Int, newEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        caret = Caret(newStart, newEnd, composing = candidatesStart >= 0 && candidatesEnd >= 0)
        when (undo.onSelection(newStart, newEnd)) {
            UndoEvent.ARMED -> {
                undoWaitJob?.cancel()
                showNotice(LocalNotice(PillKind.DONE, StatusId.INSERTED, holdMs = KeyboardUndoRules.UNDO_MS, undo = true))
                undoJob?.cancel()
                undoJob = scope.launch { delay(KeyboardUndoRules.UNDO_MS); undo.timedOut(); undoExpired() }
            }
            UndoEvent.DROPPED -> endUndoNotice()
            // The words were deleted but the caret did not come back to where they began: say so rather than showing nothing.
            UndoEvent.REMOVAL_UNCONFIRMED -> { undoWaitJob?.cancel(); showNotice(LocalNotice(PillKind.ERROR, StatusId.UNDO_UNCONFIRMED, holdMs = OverlayPill.ERROR_MS)) }
            UndoEvent.REMOVED_CONFIRMED -> {
                undoWaitJob?.cancel()
                showNotice(LocalNotice(PillKind.NOTICE, if (insertedSaved) StatusId.UNDONE_KEPT else StatusId.UNDONE, holdMs = OverlayPill.NOTICE_MS))
            }
            UndoEvent.NONE -> {}
        }
    }

    /** Whether the insertion the Undo token covers has a note. */
    private var insertedSaved = false

    /** The Undo button. Two checks in order: the token is live, then the words read back equal what was inserted. Otherwise nothing changes. */
    fun undo() {
        val live = undo.token()
        if (host.keyguardLocked() || live == null || !KeyboardUndoRules.mayUndoHere(live.generation, target.generation, inputActive, field)) {
            dropUndo(); refresh(); return
        }
        val token = undo.beginRemoval() ?: run { endUndoNotice(); return }
        undoJob?.cancel()
        when (host.undoInsert(token.inserted)) {
            UndoOutcome.DELETED -> {
                clearNotice()
                undoWaitJob?.cancel()
                undoWaitJob = scope.launch {
                    delay(KeyboardUndoRules.CONFIRM_MS + 50)
                    if (undo.waitingForRemoval && undo.timedOut() == UndoEvent.REMOVAL_UNCONFIRMED) showNotice(LocalNotice(PillKind.ERROR, StatusId.UNDO_UNCONFIRMED, holdMs = OverlayPill.ERROR_MS))
                }
                refresh()
            }
            UndoOutcome.MISMATCH -> { undo.drop(); showNotice(LocalNotice(PillKind.NOTICE, StatusId.UNDO_CHANGED, holdMs = OverlayPill.NOTICE_MS)) }
            UndoOutcome.REFUSED, UndoOutcome.NO_CONNECTION -> { undo.drop(); showNotice(LocalNotice(PillKind.NOTICE, StatusId.UNDO_REFUSED, holdMs = OverlayPill.NOTICE_MS)) }
        }
    }

    /** Any key on the panel drops the token: typing or moving the caret after an insertion makes Undo unsafe. */
    fun keyPressed() { dropUndo(); clearStickyError(); refresh() }

    private fun undoExpired() = endUndoNotice()

    private fun endUndoNotice() {
        if (notice?.undo == true) clearNotice()
        refresh()
    }

    private fun dropUndo() {
        undo.drop()
        undoJob?.cancel(); undoWaitJob?.cancel()
        if (notice?.undo == true) clearNotice()
    }

    // --- shared session events ---

    private fun own() = KeyboardPanel.own(controller.state.value, ownSession)

    private fun onState(s: StudioState) {
        val mine = KeyboardPanel.own(s, ownSession)
        // A take can end with no tap (a microphone error, low storage). A lock left behind would make the next tap a stop that does nothing.
        if (mine && s.phase != StudioPhase.RECORDING) gesture.reset()
        if (mine && s.phase == StudioPhase.READY && delivered != s.sessionId) {
            delivered = s.sessionId
            deliver(s)
        } else if (mine && s.phase == StudioPhase.ERROR && handledError != s.sessionId) {
            handledError = s.sessionId
            // No timeout: the failure stays until the next action, so a person who looked away still learns it and where the audio is.
            val refusedId = s.failure?.takeIf { it.modelHint }?.stepId
            val refusedText = refusedId?.let { host.refusedNotice(it) }
            val shown = if (refusedText != null) LocalNotice(PillKind.ERROR, StatusId.LITERAL, refusedText.take(90), refusedStepId = refusedId)
            else LocalNotice(PillKind.ERROR, if (s.message.isBlank()) StatusId.ERROR_GENERIC else StatusId.LITERAL, s.message.take(90))
            showNotice(shown)
            // The recording store is read off the main thread. A private take never keeps audio, so it is never asked.
            // An interrupted take's own message already says where the audio is, so the line would repeat it.
            if (!ephemeral && !s.privateResult && s.sessionId.isNotBlank() && s.failure?.fault != StudioFault.INTERRUPTED) markAudioKept(shown, s.sessionId)
            if (!host.panelVisible() && !ephemeral) host.postResultNotification(s, false)
            if (ephemeral) controller.cancel()
        }
        watchStall(s, mine)
        if (!mine && ownSession != null && s.phase == StudioPhase.IDLE) gesture.reset()
        // A take that starts anywhere (this keyboard, Studio, the floating mic) ends the old failure, so the panel shows the busy take and a tap never stops a recording by surprise.
        if (s.phase == StudioPhase.RECORDING || s.phase == StudioPhase.PROCESSING) clearStickyError()
        refresh()
    }

    private fun watchStall(s: StudioState, mine: Boolean) {
        if (!(mine && s.phase == StudioPhase.PROCESSING)) {
            stallJob?.cancel(); stallKey = ""; stalled = false; return
        }
        val key = OverlayPill.progressKey(s)
        if (key == stallKey) return
        stallKey = key; stalled = false
        stallJob?.cancel()
        stallJob = scope.launch { delay(OverlayPill.STALL_MS); stalled = true; refresh() }
    }

    private fun deliver(s: StudioState) {
        val text = controller.consumeClipboardText()
        val wasEphemeral = ephemeral
        if (text == null) {
            val pill = OverlayPill.forSession(s, host.pillWords(), null, "keyboard")
            showNotice(LocalNotice(PillKind.NOTICE, if (pill.text.isBlank()) StatusId.NOTHING_TO_INSERT else StatusId.LITERAL, pill.text, OverlayPill.NOTICE_MS))
            if (wasEphemeral) controller.cancel()
            return
        }
        val sane = sanitizeInsertedText(text)
        // Single line fields and terminals turn a line break into Enter, so only multi line fields keep them.
        val clean = if (field.multiLine) sane else sane.replace(Regex("[\\n\\t\\u2028\\u2029]+"), " ").trim()
        // A second insertion replaces the token: Undo removes only the latest words.
        dropUndo()
        val allowed = clean.isNotBlank() && !host.keyguardLocked() && sessionTarget != null && sessionTarget == target && inputActive && !field.password
        val toCommit = if (allowed) joinSpace(host.textBeforeCursor(), clean) else null
        val startCaret = caret
        // Undo shows only when the panel stays: with auto return the panel is gone before the button could be tapped.
        val armable = toCommit != null && KeyboardUndoRules.mayArm(startCaret, field, toCommit.length) && host.panelVisible() && !host.autoReturn()
        val ok = toCommit != null && host.commit(toCommit)
        val pill = OverlayPill.forSession(s, host.pillWords(), if (ok) PillDone.INSERTED else null, "keyboard")
        controller.keyboardDelivered(ok)
        val kept = controller.state.value
        val flow = s.flowNotice?.takeIf { ok && pill.kind == PillKind.NOTICE && pill.flow == it }
        when {
            flow != null -> showNotice(
                LocalNotice(PillKind.NOTICE, if (flow.kind == FlowNotice.Kind.BACK) StatusId.FLOW_BACK else StatusId.FLOW_SWITCHED, holdMs = pill.holdMs, flow = flow, session = s.sessionId),
                then = pill.then?.let { LocalNotice(PillKind.NOTICE, StatusId.LITERAL, it.text, it.holdMs) },
            )
            !ok -> showNotice(
                LocalNotice(PillKind.NOTICE, if (wasEphemeral) StatusId.PRIVATE_DISCARDED else StatusId.KEPT, holdMs = OverlayPill.NOTICE_MS),
                then = s.flowNotice?.let { f ->
                    LocalNotice(PillKind.NOTICE, if (f.kind == FlowNotice.Kind.BACK) StatusId.FLOW_BACK else StatusId.FLOW_SWITCHED, holdMs = OverlayPill.FLOW_NOTICE_MS, flow = f, session = s.sessionId)
                },
            )
            pill.kind == PillKind.NOTICE -> showNotice(LocalNotice(PillKind.NOTICE, StatusId.LITERAL, pill.text, pill.holdMs))
            else -> showNotice(LocalNotice(PillKind.DONE, StatusId.INSERTED, holdMs = OverlayPill.DONE_MS))
        }
        // Undo replaces only the plain "Inserted" notice. A provider switch notice or a cleanup warning must still be read first, so those
        // insertions get no Undo.
        if (ok && armable && flow == null && pill.kind != PillKind.NOTICE) {
            undo.inserted(s.sessionId, startCaret!!.start, toCommit!!, wasEphemeral, target.generation)
            insertedSaved = kept.entryId != null
            undoWaitJob?.cancel()
            undoWaitJob = scope.launch { delay(KeyboardUndoRules.ARM_MS + 50); undo.timedOut() }
        }
        if (wasEphemeral) controller.cancel()
        else if (!ok && !host.panelVisible() && !wasEphemeral) host.postResultNotification(kept, true)
        if (ok && host.autoReturn() && host.panelVisible()) {
            returnJob?.cancel()
            returnJob = scope.launch {
                delay(if (flow != null) pill.holdMs + (pill.then?.holdMs ?: 0) else AUTO_RETURN_MS) // let a switch notice be read first
                if (_ui.value.mode == PanelMode.RESULT || _ui.value.mode == PanelMode.IDLE) host.switchBack()
            }
        }
    }

    // --- notices and panel state ---

    private fun showNotice(n: LocalNotice, then: LocalNotice? = null) {
        notice = n
        if (n.flow != null) controller.noticeShown(n.session) // on screen now, so the next take compares against this one
        noticeJob?.cancel()
        if (n.holdMs > 0) noticeJob = scope.launch { delay(n.holdMs); if (then != null) showNotice(then) else { notice = null; refresh() } }
        refresh()
    }

    private fun clearNotice() { noticeJob?.cancel(); keptJob?.cancel(); notice = null }

    /** An error notice with no timeout. Only an action by the person ends it. */
    private fun LocalNotice.sticky() = kind == PillKind.ERROR && holdMs == 0L

    private fun clearStickyError() { if (notice?.sticky() == true) { clearNotice(); refresh() } }

    /** Adds the "audio is kept" line to [shown] when the recording exists, unless another notice replaced it meanwhile. */
    private fun markAudioKept(shown: LocalNotice, sessionId: String) {
        keptJob?.cancel()
        keptJob = scope.launch {
            val kept = withContext(io) { runCatching { host.audioKept(sessionId) }.getOrDefault(false) }
            if (kept && notice === shown) { notice = shown.copy(audioKept = true); refresh() }
        }
    }

    /** Says a cancelled take's audio is in Notes when the recording exists, unless another notice replaced [shown] meanwhile. */
    private fun markCancelledKept(shown: LocalNotice, sessionId: String) {
        keptJob?.cancel()
        keptJob = scope.launch {
            val kept = withContext(io) { runCatching { host.audioKept(sessionId) }.getOrDefault(false) }
            if (kept && notice === shown) { notice = shown.copy(status = StatusId.CANCELLED_KEPT); refresh() }
        }
    }

    /** The microphone grant and the keyguard, as read at the last show, new field or screen off. Null until the first read. */
    private var facts: HostFacts? = null
    private class HostFacts(val micGranted: Boolean, val keyguardLocked: Boolean)

    /** Reads the two host answers anew. Called when the panel is shown, a field starts and the screen goes off, never per level tick. */
    private fun readHostFacts() { facts = HostFacts(host.micGranted(), host.keyguardLocked()) }

    /** A tap is a person acting, not a level tick: read the grant and the keyguard anew and redraw, so a stale answer cannot leave the mic dead. */
    private fun recheckHostFacts() { readHostFacts(); refresh() }

    fun refresh() {
        // A locked or not granted answer is read again: neither the unlock nor the grant is announced to the keyboard, and no level ticks arrive
        // while the phone is locked or the microphone is not granted (no take can run), so the extra read never lands on a tick.
        val f = facts?.takeIf { !it.keyguardLocked && it.micGranted } ?: HostFacts(host.micGranted(), host.keyguardLocked()).also { facts = it }
        _ui.value = KeyboardPanel.map(
            PanelInput(controller.state.value, ownSession, field, f.micGranted, f.keyguardLocked, notice, cancelArmed, stalled)
        ).copy(enter = enter)
    }

    companion object {
        const val AUTO_RETURN_MS = 600L
    }
}

/** The autofill id helps tell two fields with the same id apart. Not available on every platform version. */
internal fun autofillOf(info: EditorInfo?): android.view.autofill.AutofillId? =
    if (info == null || android.os.Build.VERSION.SDK_INT < 36) null else runCatching { info.autofillId }.getOrNull()
