package dev.sudharsana.babbleflow

import android.text.InputType
import android.view.inputmethod.EditorInfo

/**
 * Pure rules for the voice keyboard. Nothing here touches Android services, so every rule is a plain JUnit test.
 * Nothing here reads or logs the text of a field.
 */

/** What the focused field allows. Built from the EditorInfo flags only, never from field text. */
data class FieldPolicy(
    val password: Boolean = false,
    /** IME_FLAG_NO_PERSONALIZED_LEARNING: incognito tabs and similar. Takes are ephemeral. */
    val incognito: Boolean = false,
    /** The app asked keyboards not to offer a microphone. */
    val noMic: Boolean = false,
    val multiLine: Boolean = false,
    val typeNull: Boolean = false,
) {
    companion object {
        fun from(inputType: Int, imeOptions: Int, privateImeOptions: String?): FieldPolicy {
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val password = (cls == InputType.TYPE_CLASS_TEXT && variation in PASSWORD_TEXT) ||
                (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            val tokens = privateImeOptions.orEmpty().split(',', ' ', ';').filter { it.isNotBlank() }
            return FieldPolicy(
                password = password,
                incognito = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0,
                noMic = tokens.any { it == "nm" || it.endsWith("noMicrophoneKey") },
                multiLine = cls == InputType.TYPE_CLASS_TEXT && inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0,
                typeNull = inputType == InputType.TYPE_NULL,
            )
        }

        private val PASSWORD_TEXT = setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
    }
}

/** What the Enter key does in this field. */
data class EnterAction(val kind: Kind, val action: Int = 0, val label: String? = null) {
    enum class Kind { NEWLINE, KEY_EVENT, EDITOR_ACTION }
}

object EnterKey {
    fun resolve(imeOptions: Int, inputType: Int, actionLabel: CharSequence?): EnterAction {
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val multiLine = inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
        return when {
            multiLine -> EnterAction(EnterAction.Kind.NEWLINE)
            imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0 ||
                action == EditorInfo.IME_ACTION_NONE || action == EditorInfo.IME_ACTION_UNSPECIFIED ->
                EnterAction(EnterAction.Kind.KEY_EVENT)
            else -> EnterAction(EnterAction.Kind.EDITOR_ACTION, action, label(actionLabel))
        }
    }

    const val MAX_LABEL = 40

    /** Another app writes this text onto our key: one line, and no longer than a key label needs. */
    private fun label(raw: CharSequence?): String? {
        if (raw == null) return null
        val line = raw.take(MAX_LABEL * 4).map { if (it.isWhitespace() || it.isISOControl()) ' ' else it }.joinToString("").trim()
        var end = minOf(line.length, MAX_LABEL)
        if (end < line.length && Character.isHighSurrogate(line[end - 1])) end--
        return line.substring(0, end).trim().takeIf { it.isNotEmpty() }
    }
}

/** Splits a long transcript so one commitText never exceeds the binder limit. */
internal fun chunkForCommit(text: String, max: Int = 8_000): List<String> {
    if (text.length <= max) return listOf(text)
    val out = ArrayList<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + max, text.length)
        if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
        out.add(text.substring(start, end))
        start = end
    }
    return out
}

enum class MicCommand { NONE, START, STOP, LOCK, CANCEL }

/** Tap to talk (lock on a short press) or hold to talk (stop on release). */
class MicGesture(private val holdMs: Long = HOLD_MS) {
    private var downAt = -1L
    var locked = false
        private set

    /** A finger is down on the microphone and the take is not locked: a hold to talk recording is in progress. */
    val holding: Boolean get() = downAt >= 0 && !locked

    fun down(now: Long): MicCommand = when {
        locked -> { locked = false; downAt = -1L; MicCommand.STOP }
        downAt >= 0 -> MicCommand.NONE
        else -> { downAt = now; MicCommand.START }
    }

    fun up(now: Long): MicCommand {
        if (downAt < 0) return MicCommand.NONE
        val held = now - downAt
        downAt = -1L
        return if (held < holdMs) { locked = true; MicCommand.LOCK } else MicCommand.STOP
    }

    /** The touch was taken away while held. A locked recording is left alone. */
    fun cancel(): MicCommand {
        if (downAt < 0) return MicCommand.NONE
        downAt = -1L
        return MicCommand.CANCEL
    }

    /** Screen reader click: start and lock, or stop. */
    fun click(): MicCommand = if (locked) { locked = false; downAt = -1L; MicCommand.STOP } else { locked = true; downAt = -1L; MicCommand.START }

    fun reset() { downAt = -1L; locked = false }

    companion object { const val HOLD_MS = 350L }
}

object RepeatSchedule {
    const val FIRST_MS = 400L
    const val EVERY_MS = 50L
    fun delayBefore(repeat: Int): Long = if (repeat == 0) FIRST_MS else EVERY_MS
}

/** Which string the panel shows. Resolved to a localised resource in the UI so this file stays pure. */
enum class StatusId {
    HINT_IDLE, HINT_TAP, HINT_HOLD, PAUSED, CONFIRM_CANCEL, STALLED,
    TRANSCRIBING, TRANSCRIBING_PROGRESS, POLISHING, POLISHING_PROGRESS,
    INSERTED, UNDONE, UNDONE_KEPT, UNDO_CHANGED, UNDO_REFUSED, UNDO_UNCONFIRMED, CANCELLED_KEPT, CANCELLED, KEPT, PRIVATE_DISCARDED,
    BUSY_OVERLAY, BUSY_STUDIO, BUSY_MEETING, BUSY_PROCESSING,
    LOCKED, PASSWORD, NO_MIC_FIELD, MIC_NEEDED,
    /** The language's speech model is loading after the recording ended ([PanelUi.literal] holds the language code). */
    LOADING_LANGUAGE_MODEL,
    /** The take ran on another flow step ([PanelUi.flow] holds the parts) or came back to the first. */
    FLOW_SWITCHED, FLOW_BACK,
    /** The take failed and the controller gave no message. */
    ERROR_GENERIC,
    /** The take ended with no words to put into the field. */
    NOTHING_TO_INSERT,
    /** A new take was refused because a result that only the app holds is not finished ([TakeHold]). The panel's notice opens the Recorder. */
    FINISH_LAST_TAKE,
    /** Controller text (errors, cleanup warnings). Stays English like the overlay. */
    LITERAL,
}

enum class PanelMode { IDLE, LISTENING, WORKING, RESULT, BUSY, BLOCKED }
enum class MicAction {
    START, STOP, STOP_OTHER, ALLOW, DISABLED,
    /** A meeting is recording: the keyboard never ends it, a tap opens the Meeting screen instead. */
    OPEN_MEETING,
}

/** A result the keyboard shows after its own take ends. Cleared after [holdMs]. */
data class LocalNotice(val kind: PillKind, val status: StatusId, val literal: String = "", val holdMs: Long = 0, val flow: FlowNotice? = null, val session: String = "",
    /** The notice carries the Undo button (ADR-010 BW-008). */
    val undo: Boolean = false,
    /** The take's audio is kept in Notes: the panel says so under the message. Set only for a take that is not private. */
    val audioKept: Boolean = false,
    /** When the failure was a refused model on a speech step, the step's id for the in-memory app handoff. */
    val refusedStepId: String? = null)

data class PanelUi(
    val mode: PanelMode = PanelMode.IDLE,
    val status: StatusId = StatusId.HINT_IDLE,
    val literal: String = "",
    val flow: FlowNotice? = null,
    val index: Int = 0,
    val total: Int = 0,
    val mic: MicAction = MicAction.START,
    val icon: PillKind = PillKind.HIDDEN,
    val timer: String? = null,
    val level: Float = 0f,
    val spinner: Boolean = false,
    val showDiscard: Boolean = false,
    val privateBadge: Boolean = false,
    val openApp: String? = null,
    /** Say under the message that the audio is kept in Notes. */
    val audioKept: Boolean = false,
    val actionLabel: String? = null,
    /** Show the Undo button next to the inserted notice. */
    val undo: Boolean = false,
    val enter: EnterAction = EnterAction(EnterAction.Kind.KEY_EVENT),
    /** The device is locked: the phone only pill can turn privacy on but not off. */
    val keyguardLocked: Boolean = false,
    /** The language toggle, or null while the language pair is not active (the language chip is shown instead). */
    val toggle: ToggleUi? = null,
    val refusedStepId: String? = null,
)

internal data class PanelInput(
    val session: StudioState,
    val ownSession: String?,
    val field: FieldPolicy,
    val micGranted: Boolean,
    val keyguardLocked: Boolean,
    val notice: LocalNotice? = null,
    val cancelArmed: Boolean = false,
    val stalled: Boolean = false,
)

internal object KeyboardPanel {
    fun own(session: StudioState, ownSession: String?) =
        ownSession != null && session.sessionId == ownSession && session.source == "keyboard"

    fun map(i: PanelInput): PanelUi =
        mapCore(i).copy(keyguardLocked = i.keyguardLocked, toggle = LanguageToggleRules.toggle(i.session, i.keyguardLocked, own = own(i.session, i.ownSession), field = i.field))

    private fun mapCore(i: PanelInput): PanelUi {
        val s = i.session
        val own = own(s, i.ownSession)
        val privateBadge = i.field.incognito || s.privateResult
        val startable = !i.keyguardLocked && !i.field.password && !i.field.noMic
        val idleMic = when {
            !startable -> MicAction.DISABLED
            !i.micGranted -> MicAction.ALLOW
            else -> MicAction.START
        }
        val notice = i.notice
        if (notice != null && !(own && s.phase == StudioPhase.RECORDING)) {
            return PanelUi(PanelMode.RESULT, notice.status, notice.literal.take(90), flow = notice.flow, mic = idleMic, icon = notice.kind, privateBadge = privateBadge,
                openApp = if (notice.kind == PillKind.ERROR) "studio" else null, audioKept = notice.audioKept && notice.kind == PillKind.ERROR, undo = notice.undo,
                refusedStepId = notice.refusedStepId)
        }
        if (own && s.phase == StudioPhase.RECORDING) {
            return PanelUi(PanelMode.LISTENING,
                when { s.paused -> StatusId.PAUSED; s.locked -> StatusId.HINT_TAP; else -> StatusId.HINT_HOLD },
                mic = MicAction.STOP, timer = recordingTime(s.durationMs), level = s.level, showDiscard = true, privateBadge = privateBadge)
        }
        if (own && s.phase == StudioPhase.PROCESSING) {
            val p = OverlayPill.progress(s)
            val status = when {
                i.cancelArmed -> StatusId.CONFIRM_CANCEL
                i.stalled -> StatusId.STALLED
                s.loadingLanguage != null -> StatusId.LOADING_LANGUAGE_MODEL
                p.cleaning -> if (p.index > 0) StatusId.POLISHING_PROGRESS else StatusId.POLISHING
                else -> if (p.index > 0) StatusId.TRANSCRIBING_PROGRESS else StatusId.TRANSCRIBING
            }
            return PanelUi(PanelMode.WORKING, status, literal = if (status == StatusId.LOADING_LANGUAGE_MODEL) s.loadingLanguage.orEmpty() else "",
                index = p.index, total = p.total, mic = MicAction.DISABLED, spinner = true, privateBadge = privateBadge)
        }
        if (s.phase == StudioPhase.RECORDING && s.source == "meeting") {
            return PanelUi(PanelMode.BUSY, StatusId.BUSY_MEETING, mic = MicAction.OPEN_MEETING, timer = recordingTime(s.durationMs), level = s.level,
                openApp = Routes.MEETING)
        }
        if (s.phase == StudioPhase.RECORDING) {
            return PanelUi(PanelMode.BUSY, if (s.source == "overlay") StatusId.BUSY_OVERLAY else StatusId.BUSY_STUDIO,
                mic = MicAction.STOP_OTHER, timer = recordingTime(s.durationMs), level = s.level)
        }
        if (s.phase == StudioPhase.PROCESSING) {
            return PanelUi(PanelMode.BUSY, StatusId.BUSY_PROCESSING, mic = MicAction.DISABLED, spinner = true)
        }
        if (i.keyguardLocked) return PanelUi(PanelMode.BLOCKED, StatusId.LOCKED, mic = MicAction.DISABLED)
        if (i.field.password) return PanelUi(PanelMode.BLOCKED, StatusId.PASSWORD, mic = MicAction.DISABLED)
        if (i.field.noMic) return PanelUi(PanelMode.BLOCKED, StatusId.NO_MIC_FIELD, mic = MicAction.DISABLED)
        if (!i.micGranted) return PanelUi(PanelMode.BLOCKED, StatusId.MIC_NEEDED, mic = MicAction.ALLOW)
        return PanelUi(PanelMode.IDLE, StatusId.HINT_IDLE, mic = MicAction.START, privateBadge = privateBadge)
    }
}

/** Identity of the field a take started in. A result is only inserted when this still matches. */
data class EditorTarget(val generation: Long, val packageName: String?, val fieldId: Int, val inputType: Int, val autofill: android.view.autofill.AutofillId? = null)
