package dev.sudharsana.babbleflow

import android.text.InputType
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.sudharsana.babbleflow.ui.MicOrbState

class DictationOverlayService : AccessibilityService() {

    companion object {
        private val HTTP_STATUS = Regex("HTTP (\\d+)")
        var instance: DictationOverlayService? = null
        private const val TAG = "BabbleScribe"
        private const val MAX_SET_TEXT = 99_999
        private const val MASTER_KEY = "service_master_enabled"
        private const val MARGIN_DP = 8
        /** Above this system font scale the HUD shows the language code instead of its name. */
        private const val LARGE_FONT_SCALE = 1.3f

        private const val ALPHA_ACTIVE = 1.0f
        private const val ALPHA_FADE_MS = 150L
        private const val FADE_OUT_MS = 140L

        // How often we re-check the focused node as a failsafe, in case an
        // app never fires a focus-related accessibility event at all.
        private const val FOCUS_POLL_MS = 500L

        // A focus/keyboard change must hold this long before the overlay shows or hides.
        private const val OVERLAY_DEBOUNCE_MS = 300L

        /** The error chip: an icon and "Tap for options". */
        private const val CHIP_WIDTH_DP = 168
        /** The most lines a floating mic message may take before it is cut. */
        internal const val PILL_MAX_LINES = 4
        private const val PANEL_WIDTH_DP = 300
        /** Never focusable, so the keyboard and the field behind keep working; an outside touch closes the panel and still reaches the app. */
        internal const val ERROR_PANEL_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        /** A tap on the chip while the panel is open arrives as an outside touch first; do not reopen what that just closed. */
        private const val PANEL_REOPEN_GUARD_MS = 600L

        /** The channel of the foreground notification this service used to post. Deleted on connect for installs that still have it. */
        internal const val LEGACY_CHANNEL_ID = "dictation_overlay"

        /**
         * The one rule for a floating mic take that a turned off screen must end: it is recording, and it is this surface's own take. The screen off stop and
         * the keep screen on flag both read it, so the two can never disagree about which take is the floating mic's own. The screen is held on while a
         * screen off would end the take, and for at most [SilenceStop.IDLE_CAP_MS] since the take began or the person last touched the floating mic.
         */
        internal fun endsOnScreenOff(session: StudioState): Boolean = session.phase == StudioPhase.RECORDING && session.source == "overlay"

        private const val NO_DEADLINE = Long.MIN_VALUE

        /** The longest a floating mic error chip keeps the bubble on screen after the keyboard closed, counted from when the error appeared. */
        internal const val ERROR_KEEP_MS = 60_000L
    }

    // Colours and fonts from the shared tokens; rebuilt whenever the overlay is (re)created.
    private var styleCache: OverlayStyle? = null
    private val style: OverlayStyle get() = styleCache ?: OverlayStyle(this).also { styleCache = it }

    private val sessionScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var ownAppActive=false
    private var activeApplicationPackage:String?=null
    private var deliveredSession=""
    private enum class State { IDLE, RECORDING, TRANSCRIBING }

    private class BubbleOverlay(context: Context) : FrameLayout(context) {
        /** Called for every touch event that reaches the floating mic's window, on the HUD buttons and the drag alike, before any child sees it. */
        var onTouched: (() -> Unit)? = null
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            onTouched?.invoke()
            return super.dispatchTouchEvent(ev)
        }
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private class WaveformVisualizerView(context: Context, private val barColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val bars = 14
        private val heights = FloatArray(bars) { 0.15f }
        private val targetHeights = FloatArray(bars) { 0.15f }
        private var lastLevel = 0f
        private var phase = 0f
        private val dp = resources.displayMetrics.density

        fun setLevel(level: Float) {
            lastLevel = maxOf(level, lastLevel * 0.8f)
            phase += 0.25f
            for (i in 0 until bars) {
                val factor = 0.2f + 0.8f * kotlin.math.abs(kotlin.math.sin(i * 0.75f + phase)).toFloat()
                targetHeights[i] = (lastLevel * factor).coerceIn(0.12f, 1.0f)
            }
            postInvalidateOnAnimation()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0 || h <= 0) return
            val barWidth = 3f * dp
            val gap = (w - (bars * barWidth)) / (bars + 1).coerceAtLeast(1)
            paint.color = barColor
            var needAnim = false
            for (i in 0 until bars) {
                heights[i] += (targetHeights[i] - heights[i]) * 0.35f
                if (kotlin.math.abs(targetHeights[i] - heights[i]) > 0.01f) needAnim = true
                val barH = maxOf(4f * dp, h * heights[i])
                val left = gap + i * (barWidth + gap)
                val top = (h - barH) / 2f
                canvas.drawRoundRect(left, top, left + barWidth, top + barH, barWidth / 2f, barWidth / 2f, paint)
            }
            if (needAnim) postInvalidateOnAnimation()
        }
    }

    @Volatile private var state = State.IDLE
    private var overlayView: FrameLayout? = null
    private var overlayShown = false

    private var compactContainer: FrameLayout? = null
    private var phoneOnlyJob: kotlinx.coroutines.Job? = null
    private var expandedContainer: LinearLayout? = null
    private var waveformView: WaveformVisualizerView? = null
    private var levelRing: LevelRingView? = null
    private var cancelButton: ImageView? = null
    private var lastRecordingLook: Boolean? = null
    private var lastSessionId: String? = null
    /** The HUD cancel needs a second tap within [OverlayPill.CONFIRM_MS], like cancelling a take that is processing. */
    private var hudCancelArmed = false
    private val disarmHudCancel = Runnable { setHudCancelArmed(false) }
    private var timerView: TextView? = null
    // The language toggle's label (design language-toggle D6, amended 2026-11-23): a chip on the idle bubble and the name in the recording HUD. Both flip the pair when tapped. Controller state only.
    private var languageChip: TextView? = null
    private var languageHud: TextView? = null
    private var flipActionId: Int = -1
    private var flipDownInZone = false
    private var flipTargetKey: String? = null
    private var isExpanded = false
    private var overlayAnimator: ValueAnimator? = null

    // Compact progress pill shown after Stop (and for the result), instead of the expanded HUD.
    private var pillContainer: LinearLayout? = null
    private var pillIcon: ImageView? = null
    private var pillText: TextView? = null
    private var pill = PillState()
    private var pillShowing = false
    private var touching = false
    private var cancelArmed = false
    private var stalled = false
    private var commandRunning = false
    /** The running voice command request. Released when the overlay returns to idle or the service goes away. */
    internal val commandRun = CommandRun({ handler.post(it) }) { goIdle() }
    // Recovery panel for a floating mic error: its own window so the keyboard and the field keep focus.
    private var errorPanel: View? = null
    private var screenOffRegistered = false
    private val screenOff = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            hideErrorPanel(); dropUndo(); stopOwnTakeOnScreenOff()
            // A dark screen hides the bubble at once, whatever the keyguard has caught up with, see [wantsOverlay]. The keyguard decides again at wake.
            updateOverlayVisibility(ownTiming = true)
        }
    }
    /**
     * Recording never continues unseen: when the screen turns off, a floating mic take ends through the pill's own stop, so the audio is processed and
     * the words are kept (never cancelled), as the voice keyboard does when its panel hides. A take from another source (meeting, Recorder, keyboard)
     * is not ours to end. A result that arrives unseen is not pasted, see the collector in onServiceConnected.
     */
    internal fun stopOwnTakeOnScreenOff() {
        val s = RecordingRuntime.peek()?.state?.value ?: return
        if (endsOnScreenOff(s)) stopAndTranscribe()
    }
    /**
     * A monotonic clock for the keep screen on hold, so a wall clock change never extends or cuts it. Tests replace it, as they do [StudioController.elapsed]
     * for the silence stop.
     */
    internal var elapsed: () -> Long = { SystemClock.elapsedRealtime() }
    /** The session the hold is counted for, and when it began or when the person last touched the floating mic during it ([elapsed] time). */
    private var holdSession: String? = null
    private var holdTouchedAt = 0L
    /** The [elapsed] time the pending [holdExpiry] is set for, or [NO_DEADLINE] when none is pending. */
    private var holdDeadline = NO_DEADLINE
    /** The hold ran out, or was moved by a touch: decide the bit again from the live session. Never stops the take. */
    private val holdExpiry = Runnable {
        holdDeadline = NO_DEADLINE
        RecordingRuntime.peek()?.state?.value?.let { syncKeepScreenOn(it) }
    }
    /**
     * The person touched the floating mic (a HUD button, the drag, a tap), so the hold counts [SilenceStop.IDLE_CAP_MS] from now. One helper for every
     * touch. It only stores a time: the pending [holdExpiry] fires at the old deadline and sets itself again for the new one, so a drag costs no scheduling while the hold is running.
     */
    private fun noteTouch() {
        holdTouchedAt = elapsed()
        // The hold had run out: a touch brings it back for another full count, without waiting for the next state change (a paused take emits none).
        if (holdDeadline == NO_DEADLINE) RecordingRuntime.peek()?.state?.value?.takeIf { endsOnScreenOff(it) }?.let { syncKeepScreenOn(it) }
    }
    /**
     * Holds the screen on while a screen off would end the take, so that a take longer than the screen timeout is not cut
     * short, for at most [SilenceStop.IDLE_CAP_MS] since the take began or the person last touched the floating mic, the rule the app uses for a take nobody
     * touches. When that time is up only the bit is cleared, by one delayed call ([holdExpiry]); the take itself is not stopped. The screen then times out as
     * usual and the screen off stop ends the take with its words kept. Derived from the shared session in the state collector, and once more when the window
     * is built, never at a start or a stop: every way out of a take (Stop, Cancel, an error, the screen off stop) changes the session, so none can leave the
     * flag set or the call pending. It touches only this one bit of the window flags and asks the window manager for a layout pass only when the bit changes.
     * The flag counts only while the window is visible, and it stays visible for the whole take even when the keyboard closes, see [wantsOverlay].
     */
    private fun syncKeepScreenOn(session: StudioState) {
        val own = endsOnScreenOff(session)
        if (!own) cancelHold()
        val params = layoutParams ?: return
        val view = overlayView ?: return
        var want = false
        if (own) {
            // A new take starts its own count; a window rebuilt during the same take keeps it.
            if (holdSession != session.sessionId) { holdSession = session.sessionId; holdTouchedAt = elapsed() }
            val deadline = holdTouchedAt + SilenceStop.IDLE_CAP_MS
            want = elapsed() < deadline
            if (want && deadline != holdDeadline) {
                handler.removeCallbacks(holdExpiry)
                handler.postDelayed(holdExpiry, deadline - elapsed())
                holdDeadline = deadline
            }
        }
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if ((params.flags and flag != 0) == want) return
        params.flags = if (want) params.flags or flag else params.flags and flag.inv()
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, params) } catch (e: Exception) { Log.e(TAG, "keep screen on update failed", e) } // language-neutral-ok: log line, never shown
    }
    /** The take is no longer the floating mic's own recording, or the window is gone: no call may stay pending and the next take counts afresh. */
    private fun cancelHold() {
        handler.removeCallbacks(holdExpiry)
        holdDeadline = NO_DEADLINE
        holdSession = null
    }
    private fun keyguardLocked() = (getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
    /**
     * Nobody is looking at the phone: the keyguard is up, or the screen is off (the keyguard may only engage after a delay, or the phone may have no
     * lock screen). A result is not delivered then, see the collector in onServiceConnected.
     */
    private fun unseen() = keyguardLocked() || getSystemService(android.os.PowerManager::class.java)?.isInteractive == false
    private var panelClosedByOutsideAt = -PANEL_REOPEN_GUARD_MS
    private var progressKey = ""
    private var terminalKey = ""
    private val pillDismiss = Runnable { val next = pill.then; if (next != null) applyPill(next) else { pill = PillState(); hidePill() } }
    private val disarmCancel = Runnable { cancelArmed = false; if (pill.kind == PillKind.PROGRESS) renderPill() }
    private val stallWatchdog = Runnable {
        if (pill.kind == PillKind.PROGRESS && !commandRunning) { stalled = true; renderPill() }
    }

    /** The recorder's own time for the take, so a re-expand never shows 0:00 and a pause shows "Paused" with the time kept. */
    private var lastPaused = false

    private fun hudTimerText(): String {
        val take = RecordingRuntime.get(this).state.value
        val time = recordingTime(take.durationMs)
        return if (take.paused) getString(R.string.overlay_hud_paused, time) else time
    }

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (state == State.RECORDING) {
                timerView?.text = hudTimerText()
                if (!RecordingRuntime.get(this@DictationOverlayService).state.value.paused) handler.postDelayed(this, 500)
            }
        }
    }

    // Show only for a visible software keyboard. Editor focus and input connections
    // often survive keyboard dismissal, so neither is a visibility signal.
    private var imeVisibleSignal = false
    private var button: ImageView? = null
    private var spinner: ProgressBar? = null
    private var feedbackView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var feedbackLayoutParams: WindowManager.LayoutParams? = null
    private var recordingTarget: AccessibilityNodeInfo? = null
    // Undo for the last insertion (ADR-010 BW-008). Memory only; see OverlayUndo.
    private val overlayUndo = OverlayUndo { SystemClock.elapsedRealtime() }
    /** Counts the fields a take started in, so a token can never act on a later field. */
    private var targetGeneration = 0L
    private var undoPanel: View? = null
    private var lastInsertion: PreparedInsertion? = null
    private class PreparedInsertion(val expectation: Expectation, val node: UndoNode, val windowId: Int, val generation: Long)
    private val undoExpire = Runnable { if (overlayUndo.expireIfDue()) undoExpired() }
    /** The focused input node. A property so a test can stand in for a live window. */
    private var focusProvider: () -> AccessibilityNodeInfo? = {
        rootInActiveWindow?.let { root -> try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } finally { root.recycle() } }
    }
    private var undoEnv: UndoEnv = object : UndoEnv {
        override fun activeWindowId(): Int? = rootInActiveWindow?.let { root -> try { root.windowId } finally { root.recycle() } }
        override fun focusedInput(): UndoNode? = focusProvider()?.let { AccessibilityUndoNode(it) }
    }
    /** Undo reads the field just before and after each paste, a use the user must have agreed to (disclosure version 2). Until then nothing extra is read. */
    internal fun undoAllowed() = AccessibilityDisclosure.acceptedVersion(this) >= AccessibilityDisclosure.VERSION
    private data class SessionProviders(val text:CleanupProviderConfig,val textKey:String,val commands:Boolean,val usage:UsageIdentity?=null,val profile:ProviderProfile?=null,
        /** The paired server and its token, when no writing connection is chosen and a server is paired. Voice commands go there. */
        val paired:Pair<ServerConfig,String>?=null) {
        /** [PairedForgets.mark] as it was before [paired] was read. */
        var since:Long=PairedForgets.mark()
    }
    private var sessionProviders:SessionProviders?=null
    private val handler = Handler(Looper.getMainLooper())
    private val hideFeedback = Runnable {
        feedbackView?.animate()?.alpha(0f)?.setDuration(180)?.withEndAction {
            feedbackView?.visibility = View.GONE
            setFeedbackTouchable(false)
        }?.start()
    }
    /**
     * The failsafe poll. While the master switch is off the overlay never shows, so a cycle that finds it off is the last: it still runs once, so a pending undo
     * is dropped, and then it does not post itself again. [rearmFocusPoller] starts it again when the switch changes.
     */
    private val focusPoller = object : Runnable {
        override fun run() {
            refreshKeyboardSignal()
            reconcilePill()
            checkUndoStillHere()
            restyleIfDue()
            if (masterEnabled()) handler.postDelayed(this, FOCUS_POLL_MS)
        }
    }

    /** Starts the poll again after the master switch changed. One pending call at most. */
    private fun rearmFocusPoller() {
        handler.removeCallbacks(focusPoller)
        handler.postDelayed(focusPoller, FOCUS_POLL_MS)
    }

    private val dp get() = resources.displayMetrics.density
    private val screenW get() = resources.displayMetrics.widthPixels
    private val screenH get() = resources.displayMetrics.heightPixels

    /** Whether the style the overlay was built with was dark. Compared with [wantsDark] to see that a rebuild is due. */
    private var styleDark: Boolean? = null
    private val wantsDark get() = AppearanceMode.isDark(this, AppearanceMode.read(this))

    /**
     * The overlay reads its colours when built, so a light or dark switch (the phone's, or the in app Appearance choice) rebuilds it, but only while
     * it is idle with no pill: removing the window during a take is the dangerous path. A switch that arrives while busy is not forgotten:
     * the focus poller asks again, so the rebuild lands once the overlay is idle.
     */
    private fun restyleIfDue() {
        if (overlayView == null || styleDark == null || wantsDark == styleDark) return
        if (state != State.IDLE || pill.kind != PillKind.HIDDEN || touching || isExpanded) return
        try { removeOverlay(); overlayShown = false; showOverlay(); applyOverlayVisibility() }
        catch (e: Exception) { Log.e(TAG, "Overlay restyle failed", e) } // language-neutral-ok: log line, never shown
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.post { restyleIfDue(); repositionIfScreenChanged() }
    }

    /** The screen size the bubble was last placed for. Its window is in absolute pixels, so a rotation or an unfold needs it placed again. */
    private var placedScreen = 0 to 0
    /** The screen changed while the window could not be moved (a HUD, a pill, a finger on it): place it when the window is next a bubble. */
    private var repositionDue = false

    private fun repositionIfScreenChanged() {
        val size = screenW to screenH
        if (size == placedScreen) return
        placedScreen = size
        repositionDue = true
        applyDueReposition()
    }

    /** Only while the window is the bubble itself: [refreshPosition] takes the window's width for the bubble's size. */
    private fun applyDueReposition() {
        if (!repositionDue || isExpanded || pillShowing || touching || overlayAnimator?.isRunning == true) return
        repositionDue = false
        refreshPosition()
    }

    /** The appearance choice rebuilds the overlay when idle. The master switch restarts the poll, whoever wrote it, so a switch turned on without a call to [refreshMasterEnabled] cannot leave it stopped. */
    private val appearanceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppearanceMode.KEY) handler.post { restyleIfDue() }
        if (key == MASTER_KEY) handler.post { rearmFocusPoller() }
    }

    override fun onServiceConnected() {
        // Before anything below asks whether an error keeps the bubble: this connection has not seen an emission yet, so an error already pending is not new.
        firstEmission=true
        hapticOrb=MicOrbState.READY
        errorKey=""
        appPrefs().registerOnSharedPreferenceChangeListener(appearanceListener)
        instance = this
        try {showOverlay()}catch(e:Exception) {
            Log.e(TAG,"Could not create floating microphone",e) // language-neutral-ok: log line, never shown
            toast(getString(R.string.overlay_toast_show_failed,getString(R.string.routes_title_setup),getString(R.string.l10n_su_refresh_kbd)))
        }
        removeLegacyChannel()
        updateOverlayVisibility()
        // A panel must not sit over the lock screen.
        if (!screenOffRegistered) {
            androidx.core.content.ContextCompat.registerReceiver(this, screenOff, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            screenOffRegistered = true
        }
        handler.post(focusPoller)
        collectAudioLevel()
        lastVisibilityKey=null
        sessionScope.launch {
            RecordingRuntime.get(this@DictationOverlayService).state.collect {session->
              try {
                trackOwnError(session)      // memory only and cannot throw, and before anything that can: the clock starts where the error appears, whatever the bubble shows
                val firstOfConnection=firstEmission
                firstEmission=false         // straight after, so a step below that throws on the first emission cannot make a later real error look like one that was pending
                syncKeepScreenOn(session)   // first of the steps that can throw, so a later step that throws cannot leave the screen held on
                state=when(session.phase) {StudioPhase.RECORDING->State.RECORDING;StudioPhase.PROCESSING->State.TRANSCRIBING;else->State.IDLE}
                hapticStep(overlayHapticOrb(session.source,session.phase),silent=firstOfConnection)
                // Only on a change: the look resets the level ring, and level ticks arrive on every emission.
                // A paused take keeps its HUD (with "Paused" and the time kept), so resuming never rebuilds it or restarts the timer.
                val look=state==State.RECORDING
                if(session.sessionId!=lastSessionId) {lastSessionId=session.sessionId;setHudCancelArmed(false)}
                if(look!=lastRecordingLook)applyLook(look)
                // A pause or resume ends a pending confirm tap on Cancel, and starts or stops the HUD clock (a paused clock has nothing to change).
                if(session.paused!=lastPaused) {
                    lastPaused=session.paused
                    setHudCancelArmed(false)
                    handler.removeCallbacks(timerRunnable);handler.post(timerRunnable)
                }
                showLanguageLabel(session)
                // Level ticks arrive on every emission and cannot change whether the overlay shows: skip the window and keyguard reads for them.
                val visibilityKey=VisibilityKey(session.phase,session.source,session.paused,session.sessionId)
                if(visibilityKey!=lastVisibilityKey) {updateOverlayVisibility();lastVisibilityKey=visibilityKey}
                var done:PillDone?=null
                if(session.phase==StudioPhase.READY && session.source=="overlay" && deliveredSession!=session.sessionId) {
                    deliveredSession=session.sessionId
                    // Unseen (keyguard up, or screen off): nothing is pasted and no command runs. A saved take has its words in Notes and the "Transcript
                    // ready" notice opens them, so its pending copy is dropped. An unsaved take is put on the clipboard at once, the same sensitive write
                    // used when the app cannot paste, and its pending copy is marked done so the app does not copy it a second time.
                    val locked=unseen()
                    if(locked) {
                        val held=RecordingRuntime.get(this@DictationOverlayService)
                        val words=held.consumeClipboardText()
                        if(words!=null && session.entryId==null)held.clipboardFinished(copyToClipboard(sanitizeInsertedText(words)))
                    }
                    // A polishing notice reaches the person once, on the pill (OverlayPill.forSession), never as a toast as well.
                    val controller=RecordingRuntime.get(this@DictationOverlayService)
                    if(!locked && !AppVisibility.isVisible)controller.consumeClipboardText()?.let {text->
                        // The words as recognised, before polishing: only they can make a command.
                        val said=session.text?.let {it.heard ?: it.original}.orEmpty()
                        val command=CommandProcessor.detect(said,text,session.commandPhrase.orEmpty(),fillerLanguage(session.text?.language))
                        if(sessionProviders?.commands==true && session.commandPhrase!=null && originalTargetValid() && command!=null) {
                            state=State.TRANSCRIBING;commandRunning=true;applyPill(OverlayPill.command(pillWords))
                            val privateTake=session.privateResult
                            // A pure instruction consumed the whole take. With dictated words before the command the take is handled only once the answer was really placed.
                            val takeId=session.sessionId
                            val content=command.content
                            if(content==null) {handleVoiceCommand(command.instruction,privateTake=privateTake);controller.commandHandled(takeId)}
                            else runVoiceCommand(command.instruction,content,privateTake) {placed->controller.commandPlaced(takeId,placed)}
                        } else {val placed=placeText(text,feedback=null,arm=true);done=when(placed) {Placement.INSERTED->PillDone.INSERTED;Placement.CLIPBOARD->PillDone.NOT_INSERTED;Placement.NONE->PillDone.COPY_FAILED};if(done==PillDone.INSERTED)hapticStep(MicOrbState.INSERTED);controller.clipboardFinished(placed.reached)}
                    }
                }
                updatePill(session,done)
                offerUndo(session,done)
                setOpacity(state!=State.IDLE || pill.kind!=PillKind.HIDDEN)
              } catch(e:Exception) {
                Log.e(TAG,"Overlay state update failed",e) // language-neutral-ok: log line, never shown
                recoverFromStateFailure()
              }
            }
        }
    }

    /**
     * The orb state the last haptic cue was worked out for. A cue fires on a change of it only ([hapticCueFor] gives none for the same state), so a state the
     * collector sees twice vibrates once, an error that stays pending never vibrates again when the bubble returns with the next open keyboard, and a take from
     * another surface (it maps to READY, see [overlayHapticOrb]) vibrates never. Memory only.
     */
    private var hapticOrb=MicOrbState.READY
    /**
     * Moves the haptic orb to [next] and performs the cue for the move on the bubble's own view, with the default flags, so the phone's touch feedback setting
     * decides. [silent] only records the state: the first emission of a connection is a state that was already there, not an event. An error is buzzed only
     * while the bubble is wanted on screen ([wantsOverlay]): not with the screen off, the phone locked, BabbleScribe in front (its own screen already plays the
     * error cue) or the voice keyboard showing, because nobody sees this bubble then and a hidden view still vibrates. The state is recorded either way, so the
     * error does not buzz later when the bubble returns. No disk, network or window manager read unless a cue is due.
     */
    private fun hapticStep(next:MicOrbState,silent:Boolean=false) {
        val cue=hapticCueFor(hapticOrb,next)
        hapticOrb=next
        if(silent || cue==null)return
        if(cue==HapticCue.ERROR && !wantsOverlay())return
        overlayView?.performHapticFeedback(cue.constant)
    }

    private val NO_LEVEL=-1f
    /** Feeds the live level to the level ring and waveform. A separate narrow flow: the main collector above does far more per emission. */
    private fun collectAudioLevel() {
        sessionScope.launch {
            RecordingRuntime.get(this@DictationOverlayService).state
                .map {if(it.phase==StudioPhase.RECORDING && !it.paused)it.level else NO_LEVEL}
                .distinctUntilChanged()
                .collect {level->
                    // Not recording, or paused: settle the visuals instead of leaving them frozen mid-wave.
                    if(level>=0f)onAudioLevel(level) else {waveformView?.setLevel(0f);levelRing?.reset()}
                }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Never let a bad event (or a bug in our own handling of it) crash
        // the whole app process -- an uncaught exception here previously
        // could take the service down entirely, requiring the user to clear
        // app storage and re-grant the accessibility permission.
        try {
            refreshKeyboardSignal()
            checkUndoStillHere()
        } catch (e: Exception) {
            Log.e(TAG, "onAccessibilityEvent handling failed", e) // language-neutral-ok: log line, never shown
        }
    }

    // Not a teardown: any app can ask for it, so it must not touch a running command.
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        runCatching { appPrefs().unregisterOnSharedPreferenceChangeListener(appearanceListener) }
        dropUndo()
        commandRun.release()
        handler.removeCallbacksAndMessages(null)      // a posted command result must not land after teardown
        if (screenOffRegistered) { runCatching { unregisterReceiver(screenOff) }; screenOffRegistered = false }
        sessionScope.cancel()
        sessionProviders=null
        state = State.IDLE
        isExpanded = false
        handler.removeCallbacks(timerRunnable)
        handler.removeCallbacks(pillDismiss);handler.removeCallbacks(disarmCancel);handler.removeCallbacks(stallWatchdog)
        overlayAnimator?.cancel()
        recordingTarget?.recycle()
        recordingTarget = null
        handler.removeCallbacks(overlayVisibilityDebounce)
        handler.removeCallbacks(focusPoller)
        removeOverlay()
        super.onDestroy()
    }

    /** The service is no longer a foreground service (ADR-007 section 2); drop the channel its notification lived in. */
    private fun removeLegacyChannel() {
        try {
            getSystemService(NotificationManager::class.java).deleteNotificationChannel(LEGACY_CHANNEL_ID)
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete the legacy notification channel", e) // language-neutral-ok: log line, never shown
        }
    }

    val isDictationBusy: Boolean get() = state != State.IDLE

    // --- Keyboard-triggered overlay visibility ---

    private fun refreshKeyboardSignal() {
        try {
            val root = rootInActiveWindow
            val activePackage=windows?.firstOrNull {it.type==AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive}?.root?.let {node->
                try {node.packageName?.toString()} finally {node.recycle()}
            } ?: root?.packageName?.toString()
            if(activePackage!=null && activePackage!="com.android.systemui")ownAppActive=activePackage==packageName
            if(activePackage!=null && activePackage!=activeApplicationPackage) {
                activeApplicationPackage=activePackage;imeVisibleSignal=false
            }
            root?.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "refreshAccessibilityFocusSignal failed", e) // language-neutral-ok: log line, never shown
        } finally {
            updateOverlayVisibility(ownTiming=true)
        }
    }

    /** A focused editor/input connection can remain active after Back closes the keyboard.
     * Visible IME windows are authoritative; actual overlay insets are a fallback when trees are unavailable. */
    private fun keyboardVisible():Boolean {
        val currentWindows=runCatching {windows}.getOrNull()
        val imeWindow=currentWindows?.any {it.type==AccessibilityWindowInfo.TYPE_INPUT_METHOD}==true
        if(currentWindows?.any {it.type==AccessibilityWindowInfo.TYPE_APPLICATION}==true)return imeWindow
        val insets=overlayView?.rootWindowInsets
        return imeWindow || (insets?.isVisible(WindowInsets.Type.ime()) ?: imeVisibleSignal)
    }

    /** Fed by the overlay view's WindowInsets listener -- catches apps whose
     * custom composers (WhatsApp, Telegram, ...) never fire accessibility
     * focus events at all, since this signal comes from the window manager
     * rather than the foreground app's own accessibility tree. */
    private fun onKeyboardVisibilityChanged(visible: Boolean) {
        imeVisibleSignal = visible
        updateOverlayVisibility(ownTiming=true)
    }

    /**
     * The bubble shows while a keyboard is open in another app, and also, with the keyboard closed, for as long as the floating mic's own take needs it:
     * recording, processing, or an error chip waiting to be acted on ([ownTakeNeedsBubble]). The master switch, the keyguard, a dark screen, BabbleScribe
     * itself and the voice keyboard still hide it, whatever the take is doing. A hidden window holds no screen, so this is also what lets the keep screen on
     * hold apply to a take whose keyboard closed. A dark screen is checked as well as the keyguard because the keyguard may engage only after a delay, so
     * at the screen off stop the bubble must not wait for it.
     */
    private fun wantsOverlay(): Boolean =
        masterEnabled() && !AppVisibility.isVisible && !ownAppActive && !unseen() &&
            !VoiceKeyboardPresence.showing && (ownTakeNeedsBubble() || keyboardVisible())

    /** The floating mic's own error the timer below counts for ([errorClockKey]), and when it appeared ([elapsed] time). Written only by [trackOwnError]. */
    private var errorKey = ""
    private var errorSince = 0L
    /** True until the state collector has handled its first emission of this connection. Its own flag: the visibility gate's key stays null when that emission throws. */
    private var firstEmission = true
    /**
     * What one floating mic error is, for its minute: the session in the error state. A change of message alone (the app rewrites it to "removed from history"
     * when the note is deleted) is the same error, so it never restarts the minute. [OverlayPill.terminalKey] also keys on the message, for the pill, and is not used here.
     */
    private fun errorClockKey(s: StudioState) = "${s.sessionId}:${StudioPhase.ERROR}"
    /** Starts the minute of the error [key]. An error already pending when the service connected did not appear on this service's watch, so its time is counted as used. */
    private fun startErrorClock(key: String) {
        errorKey = key
        errorSince = if (firstEmission) elapsed() - ERROR_KEEP_MS else elapsed()
    }
    /**
     * Starts the clock of a floating mic error when the error appears, and clears it when the session is anything else. Runs on every emission of the state
     * collector, before the visibility checks, so the other conditions of [wantsOverlay] (the lock screen, BabbleScribe in front) cannot delay it: an error
     * that happened while the phone was locked has already used its time when the phone is unlocked. A Retry goes through PROCESSING, which clears the key,
     * so a second failure with the same message counts afresh, and so do the Retry action and a new floating mic start, which clear it. A new message on the same error does not. An error already pending when the service connected did not appear on this service's watch,
     * so its time is counted as used and it never brings the bubble back by itself. Memory only; it builds the key only while the phase is ERROR.
     */
    private fun trackOwnError(session: StudioState) {
        if (session.phase != StudioPhase.ERROR || session.source != "overlay") { errorKey = ""; return }
        val key = errorClockKey(session)
        if (key != errorKey) startErrorClock(key)
    }
    /**
     * True while the live session is a floating mic take that must stay on screen with the keyboard closed. A take from another source (keyboard, Recorder,
     * meeting) never counts. A finished result does not either: READY hides the bubble at once, as it always did. An error chip, which has no time out of its
     * own, keeps the bubble for at most [ERROR_KEEP_MS] since the error appeared ([trackOwnError]), so the bubble cannot stay over other apps for ever, and
     * for as long as its options panel is open, so the panel is not pulled away while the person reads it. The error itself stays pending (audio kept,
     * options on the chip) and the bubble returns with the next open keyboard. What ends it: Retry, Copy text, Open or Dismiss on the chip (Settings ends it
     * only when there is no take to keep), a new take, the time (found by the focus poll), the keyguard or a dark screen, BabbleScribe coming to the front, the voice keyboard, or the master switch.
     * Cheap, memory only: it runs on the focus poll too.
     */
    private fun ownTakeNeedsBubble(): Boolean {
        val s = RecordingRuntime.peek()?.state?.value ?: return false
        if (s.source != "overlay") return false
        return when (s.phase) {
            StudioPhase.RECORDING, StudioPhase.PROCESSING -> true
            StudioPhase.ERROR -> {
                // Normally the collector counted the error when it appeared. If it did not (a Retry that failed again before the collector saw it, so the state looked
                // unchanged to it), the clock starts here, so an error can never keep the bubble without a time limit.
                val key = errorClockKey(s)
                if (key != errorKey) startErrorClock(key)
                errorPanel != null || elapsed() - errorSince < ERROR_KEEP_MS
            }
            else -> false
        }
    }

    private var pendingOverlayVisibility:Boolean?=null
    /** What the state collector last ran [updateOverlayVisibility] for. Null until the first emission of a collector. */
    private data class VisibilityKey(val phase:StudioPhase,val source:String,val paused:Boolean,val sessionId:String)
    private var lastVisibilityKey:VisibilityKey?=null
    /** How many times the overlay's visibility was worked out (it reads the window manager and the keyguard), by any caller except the two that run on their own timing: the focus poll (every 500 ms) and the window insets listener. Read by tests. */
    @Volatile internal var visibilityChecks=0
    private fun updateOverlayVisibility(ownTiming:Boolean=false) {
        if(!ownTiming)visibilityChecks++
        val shouldShow=wantsOverlay()
        if(!shouldShow) {
            handler.removeCallbacks(overlayVisibilityDebounce);pendingOverlayVisibility=null;overlayShown=false
            hideErrorPanel();overlayView?.animate()?.cancel();overlayView?.visibility=View.INVISIBLE;setTouchable(false);return
        }
        if(shouldShow==overlayShown) {
            handler.removeCallbacks(overlayVisibilityDebounce);pendingOverlayVisibility=null
            if(shouldShow && (overlayView?.visibility!=View.VISIBLE || (overlayView?.alpha ?: 0f)<.1f ||
                (layoutParams?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE!=0))animateOverlayIn()
            return
        }
        // Audio level updates must not keep postponing an app-switch visibility change.
        if(pendingOverlayVisibility==shouldShow)return
        pendingOverlayVisibility=shouldShow
        handler.removeCallbacks(overlayVisibilityDebounce)
        handler.postDelayed(overlayVisibilityDebounce,OVERLAY_DEBOUNCE_MS)
    }
    private val overlayVisibilityDebounce=Runnable {pendingOverlayVisibility=null;applyOverlayVisibility()}

    private fun applyOverlayVisibility() {
        val shouldShow = wantsOverlay()
        if (shouldShow == overlayShown) return
        overlayShown = shouldShow
        if (shouldShow) animateOverlayIn() else animateOverlayOut()
    }

    private fun masterEnabled() = prefs().getBoolean(MASTER_KEY, true)

    /** Called from MainActivity when the "Background service" switch is
     * toggled, so an already-idle overlay hides/shows immediately instead
     * of waiting for the next focus event or poll tick. */
    fun refreshMasterEnabled() {
        // Settings calls on the main thread. Invalidate synchronously so an off/on
        // toggle cannot leave a response already posted by the old command valid.
        if (!masterEnabled() && commandRunning) goIdle()
        handler.post { refreshKeyboardSignal() }
        rearmFocusPoller()
    }

    /** Reattach a lost or off-screen window without changing Android's permission grant. */
    fun refreshFloatingMic() {
        handler.post {
            if(state!=State.IDLE) {toast(getString(R.string.overlay_toast_finish_first));return@post}
            try {
                removeOverlay();overlayShown=false;showOverlay();applyOverlayVisibility()
                if(pill.kind!=PillKind.HIDDEN)renderPill()
                toast(getString(R.string.overlay_toast_refreshed))
            } catch(e:Exception) {
                Log.e(TAG,"Floating microphone refresh failed",e) // language-neutral-ok: log line, never shown
                toast(getString(R.string.overlay_toast_refresh_failed))
            }
        }
    }

    /** Shows the overlay at its target alpha immediately. No fade-in: an
     * animation on a window the system hasn't drawn yet can stall at alpha 0. */
    private fun animateOverlayIn() {
        handler.post {
            val view = overlayView ?: return@post
            if(!wantsOverlay())return@post
            view.animate().cancel()
            view.visibility = View.VISIBLE
            setTouchable(true)
            // The lock state can have changed while the bubble was hidden: refresh how usable the flip looks.
            RecordingRuntime.get(this).state.value.let {updateFlipTargets(it,OverlayPill.languageLabel(it))}
            view.alpha = targetAlpha(state != State.IDLE)
        }
    }

    private fun animateOverlayOut() {
        handler.post {
            val view = overlayView ?: return@post
            if(wantsOverlay())return@post
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .setDuration(FADE_OUT_MS)
                .setInterpolator(AccelerateInterpolator())
                .withEndAction {
                    if(overlayView===view) {
                        if(wantsOverlay())animateOverlayIn()
                        else {view.visibility=View.INVISIBLE;setTouchable(false)}
                    }
                }
                .start()
        }
    }

    private fun setTouchable(touchable: Boolean) {
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val lp = layoutParams ?: return
            val view = overlayView ?: return
            val hadFlag = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0
            val wantFlag = !touchable
            if (hadFlag == wantFlag) return
            lp.flags = if (wantFlag) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            wm.updateViewLayout(view, lp)
        } catch (e: Exception) {
            Log.e(TAG, "setTouchable failed", e) // language-neutral-ok: log line, never shown
        }
    }

    fun refreshBubbleSize() {
        handler.post {
            try {
                val view = overlayView ?: return@post
                val lp = layoutParams ?: return@post
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val dimensions = BubbleSize.dimensions(currentBubbleSizePercent())
                val ringSize = (dimensions.ringDp * dp).toInt()
                val margin = (MARGIN_DP * dp).toInt()
                val width = if (isExpanded || pillShowing) lp.width else ringSize
                lp.width = width
                lp.height = ringSize
                lp.x = lp.x.coerceIn(margin, maxOf(margin, screenW - width - margin))
                lp.y = lp.y.coerceIn(margin, maxOf(margin, screenH - ringSize - margin))
                fitPillLines(ringSize)
                (button?.layoutParams as? FrameLayout.LayoutParams)?.let { buttonParams ->
                    val buttonSize = (dimensions.buttonDp * dp).toInt()
                    buttonParams.width = buttonSize
                    buttonParams.height = buttonSize
                    button?.layoutParams = buttonParams
                }
                val markPad = BubbleSize.markPaddingPx((dimensions.buttonDp * dp).toInt(), ringSize)
                button?.setPadding(markPad, markPad, markPad, markPad)
                // Rebuild the squircle so its corner radius follows the new size; leave the HUD and pill backgrounds alone.
                if (!isExpanded && !pillShowing) view.background = squircle(style.buttonFill, style.buttonFill, 0, ringSize)
                wm.updateViewLayout(view, lp)

                feedbackLayoutParams?.let { feedbackParams ->
                    positionFeedback(feedbackParams, lp)
                    feedbackView?.let { wm.updateViewLayout(it, feedbackParams) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "refreshBubbleSize failed", e) // language-neutral-ok: log line, never shown
            }
        }
    }

    /** The bubble's home position from the Settings slider and side switch. */
    private fun savedHomePosition(ringSize: Int): BubbleSize.Position = BubbleSize.positionFor(
        prefs().getInt(BubbleSize.POSITION_PERCENT_KEY, BubbleSize.DEFAULT_POSITION_PERCENT),
        prefs().getBoolean(BubbleSize.ON_LEFT_KEY, false),
        screenW, screenH, ringSize, (MARGIN_DP * dp).toInt()
    )

    /** Moves the bubble to its saved home position. */
    fun refreshPosition() {
        handler.post {
            try {
                val view = overlayView ?: return@post
                val lp = layoutParams ?: return@post
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                val position = savedHomePosition(lp.width)
                lp.x = position.x
                lp.y = position.y
                wm.updateViewLayout(view, lp)
                feedbackLayoutParams?.let { feedbackParams ->
                    positionFeedback(feedbackParams, lp)
                    feedbackView?.let { wm.updateViewLayout(it, feedbackParams) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "refreshPosition failed", e) // language-neutral-ok: log line, never shown
            }
        }
    }

    private fun currentBubbleSizePercent(): Int = BubbleSize.preferencePercent(
        try {
            prefs().getInt(BubbleSize.PREFERENCE_KEY, BubbleSize.DEFAULT_PERCENT)
        } catch (_: ClassCastException) {
            null
        }
    )

    // --- Overlay ---

    private fun showOverlay() {
        styleCache = OverlayStyle(this)
        styleDark = styleCache?.dark
        val style = style
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dimensions = BubbleSize.dimensions(currentBubbleSizePercent())
        val buttonSize = (dimensions.buttonDp * dp).toInt()
        val ringSize = (dimensions.ringDp * dp).toInt()
        val margin = (MARGIN_DP * dp).toInt()

        val ring = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(style.accent)
            visibility = View.GONE
        }
        val pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt(), (4 * dp).toInt())
            visibility = View.GONE
            addView(ring, LinearLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt()).apply {
                marginEnd = (8 * dp).toInt()
            })
            val icon = ImageView(this@DictationOverlayService).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams((18 * dp).toInt(), (18 * dp).toInt())
                    .apply { marginEnd = (8 * dp).toInt() }
            }
            pillIcon = icon
            addView(icon)
            val label = TextView(this@DictationOverlayService).apply {
                textSize = 14f
                typeface = style.medium
                setTextColor(style.ink)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            pillText = label
            fitPillLines(ringSize)
            addView(label)
        }
        pillContainer = pillRow

        val img = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = ColorStateList.valueOf(style.buttonMark)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val markPad = BubbleSize.markPaddingPx(buttonSize, ringSize)
            setPadding(markPad, markPad, markPad, markPad)
        }

        // A small lock while On this phone only is on, so the floating mic itself says nothing will leave the phone.
        val lockBadge = ImageView(this).apply {
            setImageResource(R.drawable.ic_lock)
            imageTintList = ColorStateList.valueOf(style.onAccent)
            background = circle(style.accent, style.accent, 0)
            val p = (2 * dp).toInt()
            setPadding(p, p, p, p)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = if (PhoneOnly.isOn(this@DictationOverlayService)) View.VISIBLE else View.GONE
        }
        val compact = FrameLayout(this).apply {
            addView(img, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.CENTER))
            addView(lockBadge, FrameLayout.LayoutParams((15 * dp).toInt(), (15 * dp).toInt(), Gravity.BOTTOM or Gravity.END))
            val chip = TextView(this@DictationOverlayService).apply {
                // In dp, not sp: the chip is a fixed size and a large system font must not clip or grow it.
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 8f)
                typeface = style.medium
                setTextColor(style.onAccent)
                background = circle(style.accent, style.accent, 0)
                gravity = Gravity.CENTER
                includeFontPadding = false
                val h = (3 * dp).toInt()
                setPadding(h, 0, h, 0)
                maxLines = 1
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            languageChip = chip
            addView(chip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, (13 * dp).toInt(), Gravity.BOTTOM or Gravity.START))
        }
        compactContainer = compact

        val hud = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            visibility = View.GONE

            // A plain recording-red dot says "live" without a second microphone glyph.
            val beacon = View(this@DictationOverlayService).apply {
                background = circle(style.recording, style.recording, 0)
                layoutParams = LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
                    marginStart = (6 * dp).toInt()
                    marginEnd = (10 * dp).toInt()
                }
            }
            addView(beacon)

            val timer = TextView(this@DictationOverlayService).apply {
                text = "0:00"
                setTextColor(style.ink)
                textSize = 14f
                typeface = style.medium
                fontFeatureSettings = OverlayStyle.TABULAR
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * dp).toInt()
                }
            }
            timerView = timer
            addView(timer)

            val language = TextView(this@DictationOverlayService).apply {
                setTextColor(style.muted)
                textSize = 12f
                typeface = style.medium
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = (56 * dp).toInt()
                visibility = View.GONE
                // A 48dp tall target around the name, as wide as the text plus padding so it takes no more of the HUD's tap to stop area than needed.
                // The negative vertical margins keep the HUD at its 40dp slot.
                gravity = Gravity.CENTER
                setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { flipLanguage() }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (48 * dp).toInt()).apply {
                    marginEnd = (2 * dp).toInt(); topMargin = (-4 * dp).toInt(); bottomMargin = (-4 * dp).toInt()
                }
            }
            languageHud = language
            addView(language)

            val visualizer = WaveformVisualizerView(this@DictationOverlayService, style.accent).apply {
                layoutParams = LinearLayout.LayoutParams(0, (26 * dp).toInt(), 1f).apply {
                    marginEnd = (6 * dp).toInt()
                }
            }
            waveformView = visualizer
            addView(visualizer)

            val cancelBtn = ImageView(this@DictationOverlayService).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(style.muted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.overlay_cd_cancel)
                // A 48dp touch target around the same 26dp glyph. The negative vertical margins keep the HUD at its old 40dp slot.
                val s = (48 * dp).toInt()
                val inset = (11 * dp).toInt()
                setPadding(inset, inset, inset, inset)
                layoutParams = LinearLayout.LayoutParams(s, s).apply {
                    marginEnd = (10 * dp).toInt()
                    topMargin = (-4 * dp).toInt()
                    bottomMargin = (-4 * dp).toInt()
                }
                setOnClickListener { onCancelTap() }
            }
            cancelButton = cancelBtn
            addView(cancelBtn)

            val stopBtn = ImageView(this@DictationOverlayService).apply {
                setImageResource(R.drawable.ic_stop)
                imageTintList = ColorStateList.valueOf(style.onAccent)
                background = circle(style.recording, style.recording, 0)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val p = (5 * dp).toInt()
                setPadding(p, p, p, p)
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.l10n_su_o_stop)
                val s = (32 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                setOnClickListener {
                    stopAndTranscribe()
                }
            }
            // A red level ring sits behind the stop button; the wrapper keeps the HUD height at the old 40dp.
            val ring = LevelRingView(this@DictationOverlayService, style.recording)
            levelRing = ring
            val wrapper = FrameLayout(this@DictationOverlayService).apply {
                addView(ring, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(stopBtn, FrameLayout.LayoutParams(stopBtn.layoutParams.width, stopBtn.layoutParams.height, Gravity.CENTER))
            }
            addView(wrapper, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()))

            setOnClickListener {
                stopAndTranscribe()
            }
        }
        expandedContainer = hud

        val overlay = BubbleOverlay(this).apply {
            background = squircle(style.buttonFill, style.buttonFill, 0, ringSize)
            addView(compact, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(hud, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(pillRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            contentDescription = baseDescription()
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
            setOnClickListener { onTap() }
            onTouched = { noteTouch() }
            phoneOnlyJob?.cancel()
            phoneOnlyJob = sessionScope.launch {
                PhoneOnly.state.collect { on ->
                    lockBadge.visibility = if (on) View.VISIBLE else View.GONE
                    contentDescription = baseDescription(on)
                }
            }
            alpha = 0f
            visibility = View.INVISIBLE
            setOnApplyWindowInsetsListener { _, insets ->
                try {
                    onKeyboardVisibilityChanged(insets.isVisible(WindowInsets.Type.ime()))
                } catch (e: Exception) {
                    Log.e(TAG, "IME insets check failed", e) // language-neutral-ok: log line, never shown
                }
                insets
            }
        }

        val params = WindowManager.LayoutParams(
            ringSize, ringSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val home = savedHomePosition(ringSize)
            x = home.x
            y = home.y
        }
        placedScreen = screenW to screenH
        repositionDue = false

        var startX = 0; var startY = 0
        var touchX = 0f; var touchY = 0f

        overlay.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    flipDownInZone = inFlipZone(v, ev)
                    startX = params.x; startY = params.y
                    touchX = ev.rawX; touchY = ev.rawY
                    touching = true
                    setOpacity(state != State.IDLE)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val position = BubbleSize.clampPosition(
                        startX + (ev.rawX - touchX).toInt(),
                        startY + (ev.rawY - touchY).toInt(),
                        screenW,
                        screenH,
                        params.width,
                        margin,
                        // The height, not the width: while a progress or error pill shows, the window is wider than it is tall, and the width would cap the height the bubble can reach.
                        params.height
                    )
                    params.x = position.x
                    params.y = position.y
                    wm.updateViewLayout(v, params)
                    feedbackLayoutParams?.let {
                        positionFeedback(it, params)
                        wm.updateViewLayout(feedbackView, it)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    setOpacity(state != State.IDLE)
                    applyDueReposition()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    touching = false
                    setOpacity(state != State.IDLE)
                    val moved = abs(ev.rawX - touchX) + abs(ev.rawY - touchY)
                    if (moved < BubbleSize.dimensions(currentBubbleSizePercent()).tapThresholdDp * dp) {
                        // A tap that started and ended on the chip corner flips the language; every other tap is the normal tap.
                        if (flipDownInZone && inFlipZone(v, ev)) flipLanguage() else v.performClick()
                    } else {
                        val onLeft = BubbleSize.snapsLeft(params.x, params.width, screenW)
                        params.x = BubbleSize.snappedX(params.x, params.width, screenW, margin)
                        params.y = BubbleSize.clampPosition(
                            params.x, params.y, screenW, screenH, params.width, margin, params.height
                        ).y
                        wm.updateViewLayout(v, params)
                        // The drag sticks: the same two settings the Settings slider and side switch write, so a rebuilt window (a theme change, Refresh
                        // keyboard mic) and a restart put the bubble back where it was left. Once, at the end of a drag; apply() writes off the main thread.
                        prefs().edit()
                            .putBoolean(BubbleSize.ON_LEFT_KEY, onLeft)
                            .putInt(BubbleSize.POSITION_PERCENT_KEY, BubbleSize.percentFor(params.y, screenH, (BubbleSize.dimensions(currentBubbleSizePercent()).ringDp * dp).toInt(), margin))
                            .apply()
                        feedbackLayoutParams?.let {
                            positionFeedback(it, params)
                            wm.updateViewLayout(feedbackView, it)
                        }
                    }
                    applyDueReposition()
                    true
                }
                else -> false
            }
        }

        val feedback = TextView(this).apply {
            textSize = 14f
            typeface = style.regular
            setTextColor(style.ink)
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            background = pill(style.surface, style.hairline, (1f * dp).toInt())
            alpha = 0f
            visibility = View.GONE
        }

        val feedbackParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        positionFeedback(feedbackParams, params)

        wm.addView(overlay, params)
        overlayView = overlay
        // A rebuilt overlay (a theme change, or "Show floating mic now") starts blank: show the label again from the current state.
        showLanguageLabel(RecordingRuntime.get(this).state.value)
        button = img
        spinner = ring
        layoutParams = params
        // A rebuilt overlay (a theme change, "Show floating mic now") has fresh flags: take the bit from the take that is running, if any.
        syncKeepScreenOn(RecordingRuntime.get(this).state.value)
        try {
            wm.addView(feedback, feedbackParams)
            feedbackView = feedback
            feedbackLayoutParams = feedbackParams
        } catch(e:Exception) {Log.w(TAG,"Floating microphone feedback window unavailable",e)} // language-neutral-ok: log line, never shown
    }

    private fun removeOverlay() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        // The call goes with the window; the count stays, so a window rebuilt during the same take does not give it a fresh 30 minutes.
        handler.removeCallbacks(holdExpiry); holdDeadline = NO_DEADLINE
        touching = false
        hideErrorPanel()
        overlayView?.let {
            it.animate().cancel()
            runCatching {wm.removeView(it)}
            overlayView = null
        }
        feedbackView?.let {
            runCatching {wm.removeView(it)}
            feedbackView = null
        }
        button = null
        languageChip = null
        languageHud = null
        flipTargetKey = null;flipActionId = -1
        levelRing = null
        cancelButton = null;hudCancelArmed = false;lastRecordingLook = null
        spinner = null
        pillContainer = null
        pillIcon = null
        pillText = null
        pillShowing = false
        styleCache = null
        layoutParams = null
        feedbackLayoutParams = null
    }

    // [ui] Outline colour/width are parameters now (recording uses a thin
    // soft-red outline); the defaults keep the original white hairline.
    private fun circle(color: Int, stroke: Int = style.hairline, strokePx: Int = 1) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        // 1 physical pixel, not 1dp -- a true hairline outline so the button
        // stays visible against any surface behind it, in every state.
        setStroke(strokePx, stroke)
    }

    /** Rounded-square twin of [circle] for the floating button; [sizePx] is the side the radius is derived from. */
    private fun squircle(color: Int, stroke: Int, strokePx: Int, sizePx: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = BubbleSize.cornerRadiusPx(sizePx)
        setColor(color)
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

    private fun pill(color: Int, stroke: Int = 0, strokePx: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 999 * dp
        setColor(color)
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

    private fun expandOverlay() {
        if (isExpanded) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = layoutParams ?: return
        val overlay = overlayView ?: return
        isExpanded = true
        params.height = (BubbleSize.dimensions(currentBubbleSizePercent()).ringDp * dp).toInt()
        timerView?.text = hudTimerText()
        handler.removeCallbacks(timerRunnable)
        handler.post(timerRunnable)

        val margin = (MARGIN_DP * dp).toInt()
        val targetWidth = (248 * dp).toInt().coerceAtMost(screenW - 2 * margin)

        if (params.x + targetWidth > screenW - margin) {
            params.x = maxOf(margin, screenW - targetWidth - margin)
        }

        compactContainer?.visibility = View.GONE
        expandedContainer?.visibility = View.VISIBLE
        overlay.background = pill(style.surface, style.hairline, (1f * dp).toInt())

        overlayAnimator?.cancel()
        overlayAnimator = ValueAnimator.ofInt(params.width, targetWidth).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                params.width = va.animatedValue as Int
                try { wm.updateViewLayout(overlay, params) } catch (_: Exception) {}
            }
            start()
        }
    }

    /** Test hook: shows [next] exactly as the live pill would. */
    internal fun previewPill(next: PillState) { handler.removeCallbacks(pillDismiss); applyPill(next); handler.removeCallbacks(pillDismiss) }

    /** Test hook: the expanded recording HUD with a fixed timer text and a voice level. */
    internal fun previewRecording(timer: String, level: Float) {
        state = State.RECORDING
        expandOverlay()
        handler.removeCallbacks(timerRunnable)
        timerView?.text = timer
        waveformView?.setLevel(level)
        levelRing?.setLevel(level)
    }

    private fun collapseOverlay() {
        if (!isExpanded && !pillShowing) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = layoutParams ?: return
        val overlay = overlayView ?: return
        isExpanded = false
        pillShowing = false
        params.height = (BubbleSize.dimensions(currentBubbleSizePercent()).ringDp * dp).toInt()
        pillContainer?.visibility = View.GONE
        overlay.contentDescription = baseDescription()
        handler.removeCallbacks(timerRunnable)

        val dimensions = BubbleSize.dimensions(currentBubbleSizePercent())
        val collapsedSize = (dimensions.ringDp * dp).toInt()
        val margin = (MARGIN_DP * dp).toInt()

        compactContainer?.visibility = View.VISIBLE
        expandedContainer?.visibility = View.GONE
        overlay.background = squircle(style.buttonFill, style.buttonFill, 0, collapsedSize)

        overlayAnimator?.cancel()
        overlayAnimator = ValueAnimator.ofInt(params.width, collapsedSize).apply {
            duration = 160
            interpolator = AccelerateInterpolator()
            addUpdateListener { va ->
                params.width = va.animatedValue as Int
                try { wm.updateViewLayout(overlay, params) } catch (_: Exception) {}
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // Also runs when the next take or pill cancels this animation: that one has placed its own, wider window.
                    if (isExpanded || pillShowing) return
                    // The saved side, not the side the window is on: the wide window was moved left to fit the screen.
                    val home = savedHomePosition(collapsedSize)
                    params.x = home.x
                    if (repositionDue) { params.y = home.y; repositionDue = false }
                    try { wm.updateViewLayout(overlay, params) } catch (_: Exception) {}
                }
            })
            start()
        }
    }

    /** [ui] Recording tints the button's icon soft red with a thin red
     * outline (and onAudioLevel makes the button follow your voice);
     * otherwise the original hairline. */
    private fun applyLook(recording: Boolean) {
        lastRecordingLook = recording
        // A confirm tap belongs to one take: it never carries over a change of look.
        setHudCancelArmed(false)
        setRecordingLook(recording)
    }

    private fun setRecordingLook(recording: Boolean) {
        handler.post {
            val b = button ?: return@post
            val buttonPx = (BubbleSize.dimensions(currentBubbleSizePercent()).buttonDp * dp).toInt()
            b.background = if (recording) squircle(style.buttonFill, style.recording, (1.5f * dp).toInt(), buttonPx) else null
            b.imageTintList = ColorStateList.valueOf(style.buttonMark)
            levelRing?.reset()
            b.animate().cancel()
            b.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            if (recording) expandOverlay() else if (pill.kind == PillKind.HIDDEN) collapseOverlay()
        }
    }

    // --- Error recovery panel ---

    /** Read fresh each time the panel opens or an action is taken: a field or a saved recording can change after the error. */
    private fun errorFacts(s: StudioState): ErrorFacts {
        val private = s.privateResult
        val kept = !private && s.sessionId.isNotBlank() && VoiceRecordingStore.get(this).listed(s.sessionId)
        return ErrorFacts(
            targetValid = originalTargetValid(), hasText = s.text?.text?.isNotBlank() == true,
            textSaved = s.entryId != null && !private, audioKept = kept, privateTake = private,
        )
    }

    private fun showErrorPanel() {
        val bubble = layoutParams ?: return
        val session = RecordingRuntime.get(this).state.value
        if (session.phase != StudioPhase.ERROR) return
        val refusedService = session.failure?.takeIf { it.modelHint }?.stepId?.let { refusedModelAction(this, it, Task.SPEECH)?.connection?.name }
        val error = OverlayErrors.classify(session, errorFacts(session), refusedService) { getString(it) }
        hideErrorPanel()
        val view = errorPanelView(error) { performErrorAction(it, session.sessionId, error) }
        val params = panelParams(view, bubble)
        view.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) { panelClosedByOutsideAt = SystemClock.uptimeMillis(); hideErrorPanel() }
            false
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(view, params)
            errorPanel = view
        } catch (e: Exception) {
            Log.w(TAG, "Error panel unavailable", e) // language-neutral-ok: log line, never shown
        }
    }

    /** Keep menus reachable on short screens and with large text. */
    private fun scrollablePanel(content: LinearLayout): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = content.background
        content.background = null
        accessibilityPaneTitle = content.accessibilityPaneTitle
        addView(android.widget.ScrollView(this@DictationOverlayService).apply {
            addView(content)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun fitPillLines(height: Int) {
        pillText?.let { label ->
            val metrics = label.paint.fontMetricsInt
            val line = (metrics.bottom - metrics.top).coerceAtLeast(1)
            label.maxLines = ((height - (8 * dp).toInt()) / line).coerceIn(1, 2)
        }
    }

    /** Where a panel sits next to the bubble. Not focusable: the keyboard and the text field behind keep working. A touch outside closes it and still reaches the app. */
    private fun panelParams(view: View, bubble: WindowManager.LayoutParams): WindowManager.LayoutParams {
        val margin = (MARGIN_DP * dp).toInt()
        val width = (PANEL_WIDTH_DP * dp).toInt().coerceAtMost(screenW - 2 * margin)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((screenH - 2 * margin).coerceAtLeast(1), View.MeasureSpec.AT_MOST))
        val height = view.measuredHeight
        val onLeftHalf = bubble.x + bubble.width / 2 < screenW / 2
        val x = (if (onLeftHalf) bubble.x else bubble.x + bubble.width - width).coerceIn(margin, maxOf(margin, screenW - width - margin))
        val above = bubble.y - height - margin
        val y = if (above >= margin) above else minOf(bubble.y + bubble.height + margin, maxOf(margin, screenH - height - margin))
        return WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            ERROR_PANEL_FLAGS, PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; this.x = x; this.y = y }
    }

    // --- Undo (ADR-010 BW-008) ---

    /**
     * Called after the pill for a finished take is chosen. Undo is offered only when that pill is the plain "Inserted": a provider switch
     * notice or a cleanup warning must still be read first, so those insertions get no Undo.
     */
    private fun offerUndo(session: StudioState, done: PillDone?) {
        val candidate = lastInsertion ?: return
        lastInsertion = null
        val plain = done == PillDone.INSERTED && OverlayPill.forSession(session, pillWords, done).let { it.kind == PillKind.DONE && it.then == null }
        if (!plain || commandRunning || instance !== this || !undoAllowed()) { candidate.node.recycle(); return }
        overlayUndo.begin(candidate.expectation, candidate.node, candidate.windowId, candidate.generation, session.entryId != null)
        verifyIndex = 0
        handler.removeCallbacks(verifyRun)
        handler.postDelayed(verifyRun, OverlayUndoRules.VERIFY_DELAYS_MS[0])
    }

    private var verifyIndex = 0
    private val verifyRun = object : Runnable {
        override fun run() {
            if (!overlayUndo.isPending) return
            when (overlayUndo.verifyStep()) {
                VerifyStep.ARMED -> armUndoUi()
                VerifyStep.RETRY -> {
                    verifyIndex++
                    handler.postDelayed(this, OverlayUndoRules.VERIFY_DELAYS_MS[verifyIndex] - OverlayUndoRules.VERIFY_DELAYS_MS[verifyIndex - 1])
                }
                VerifyStep.FAILED -> if (pill.kind == PillKind.DONE || pill.kind == PillKind.HIDDEN) {
                    applyPill(PillState(PillKind.NOTICE, getString(R.string.overlay_undo_unavailable), holdMs = OverlayPill.NOTICE_MS))
                }
            }
        }
    }

    private fun armUndoUi() {
        if (!(pill.kind == PillKind.DONE || pill.kind == PillKind.HIDDEN)) { dropUndo(); return }
        applyPill(PillState(PillKind.DONE, getString(R.string.overlay_undo_pill), holdMs = OverlayUndoRules.UNDO_MS, undo = true))
        handler.removeCallbacks(undoExpire)
        handler.postDelayed(undoExpire, OverlayUndoRules.UNDO_MS)
    }

    /** The token and everything that shows it are gone. */
    internal fun dropUndo() {
        handler.removeCallbacks(verifyRun); handler.removeCallbacks(undoExpire)
        lastInsertion?.node?.recycle(); lastInsertion = null
        overlayUndo.drop()
        endUndoUi()
    }

    private fun endUndoUi() {
        hideUndoPanel()
        if (pill.undo) applyPill(PillState())
    }

    /** The six seconds are up. If the panel was open, the user was about to decide, so they are told it ran out. */
    private fun undoExpired() {
        val hadPanel = undoPanel != null
        endUndoUi()
        if (hadPanel) showFeedback(getString(R.string.overlay_undo_expired), 2500)
    }

    /** The user moved to another window or field, or switched the floating mic off: the token is dropped. */
    private fun checkUndoStillHere() {
        if (!overlayUndo.isLive) return
        if (overlayUndo.expireIfDue()) { undoExpired(); return }
        if (!prefs().getBoolean(MASTER_KEY, true) || !overlayUndo.stillHere(undoEnv)) dropUndo()
    }

    internal fun undoTokenLive() = overlayUndo.token() != null

    private fun showUndoPanel() {
        val bubble = layoutParams ?: return
        if (!undoAllowed() || overlayUndo.token() == null) { dropUndo(); return }
        hideUndoPanel()
        val view = undoPanelView(::performUndo, ::copyUndoWords, ::dropUndo)
        val params = panelParams(view, bubble)
        view.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) { panelClosedByOutsideAt = SystemClock.uptimeMillis(); hideUndoPanel() }
            false
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(view, params)
            undoPanel = view
        } catch (e: Exception) {
            Log.w(TAG, "Undo panel unavailable", e) // language-neutral-ok: log line, never shown
        }
    }

    private fun hideUndoPanel() {
        val view = undoPanel ?: return
        undoPanel = null
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) }
    }

    /** Undo, Copy text and Dismiss: three rows, each at least 48dp. Two taps in all (the pill, then Undo), so a stray touch never deletes text. */
    internal fun undoPanelView(onUndo: () -> Unit, onCopy: () -> Unit, onDismiss: () -> Unit): LinearLayout {
        val style = style
        val pad = (16 * dp).toInt()
        return scrollablePanel(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (4 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * dp
                setColor(style.surface)
                setStroke((1f * dp).toInt(), style.hairline)
            }
            accessibilityPaneTitle = getString(R.string.overlay_undo_title)
            addView(TextView(this@DictationOverlayService).apply {
                text = getString(R.string.overlay_undo_title)
                textSize = 14f
                typeface = style.medium
                setTextColor(style.ink)
                setPadding(0, 0, 0, (8 * dp).toInt())
            })
            listOf(
                Triple(R.string.overlay_undo_action, onUndo, true), Triple(R.string.overlay_undo_copy, onCopy, false), Triple(R.string.overlay_undo_dismiss, onDismiss, false),
            ).forEach { (label, action, accent) ->
                val text = getString(label)
                addView(View(this@DictationOverlayService).apply { setBackgroundColor(style.hairline) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
                addView(TextView(this@DictationOverlayService).apply {
                    this.text = text
                    textSize = 14f
                    typeface = style.medium
                    setTextColor(if (accent) style.accent else style.ink)
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = (48 * dp).toInt()
                    isClickable = true
                    isFocusable = true
                    contentDescription = text
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        })
    }

    /** Re-copies the inserted words through the same sensitive clipboard write dictation uses. The clip is the user's tap, not a background write. */
    private fun copyUndoWords() {
        overlayUndo.token()?.words?.let { showFeedback(getString(if (copyToClipboard(it)) R.string.copied_to_clipboard else R.string.l10n_fin_a_copy_failed), 1500) }
        hideUndoPanel()
    }

    internal fun performUndo() {
        if (!undoAllowed()) { dropUndo(); return }
        val saved = overlayUndo.token()?.savedNote == true
        hideUndoPanel()
        handler.removeCallbacks(undoExpire)
        val result = overlayUndo.undo(undoEnv, targetGeneration)
        applyPill(PillState())
        showFeedback(
            getString(
                when (result) {
                    OverlayUndoResult.REMOVED -> if (saved) R.string.overlay_undone_kept else R.string.overlay_undone
                    OverlayUndoResult.UNCONFIRMED -> R.string.overlay_undo_unconfirmed
                    OverlayUndoResult.EXPIRED -> R.string.overlay_undo_expired
                    OverlayUndoResult.RICH, OverlayUndoResult.EDIT_REFUSED -> R.string.overlay_undo_unsupported
                    else -> R.string.overlay_undo_changed
                },
            ),
            3000,
        )
    }

    private fun hideErrorPanel() {
        val view = errorPanel ?: return
        errorPanel = null
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(view) }
    }

    /** The panel's content, also used off window by the screenshot test. One sentence, at most one line on where the audio is, then one row per action, each at least 48dp tall. */
    internal fun errorPanelView(error: OverlayError, onAction: (ErrorAction) -> Unit): LinearLayout {
        val style = style
        val pad = (16 * dp).toInt()
        return scrollablePanel(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (4 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * dp
                setColor(style.surface)
                setStroke((1f * dp).toInt(), style.hairline)
            }
            accessibilityPaneTitle = getString(R.string.overlay_error_title)
            addView(TextView(this@DictationOverlayService).apply {
                text = error.sentence
                textSize = 14f
                typeface = style.medium
                setTextColor(style.ink)
                if (error.kept.isBlank()) setPadding(0, 0, 0, (8 * dp).toInt())
            })
            if (error.kept.isNotBlank()) addView(TextView(this@DictationOverlayService).apply {
                text = error.kept
                textSize = 13f
                typeface = style.regular
                setTextColor(style.muted)
                setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
            })
            error.actions.forEach { action ->
                val label = when (action) {
                    ErrorAction.RETRY -> getString(R.string.overlay_error_retry)
                    ErrorAction.COPY -> getString(R.string.overlay_undo_copy)
                    ErrorAction.OPEN -> error.openLabel
                    ErrorAction.SETTINGS -> error.settingsLabel
                    ErrorAction.DISMISS -> getString(R.string.overlay_undo_dismiss)
                }
                addView(View(this@DictationOverlayService).apply { setBackgroundColor(style.hairline) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
                addView(TextView(this@DictationOverlayService).apply {
                    text = label
                    textSize = 14f
                    typeface = style.medium
                    setTextColor(if (action == ErrorAction.RETRY) style.accent else style.ink)
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = (48 * dp).toInt()
                    isClickable = true
                    isFocusable = true
                    contentDescription = label
                    setOnClickListener { onAction(action) }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
        })
    }

    internal fun performErrorAction(action: ErrorAction, sessionId: String, error: OverlayError) {
        val controller = RecordingRuntime.get(this)
        when (action) {
            ErrorAction.RETRY -> {
                // The field is read again at the tap: it may have changed since the panel opened. Retry reuses the captured audio.
                val now = controller.state.value
                val refusedService = now.failure?.takeIf { it.modelHint }?.stepId?.let { refusedModelAction(this, it, Task.SPEECH)?.connection?.name }
                val fresh = OverlayErrors.classify(now, errorFacts(now), refusedService) { getString(it) }
                hideErrorPanel()
                if (ErrorAction.RETRY in fresh.actions && controller.retrySafely(sessionId)) {
                    errorKey = ""   // a second failure of this retry, even with the same message, is a new error with its own time
                    return
                }
                showFeedback(getString(R.string.overlay_cant_retry), 3000)
                if (controller.state.value.phase == StudioPhase.ERROR) showErrorPanel()
            }
            ErrorAction.COPY -> {
                // An explicit tap, through the same sensitive-marked clipboard write dictation already uses.
                // Only the session the panel was opened for: a newer take's words are never copied from an old error.
                controller.state.value.takeIf { it.sessionId == sessionId }?.text?.text?.takeIf { it.isNotBlank() }?.let { showFeedback(getString(if (copyToClipboard(sanitizeInsertedText(it))) R.string.overlay_copied else R.string.l10n_fin_a_copy_failed), 1500) }
                finishError(sessionId)
            }
            ErrorAction.OPEN -> { error.openScreen?.let { openApp(it, error.openNoteId) }; finishError(sessionId) }
            ErrorAction.SETTINGS -> {
                error.refusedStepId?.let { OpenRefusedStep.request(it, Task.SPEECH) }
                if (error.settingsScreen != null) openApp(OverlayErrors.appTarget(error.settingsScreen, TranscriptionLanguages.saved(prefs()).firstOrNull() ?: java.util.Locale.getDefault().language), null)
                else runCatching { startActivity(Intent(this, MicPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                // Going to fix the cause is not giving the take up: a failed take with audio stays pending, so the Recorder can offer Retry. Only
                // Dismiss ends it. A failure with nothing captured (no microphone permission) has nothing to keep and ends here.
                val held = controller.state.value
                if (held.sessionId == sessionId && held.phase == StudioPhase.ERROR && (held.retry || held.durationMs > 0)) hideErrorPanel() else finishError(sessionId)
            }
            ErrorAction.DISMISS -> finishError(sessionId)
        }
    }

    /** Ends the error: panel gone, session cleared (a saved recording stays in Notes), pill hidden, the field untouched. */
    private fun finishError(sessionId: String) {
        hideErrorPanel()
        RecordingRuntime.get(this).dismissError(sessionId)
        applyPill(PillState())
    }

    private fun openApp(screen: String, noteId: String?) {
        runCatching {
            // The note id never rides in an intent (MainActivity is exported); it goes through the in-process handoff Notes reads.
            noteId?.let { OpenNote.request(it) }
            try {
                startActivity(Intent(this, MainActivity::class.java).putExtra("screen", screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (e: Exception) { OpenNote.take(); throw e }
        }
    }

    internal fun pillSnapshot() = pill

    // --- Progress pill ---

    private fun accentFor(kind: PillKind): Int = when (kind) {
        PillKind.DONE -> style.accent
        PillKind.NOTICE -> style.muted
        PillKind.ERROR -> style.recording
        else -> style.accent
    }

    internal fun updatePill(session: StudioState, done: PillDone?) {
        if (commandRunning) return
        val next = OverlayPill.forSession(session, pillWords, done)
        if (next.kind == PillKind.PROGRESS) {
            val key = OverlayPill.progressKey(session)
            if (key != progressKey) {
                progressKey = key
                stalled = false
                handler.removeCallbacks(stallWatchdog)
                handler.postDelayed(stallWatchdog, OverlayPill.STALL_MS)
            }
        } else {
            progressKey = ""
            stalled = false
            cancelArmed = false
            handler.removeCallbacks(stallWatchdog)
            handler.removeCallbacks(disarmCancel)
        }
        if (OverlayPill.terminal(next)) {
            // Later emissions of the same finished session (clipboard message updates) must not re-show it.
            val key = OverlayPill.terminalKey(session)
            if (key == terminalKey) return
            terminalKey = key
        } else if (next.kind == PillKind.PROGRESS) {
            // A retry that fails again is a new result for the same session and must be shown.
            terminalKey = ""
        } else if (next.kind == PillKind.HIDDEN && session.phase == StudioPhase.READY && terminalKey == OverlayPill.terminalKey(session)) {
            // The take's result is already on the pill and a later emission of the same take (the clipboard message changes once the words are
            // delivered) carries no delivery of its own. It must not take the pill down: the pill ends by its own hold.
            return
        }
        applyPill(next)
        if (next.kind == PillKind.ERROR && errorPanel != null) showErrorPanel()
        val flow = session.flowNotice
        if (flow != null && OverlayPill.says(next, flow)) RecordingRuntime.get(this).noticeShown(session.sessionId)
    }

    private fun applyPill(next: PillState) {
        if (next == pill && (next.kind == PillKind.HIDDEN) == !pillShowing) return
        pill = next
        handler.removeCallbacks(pillDismiss)
        if (next.kind != PillKind.ERROR) hideErrorPanel()
        if (!next.undo) hideUndoPanel()
        if (next.kind == PillKind.HIDDEN) { hidePill(); return }
        renderPill()
        if (next.holdMs > 0) handler.postDelayed(pillDismiss, next.holdMs)
    }

    private fun hidePill() {
        handler.removeCallbacks(pillDismiss)
        handler.removeCallbacks(stallWatchdog)
        handler.removeCallbacks(disarmCancel)
        cancelArmed = false
        stalled = false
        progressKey = ""
        if (state == State.RECORDING) {
            // A new take started: the HUD expands next, only drop the pill content.
            pillShowing = false
            pillContainer?.visibility = View.GONE
        } else {
            collapseOverlay()
        }
        setOpacity(state != State.IDLE)
    }

    /**
     * The language label, from controller state only (design language-toggle D6): the recording's language while recording, else the next
     * recording's, and nothing while the pair is not active. The chip text stays hidden from accessibility, so a change of it raises no accessibility
     * event; the HUD name and the bubble's flip action only describe our own overlay. Nothing here reads or acts on the window being dictated into.
     */
    private fun showLanguageLabel(session:StudioState) {
        val code=OverlayPill.languageLabel(session)
        val name=code?.let {TranscriptionLanguages.displayName(it)}
        // With a large font the HUD shows the short code, so the label never crowds out the waveform.
        val hudText=if(code!=null && resources.configuration.fontScale>LARGE_FONT_SCALE)code.uppercase() else name.orEmpty()
        // Only a change of text or visibility is written, so a state update that did not change the language touches no view.
        languageChip?.let {setLabel(it,code?.uppercase().orEmpty(),code!=null)}
        languageHud?.let {setLabel(it,hudText,name!=null)}
        updateFlipTargets(session,code)
        if(name!=languageName) {
            languageName=name
            // The bubble's description names the language while the pair is on, like the Phone only suffix; a pill on show keeps its own text.
            if(!pillShowing)overlayView?.contentDescription=baseDescription()
        }
    }
    /**
     * The label flips the pair like the keyboard toggle (design language-toggle D6, amended 2026-11-23). It is only a control while the pair is on, and
     * it is disabled in the cases the keyboard toggle is: a locked phone, a take that is processing, a meeting, or a recording another surface owns.
     */
    private fun flipToggle(s:StudioState):ToggleUi? {
        if(OverlayPill.languageLabel(s)==null)return null
        val locked=(getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        return LanguageToggleRules.toggle(s,locked,own=s.source=="overlay")
    }

    /** Names the flip for a screen reader ("I'm speaking Tamil", action "Switch to English") and dims the label while it cannot be used. */
    private fun updateFlipTargets(s:StudioState,code:String?) {
        val toggle=flipToggle(s)
        val speaking=code?.let {getString(R.string.lang_toggle_cd_speaking,TranscriptionLanguages.displayName(it))}
        val other=toggle?.let {if(it.shown==it.pair.first)it.pair.second else it.pair.first}
        val actionLabel=other?.let {getString(R.string.overlay_language_flip_action,TranscriptionLanguages.displayName(it))}
        val usable=toggle?.enabled==true
        // Level ticks reach here on every emission; nothing is written unless the language, the action or the enabled state changed.
        val key="$speaking|$actionLabel|$usable"
        if(key==flipTargetKey)return
        flipTargetKey=key
        // The views are never disabled: a disabled clickable view swallows taps and a lock state read here can be stale after unlock. flipLanguage
        // checks the live state, and the dimmed name only shows it.
        languageHud?.let {
            it.alpha=if(usable)1f else .5f
            it.contentDescription=speaking
            androidx.core.view.ViewCompat.replaceAccessibilityAction(it,androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,actionLabel,null)
        }
        // The idle chip is not a view of its own: the flip is a custom action on the bubble, so a screen reader reaches it without a second focus stop.
        overlayView?.let {root->
            if(flipActionId!=-1) {androidx.core.view.ViewCompat.removeAccessibilityAction(root,flipActionId);flipActionId=-1}
            if(actionLabel!=null && code!=null)flipActionId=androidx.core.view.ViewCompat.addAccessibilityAction(root,actionLabel) {_,_->flipLanguage();true}
        }
    }

    /** True for a touch on the chip corner of an idle bubble that is clear of the centre. Only while the chip shows and no HUD or pill covers it. */
    private fun inFlipZone(v:View,ev:MotionEvent):Boolean {
        if(languageChip?.visibility!=View.VISIBLE || isExpanded || pillShowing)return false
        return BubbleSize.inLanguageFlipZone(ev.x,ev.y,v.width,v.height,dp)
    }

    private fun flipLanguage() {
        noteTouch()
        val controller=RecordingRuntime.get(this)
        val before=controller.state.value
        // Read live: a lock or a state change can land between the draw and the tap.
        val toggle=flipToggle(before)?.takeIf {it.enabled} ?: return
        val other=if(toggle.shown==toggle.pair.first)toggle.pair.second else toggle.pair.first
        controller.setLanguage(other)
        val after=controller.state.value
        // The first flip of a recording says the whole take is read in the new language, as on the recorder and the keyboard.
        if(after.phase==StudioPhase.RECORDING && after.flipNoticeShown && !before.flipNoticeShown)
            showFeedback(getString(R.string.lang_flip_notice,TranscriptionLanguages.displayName(other)),4000)
    }

    private fun setLabel(view:TextView,text:String,visible:Boolean) {
        val vis=if(visible)View.VISIBLE else View.GONE
        if(view.text.toString()==text && view.visibility==vis)return
        labelWrites++
        view.text=text;view.visibility=vis
    }
    /** How many times the label views were written. Read by tests. */
    @Volatile internal var labelWrites=0
    private var languageName:String?=null
    /** The words of every pill, from the phone's string resources. */
    private val pillWords:PillWords by lazy {ContextPillWords(this)}
    /** The bubble's description: its name, then Phone only, then the language of the toggle. [phoneOnly] defaults to the current setting. */
    private fun baseDescription(phoneOnly:Boolean=PhoneOnly.isOn(this)):String =
        getString(R.string.overlay_content_description)+(if(phoneOnly)". "+getString(R.string.vk_phone_only) else "")+(languageName?.let {". $it"} ?: "")

    /** Shows [pill] in the compact pill: collapses the HUD at once (animated, honours the
     * system animator scale) and then only swaps text, icon and spinner. */
    private fun renderPill() {
        val overlay = overlayView ?: return
        val params = layoutParams ?: return
        val shown = when {
            pill.kind != PillKind.PROGRESS -> pill.text
            cancelArmed -> getString(OverlayPill.CONFIRM_RES)
            stalled -> getString(OverlayPill.STALLED_RES)
            else -> pill.text
        }
        pillText?.text = shown
        overlay.contentDescription = if (pill.recoverable) getString(R.string.overlay_pill_cd_options, shown) else shown
        // A switch notice is read out once, politely, without taking focus.
        overlay.accessibilityLiveRegion = if (pill.kind == PillKind.NOTICE) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        spinner?.visibility = if (pill.spinner) View.VISIBLE else View.GONE
        pillIcon?.apply {
            visibility = if (pill.spinner) View.GONE else View.VISIBLE
            setImageResource(when (pill.kind) { PillKind.DONE -> R.drawable.ic_check; PillKind.ERROR -> R.drawable.ic_error; else -> R.drawable.ic_info })
            imageTintList = ColorStateList.valueOf(accentFor(pill.kind))
        }
        overlay.background = pill(if (OverlayLook.fillFor(pill.kind) == PillFill.SOFT_TEAL) style.accentContainer else style.surface, style.hairline, (1f * dp).toInt())
        val margin = (MARGIN_DP * dp).toInt()
        val targetWidth = ((if (pill.collapsed) CHIP_WIDTH_DP else 248) * dp).toInt().coerceAtMost(screenW - 2 * margin)
        fitPillHeight(overlay, params, targetWidth)
        if (pillShowing) {
            // An error settling into its chip (or a retry widening the pill again) changes only the width.
            if (params.width != targetWidth) animatePillWidth(overlay, params, targetWidth, margin)
            return
        }
        pillShowing = true
        isExpanded = false
        handler.removeCallbacks(timerRunnable)
        compactContainer?.visibility = View.GONE
        expandedContainer?.visibility = View.GONE
        pillContainer?.visibility = View.VISIBLE
        animatePillWidth(overlay, params, targetWidth, margin)
    }

    /**
     * Grows the pill window to the lines its message needs, up to [PILL_MAX_LINES], so a longer message (large text, a long translation of it
     * in another locale) is read whole instead of ending in an ellipsis. A chip or a short message keeps the bubble's own height.
     */
    private fun fitPillHeight(overlay: FrameLayout, params: WindowManager.LayoutParams, targetWidth: Int) {
        val label = pillText ?: return
        val ring = (BubbleSize.dimensions(currentBubbleSizePercent()).ringDp * dp).toInt()
        if (pill.collapsed) {
            params.height = ring
            fitPillLines(ring)
        } else {
            val textWidth = (targetWidth - (14 * 2 + 18 + 8) * dp).toInt().coerceAtLeast(1)
            label.maxLines = PILL_MAX_LINES
            label.measure(View.MeasureSpec.makeMeasureSpec(textWidth, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val lines = label.lineCount.coerceIn(1, PILL_MAX_LINES)
            val line = (label.paint.fontMetricsInt.let { it.bottom - it.top }).coerceAtLeast(1)
            label.maxLines = lines.coerceAtLeast(((ring - (8 * dp).toInt()) / line).coerceIn(1, 2))
            params.height = maxOf(ring, lines * line + (8 * dp).toInt())
        }
        val margin = (MARGIN_DP * dp).toInt()
        params.y = params.y.coerceIn(margin, maxOf(margin, resources.displayMetrics.heightPixels - params.height - margin))
        if (pillShowing) try { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(overlay, params) } catch (_: Exception) {}
    }

    private fun animatePillWidth(overlay: FrameLayout, params: WindowManager.LayoutParams, targetWidth: Int, margin: Int) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        if (params.x + targetWidth > screenW - margin) {
            params.x = maxOf(margin, screenW - targetWidth - margin)
        }
        overlayAnimator?.cancel()
        overlayAnimator = ValueAnimator.ofInt(params.width, targetWidth).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                params.width = va.animatedValue as Int
                try { wm.updateViewLayout(overlay, params) } catch (_: Exception) {}
            }
            start()
        }
    }

    /** First tap on the progress pill arms cancel for a few seconds; a second tap cancels.
     * Cancel keeps the saved recording (see StudioController.cancel). */
    private fun pillTap() {
        // An error is never dismissed by a stray tap: it opens its options, and only Dismiss or an action ends it.
        if (pill.kind == PillKind.ERROR && pill.recoverable) {
            if (errorPanel != null) hideErrorPanel()
            else if (SystemClock.uptimeMillis() - panelClosedByOutsideAt > PANEL_REOPEN_GUARD_MS) showErrorPanel()
            return
        }
        // A tap on the Undo pill opens the Undo panel; a second tap on the pill closes it. Nothing is removed until Undo is tapped in the panel.
        if (pill.undo) {
            if (undoPanel != null) hideUndoPanel()
            else if (SystemClock.uptimeMillis() - panelClosedByOutsideAt > PANEL_REOPEN_GUARD_MS) showUndoPanel()
            return
        }
        if (pill.kind != PillKind.PROGRESS) { pillDismiss.run(); return }
        if (commandRunning) return
        if (!cancelArmed) {
            cancelArmed = true
            renderPill()
            handler.removeCallbacks(disarmCancel)
            handler.postDelayed(disarmCancel, OverlayPill.CONFIRM_MS)
            return
        }
        cancelArmed = false
        handler.removeCallbacks(disarmCancel)
        val controller = RecordingRuntime.get(this)
        val id = controller.state.value.sessionId
        // Asked first: a take history no longer allows is deleted in the background, so the store can still have it after the cancel.
        val loses = controller.stopLosesAudio()
        controller.cancel()
        val kept = !loses && VoiceRecordingStore.get(this).listed(id)
        applyPill(PillState())
        showFeedback(getString(if (kept) R.string.vk_cancelled_kept else R.string.vk_cancelled), 2500)
    }

    /** Safety net: a progress pill with no processing session behind it never stays. */
    private fun reconcilePill() {
        if (pill.kind == PillKind.PROGRESS && !commandRunning &&
            RecordingRuntime.get(this).state.value.phase != StudioPhase.PROCESSING) {
            applyPill(PillState())
        }
    }

    /** Idle opacity the user chose in Settings. */
    private fun idleAlpha(): Float = BubbleOpacity.idleAlpha(
        BubbleOpacity.preferencePercent(prefs().getInt(BubbleOpacity.PREFERENCE_KEY, BubbleOpacity.DEFAULT_PERCENT))
    )

    /** Fully opaque while recording, processing, showing a pill or panel, or while the bubble is touched. */
    private fun targetAlpha(active: Boolean): Float =
        if (active || touching || isExpanded || pillShowing || pill.kind != PillKind.HIDDEN) ALPHA_ACTIVE else idleAlpha()

    /** Applies a changed idle opacity to the live bubble at once. */
    fun refreshOpacity() {
        setOpacity(state != State.IDLE)
    }

    private fun setOpacity(active: Boolean) {
        handler.post {
            overlayView?.animate()?.cancel()
            overlayView?.animate()
                ?.alpha(targetAlpha(active))
                ?.setDuration(ALPHA_FADE_MS)
                ?.start()
        }
    }

    private fun positionFeedback(
        feedbackParams: WindowManager.LayoutParams,
        bubbleParams: WindowManager.LayoutParams
    ) {
        val margin = (MARGIN_DP * dp).toInt()
        val offset = (BubbleSize.dimensions(currentBubbleSizePercent()).feedbackOffsetDp * dp).toInt()
        // Bubble on the left half: the note goes to its right instead of off-screen.
        val onLeftHalf = bubbleParams.x + bubbleParams.width / 2 < screenW / 2
        feedbackParams.x = if (onLeftHalf) bubbleParams.x + bubbleParams.width + margin
            else maxOf(margin, bubbleParams.x - offset)
        feedbackParams.y = maxOf(margin, bubbleParams.y - margin)
    }

    /** The feedback line takes touches only while it offers a tap ([showFeedback] with opensRecorder); every other line is read only and lets touches through to the app below. */
    private fun setFeedbackTouchable(touchable: Boolean) {
        val view = feedbackView ?: return
        val params = feedbackLayoutParams ?: return
        val flags = if (touchable) WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (params.flags == flags) return
        params.flags = flags
        if (!touchable) view.setOnClickListener(null)
        runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).updateViewLayout(view, params) }
    }

    /** [opensRecorder]: a tap on the line opens the Recorder (a new take was refused because a result is not finished there). */
    private fun showFeedback(text: String, durationMs: Long = 2000, opensRecorder: Boolean = false) {
        handler.post {
            val view = feedbackView ?: return@post
            val bubbleParams = layoutParams ?: return@post
            val feedbackParams = feedbackLayoutParams ?: return@post
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager

            view.text = text
            setFeedbackTouchable(opensRecorder)
            if (opensRecorder) view.setOnClickListener {
                handler.removeCallbacks(hideFeedback)
                view.animate().cancel()
                view.visibility = View.GONE
                setFeedbackTouchable(false)
                openApp(Routes.STUDIO, null)
            }
            positionFeedback(feedbackParams, bubbleParams)
            wm.updateViewLayout(view, feedbackParams)

            handler.removeCallbacks(hideFeedback)
            view.animate().cancel()
            view.visibility = View.VISIBLE
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(120).start()
            handler.postDelayed(hideFeedback, durationMs)
        }
    }

    /** [ui] Voice-reactive recording: [level] (0..1, the latest audio
     * buffer's peak) drives the waveform and the level ring. Runs on the
     * main thread. */
    private fun onAudioLevel(level: Float) {
        if (state != State.RECORDING) return
        waveformView?.setLevel(level)
        levelRing?.setLevel(level)
    }

    // --- State machine ---

    private fun onTap() {
        noteTouch()
        if (pill.kind != PillKind.HIDDEN) { pillTap(); return }
        when (state) {
            State.IDLE -> startRecording()
            State.RECORDING -> stopAndTranscribe()
            State.TRANSCRIBING -> if(RecordingRuntime.get(this).state.value.source=="keyboard")showFeedback(getString(R.string.overlay_busy_keyboard))
        }
    }

    private fun startRecording() {
        // First, before anything is touched: a result only the shared state holds (unsaved words, an edited draft, a failed take's temporary recording) is not replaced
        // from here. No dialog can show over another app, so one line says so and a tap on it opens the Recorder. The refusal starts nothing, clears nothing (not the
        // error clock, not the pending error), gives no vibration cue and leaves the bubble where it is. A second tap is refused the same way.
        if (RecordingRuntime.get(this).takeHeldFor(SURFACE_OVERLAY) != TakeHold.NONE) { showFeedback(getString(R.string.vk_finish_last_take), 3000, opensRecorder = true); return }
        dropUndo()
        targetGeneration++
        recordingTarget?.recycle()
        recordingTarget=focusProvider()
        if(recordingTarget?.let {isPasswordField(it)}==true) {toast(getString(R.string.vk_password_blocked));return}
        val controller=RecordingRuntime.get(this)
        if(controller.state.value.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING))return
        val commands=prefs().getBoolean("voice_commands_enabled",false)
        // One read: the address and the key come from the same choice. No connection chosen means the paired server, as for drafts and Rewrite.
        // Read before the paired server is: a Forget after this stops the command's request.
        val pairedSince=PairedForgets.mark()
        sessionProviders=when(val writing=WritingChoices.resolveForCommand(this)) {
            is WritingChoices.Target.Connection->SessionProviders(writing.profile.cleanupConfig(),writing.key,commands,
                runCatching {TextUsage.identity(this,writing.profile)}.getOrNull(),writing.profile)
            is WritingChoices.Target.Paired->SessionProviders(CleanupProviderConfig.load(this),"",commands,paired=writing.config to writing.key).also {it.since=pairedSince}
            null->SessionProviders(CleanupProviderConfig.load(this),"",commands)
        }
        // A new attempt is a new error if it fails: a take that never began (no microphone permission, no speech engine, low storage) has no session id, so
        // two such failures would otherwise share one clock key and the second would inherit the first one's used up minute.
        errorKey=""
        // The pill's own key is reset for the same reason: a failed start has an empty session id and a fixed message, so the second identical failure
        // (denied microphone, tap again) would match the first one's key and never reach the pill, now that there is no toast beside it.
        terminalKey=""
        // A take that could not start ends in ERROR and the pill says so (OverlayPill.forSession), so there is no toast on top of it.
        controller.start(copyOnReady=true,fromOverlay=true);controller.lock()
    }
    private fun stopAndTranscribe() {
        // The expanded HUD (and its Stop button) belongs to RECORDING only.
        val controller=RecordingRuntime.get(this)
        if(controller.state.value.phase!=StudioPhase.RECORDING)return
        // A meeting ends from its own screen, never from a floating button over another app.
        if(controller.state.value.source=="meeting") {showMeetingNotice();return}
        controller.stop()
    }

    private fun showMeetingNotice() = showFeedback(getString(R.string.overlay_meeting_recording), 3000)

    private fun setHudCancelArmed(armed: Boolean) {
        hudCancelArmed = armed
        handler.removeCallbacks(disarmHudCancel)
        if (armed) handler.postDelayed(disarmHudCancel, OverlayPill.CONFIRM_MS)
        val style = style
        cancelButton?.apply {
            imageTintList = ColorStateList.valueOf(if (armed) style.recording else style.muted)
            // TalkBack hears the confirm prompt on the first tap, then the normal label again after.
            val confirm = getString(OverlayPill.CONFIRM_RES)
            contentDescription = if (armed) confirm else getString(R.string.overlay_cd_cancel)
            androidx.core.view.ViewCompat.setStateDescription(this, if (armed) confirm else null)
            if (armed) announceForAccessibility(confirm)
        }
    }

    private fun onCancelTap() {
        noteTouch()
        val controller = RecordingRuntime.get(this)
        if (controller.state.value.source == "meeting") {setHudCancelArmed(false);showMeetingNotice();return}
        if (!hudCancelArmed) {
            setHudCancelArmed(true)
            showFeedback(getString(OverlayPill.CONFIRM_RES), OverlayPill.CONFIRM_MS)
            return
        }
        setHudCancelArmed(false)
        controller.cancel()
        collapseOverlay()
    }

    /** Handles a "BabbleScribe Command" voice command: reads whatever's in the
     * focused field (if anything), sends it plus the spoken instruction to
     * CommandProcessor's whitelisted-transformation prompt, and replaces the
     * field's entire content with the result. With [dictated] (text spoken
     * before the trigger phrase) the command runs on that text instead, and
     * the result is inserted like normal dictation. */
    private fun handleVoiceCommand(instruction: String, dictated: String? = null, privateTake: Boolean = true) = runVoiceCommand(instruction, dictated, privateTake)

    /** Runs a voice command. [onPlaced] hears what became of the answer when it was placed (only for a command with dictated words). */
    private fun runVoiceCommand(instruction: String, dictated: String?, privateTake: Boolean, onPlaced: (Placement) -> Unit = {}) {
        val commandGeneration = targetGeneration
        // The take and the selection as the command began: by the time it fails, the shared state may hold another take.
        val take = RecordingRuntime.get(this).state.value
        val selection = selectedRange()
        // A command that cannot run never takes the words said before it with it: the reason is shown and they are delivered as a dictation.
        fun failed(reason: String) {
            toast(reason)
            if (dictated != null) deliverWithoutCommand(dictated, take, selection, onPlaced)
            goIdle()
        }
        // A refusal known before any request. A newer take or a torn down service owns the overlay by the time it runs: it then places nothing.
        fun refuse(reason: String) { handler.post { if (instance === this && targetGeneration == commandGeneration) failed(reason) } }
        if(PhoneOnly.isOn()) {refuse(userText(this,PhoneOnly.COMMAND_PAUSED));return}
        val route=sessionProviders ?: return
        // Read now, not when recording started: the user may have turned Phone and my server only on since.
        val cloudAllowed = SpeechFlows.load(this).cloudAllowed
        val config = route.text
        val apiKey = route.textKey
        if (route.paired == null && apiKey.isBlank() && !config.allowNoKey) {
            refuse(getString(R.string.command_choose_writing_connection))
            return
        }
        if (instruction.isBlank()) {
            refuse(getString(R.string.no_command_after_trigger))
            return
        }

        // Same cloud gate as polishing: a private command or Phone and my server only keeps the text off cloud connections.
        route.profile?.let { WritingChoices.commandRefusal(it, cloudAllowed, privateTake) }?.let { message ->
            refuse(message)
            return
        }
        // The paired server is not a cloud connection: a Private session only marks the usage private (as Rewrite does), and Phone and my server only trusts it at any address.
        val ownNetworkOnly = if (route.paired != null) false else route.profile != null && TextGate.ownNetworkOnly(privateTake, cloudAllowed)

        // Re-reading an existing field needs agreement to the updated disclosure.
        if (dictated == null && !undoAllowed()) {
            refuse(getString(R.string.command_consent_needed))
            return
        }
        val fieldText = dictated ?: currentFieldText()
        val expectedHash = OverlayUndoRules.sha256(fieldText)
        val commandTicket = commandRun.begin()

        // A command spoken in a Private session is private (totals only). Overlay takes are never ephemeral, and an incognito field cannot be read from AccessibilityNodeInfo, so the session flag is all there is. The default is private, so a caller that forgets to say is safe.
        val usage = if (route.paired != null) null else runCatching { TextUsage.spec(this, "command", route.usage ?: TextUsage.unknownIdentity(), config.requestModel(), config.provider, privateTake, costTrusted = route.profile?.let { TextUsage.openRouterHost(it) } == true) }.getOrNull()
        val onResult = { result: CommandProcessor.Result ->
            handler.post {
                if (instance !== this || targetGeneration != commandGeneration || !commandRun.accepts(commandTicket)) return@post
                if (!masterEnabled()) { goIdle(); return@post }
                val out = result.text?.trim()
                // Nobody is looking: nothing is written into any field. The answer is saved nowhere else, so it goes to the sensitive clipboard.
                if (!out.isNullOrBlank() && out != CommandProcessor.UNSUPPORTED && unseen()) {
                    val copied = copyToClipboard(sanitizeInsertedText(out))
                    if (dictated != null) onPlaced(if (copied) Placement.CLIPBOARD else Placement.NONE)
                    if (!copied) toast(getString(R.string.command_copy_failed))
                    goIdle()
                    return@post
                }
                when {
                    out.isNullOrBlank() -> {
                        failed(getString(R.string.command_failed, commandProblem(result, route)))
                        return@post
                    }
                    out == CommandProcessor.UNSUPPORTED -> {
                        failed(getString(R.string.command_not_recognized))
                        return@post
                    }
                    dictated != null -> {
                        val placed = placeText(out)
                        if (placed == Placement.INSERTED) { hapticStep(MicOrbState.INSERTED); showFeedback(getString(R.string.command_applied), 2000) }
                        onPlaced(placed)
                    }
                    else -> replaceFieldText(out, expectedHash)
                }
                goIdle()
            }
            Unit
        }
        commandRun.track(
            if (route.paired != null) CommandProcessor.processPaired(applicationContext, fieldText, instruction, route.paired, privateTake, since = route.since, callback = onResult)
            else CommandProcessor.process(fieldText, instruction, apiKey, config, usage, ownNetworkOnly, onResult),
        )
    }

    /**
     * The language whose hesitation sounds may stand before a command: the reported one, else the one the person chose, else English. With
     * several chosen, one that is not English wins, so a sound that is a word there is never skipped.
     */
    private fun fillerLanguage(reported: String?): String {
        reported?.takeIf { it.isNotBlank() && it != "auto" }?.let { return it }
        val chosen = TranscriptionLanguages.saved(prefs())
        return chosen.singleOrNull() ?: chosen.firstOrNull { it != "en" } ?: "en"
    }

    /** Why a command gave nothing, in the app's words only: an exception message or a server's own text is never shown over another app. */
    private fun commandProblem(result: CommandProcessor.Result, route: SessionProviders): String {
        val error = result.error ?: return getString(R.string.empty_response)
        // A rejected key, no credit and a busy service each have something the person can do about them.
        val status = HTTP_STATUS.matchEntire(error)?.groupValues?.get(1)?.toInt() ?: (result.cause as? VoiceServerError)?.status
        val spent = result.noCredit || (result.cause as? VoiceServerError)?.code == "daily_budget_exceeded"
        val note = when (if (spent) FailureKind.QUOTA_EXHAUSTED else status?.let { ProviderFailures.kindOf(it, false) }) {
            FailureKind.KEY_REJECTED -> if (route.paired != null) ConnectionNote.TOKEN_NOT_ACCEPTED else ConnectionNote.KEY_NOT_ACCEPTED
            FailureKind.QUOTA_EXHAUSTED -> ConnectionNote.OUT_OF_CREDIT
            FailureKind.RATE_LIMITED -> ConnectionNote.BUSY
            else -> null
        }
        return when {
            note != null -> connectionNote(note, route.profile?.name.orEmpty())
            error == TextMeaning.MESSAGE -> getString(R.string.rewrite_negation_changed)
            error == CommandProcessor.TOO_LARGE -> getString(R.string.command_answer_too_long)
            error in UserText.known -> userText(this, error)
            // A paired server's error carries that server's own words.
            else -> result.cause?.takeUnless { it is VoiceServerError }?.shownProblem(this, R.string.command_no_answer)
                ?: getString(R.string.command_no_answer)
        }
    }

    /** The words dictated before a command that did not run, delivered as a dictation that finished now would be: never pasted unseen. */
    private fun deliverWithoutCommand(words: String, take: StudioState, selectionThen: Pair<Int, Int>?, onPlaced: (Placement) -> Unit) {
        if (unseen()) {
            // A saved take has its words in Notes. An unsaved one exists nowhere else, so it goes to the sensitive clipboard.
            val now = RecordingRuntime.get(this).state.value
            if (take.entryId != null || (now.sessionId == take.sessionId && now.entryId != null)) return
            onPlaced(if (copyToClipboard(sanitizeInsertedText(words))) Placement.CLIPBOARD else Placement.NONE)
        } else if (selectedRange().let { it != null && it != selectionThen } && masterEnabled()) {
            // Text selected while the command ran would be pasted over: copy the words and leave the field alone.
            val copied = copyToClipboard(sanitizeInsertedText(words))
            showFeedback(getString(if (copied) R.string.copied_to_clipboard else R.string.l10n_fin_a_copy_failed), 2000)
            onPlaced(if (copied) Placement.CLIPBOARD else Placement.NONE)
        } else {
            val placed = placeText(words, space = true)
            if (placed == Placement.INSERTED) hapticStep(MicOrbState.INSERTED)
            onPlaced(placed)
        }
    }

    /** The text selected in the field the take began in, or null when only a cursor, or nothing, is there. Reads no text. */
    private fun selectedRange(): Pair<Int, Int>? {
        val target = recordingTarget?.takeIf { it.refresh() } ?: return null
        val start = target.textSelectionStart
        val end = target.textSelectionEnd
        return if (start < 0 || end < 0 || start == end) null else minOf(start, end) to maxOf(start, end)
    }

    /** Best-effort read of whatever text is already in the focused field,
     * for voice commands that operate on existing content ("summarize
     * this") rather than freshly dictated content. */
    private fun currentFieldText(): String {
        val node = commandTargetNode() ?: return ""
        return try {
            fieldValue(node)
        } finally {
            node.recycle()
        }
    }

    /**
     * A password by the field's own mark or by its input type, since an app may set only one (showing the password clears the mark). The visible
     * password type alone stays allowed (ADR 0001): some apps use it only to turn suggestions off.
     */
    private fun isPasswordField(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        return when (node.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /** What the person has in [node]. An empty field reports its hint as its text, and a hint is the app's words, never the person's. */
    private fun fieldValue(node: AccessibilityNodeInfo): String = if (showsHint(node)) "" else node.text?.toString().orEmpty()

    /** A field can set the hint flag wrongly: when it also names its hint, only that exact text is one, so real text is never taken for empty. */
    private fun showsHint(node: AccessibilityNodeInfo): Boolean =
        node.isShowingHintText && node.hintText.let { it == null || it.toString() == node.text?.toString() }

    /** The field recording began in, only while it is still focused and not a password field. Commands never act on another field. */
    private fun commandTargetNode(): AccessibilityNodeInfo? {
        val target = recordingTarget ?: return null
        if (!originalTargetValid() || isPasswordField(target)) return null
        return AccessibilityNodeInfo.obtain(target)
    }

    /** Like injectText, but replaces the focused field's entire content
     * instead of inserting at the cursor/selection -- used by voice
     * commands, which transform the whole field rather than append to it. */
    private fun replaceFieldText(raw: String, expectedHash: ByteArray) {
        val text = sanitizeInsertedText(raw)
        if (instance !== this || !prefs().getBoolean("service_master_enabled", true) || !undoAllowed()) return
        if(!originalTargetValid()) {showFeedback(getString(if (copyToClipboard(text)) R.string.replace_failed_clipboard else R.string.command_copy_failed), 3000);return}
        val node = commandTargetNode()
        var replaced = false
        try {
            if (node != null && tryReplaceEntireNode(node, text, expectedHash)) replaced = true
        } finally {
            node?.recycle()
        }

        // [privacy] Replacement uses ACTION_SET_TEXT (no clipboard), so the
        // clipboard is only used as the fallback when it fails.
        val copied = !replaced && copyToClipboard(text)
        Log.i(TAG, if (replaced) "Command replace succeeded" else "Command replace failed; clipboard fallback only") // language-neutral-ok: log line, never shown
        showFeedback(
            getString(if (replaced) R.string.command_applied else if (copied) R.string.replace_failed_clipboard else R.string.command_copy_failed),
            if (replaced) 2000 else 3000
        )
    }

    private fun tryReplaceEntireNode(node: AccessibilityNodeInfo, text: String, expectedHash: ByteArray): Boolean {
        logNode("Trying full replace on node", node) // language-neutral-ok: log line, never shown
        // Do not refocus an old field or replace text edited during a slow provider request.
        if (!node.refresh() || !node.isFocused || isPasswordField(node) ||
            !java.security.MessageDigest.isEqual(OverlayUndoRules.sha256(fieldValue(node)), expectedHash)) return false

        if (node.isEditable || node.className?.toString()?.contains("EditText") == true) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val setTextOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            Log.i(TAG, "Full-replace ACTION_SET_TEXT => $setTextOk") // language-neutral-ok: log line, never shown
            if (setTextOk) return true
        }
        return false
    }

    /** The state collector threw. Release a running command the way [goIdle] does, so it cannot finish into a pill that already reset. */
    internal fun recoverFromStateFailure() {
        // Each step alone: this runs in a catch with no handler above it, and one failing step must not stop the next or crash the process.
        runCatching { commandRun.release() }
        commandRunning=false
        // Back to what the recorder really is doing, so a stale TRANSCRIBING cannot swallow taps until it emits again.
        state=runCatching { when(RecordingRuntime.get(this).state.value.phase) {StudioPhase.RECORDING->State.RECORDING;StudioPhase.PROCESSING->State.TRANSCRIBING;else->State.IDLE} }.getOrDefault(State.IDLE)
        runCatching { applyPill(PillState()) }
    }

    private fun goIdle() {
        commandRun.release()
        sessionProviders=null
        state = State.IDLE
        commandRunning = false
        applyPill(PillState())
        applyLook(false) // [ui]
        setOpacity(active = false)
        updateOverlayVisibility()
    }

    // --- Text injection ---

    /** Inserts [text] into the focused field. Returns true if it landed.
     *
     * [privacy] Insertion pastes, so the text goes on the clipboard first
     * (marked sensitive, see copyToClipboard); if nothing accepts it, it
     * stays there for the user to paste. [feedback] is shown only in that
     * case -- previously it was shown before insertion, even on success. */
    private fun originalTargetValid():Boolean {
        val target=recordingTarget ?: return false
        val focused=focusProvider()
        val valid=target.refresh() && target.isFocused && !isPasswordField(target) && target==focused
        focused?.recycle();return valid
    }
    private fun injectText(
        rawText: String,
        feedback: String? = getString(R.string.copied_to_clipboard),
        feedbackDurationMs: Long = 2000,
        arm: Boolean = false,
    ): Boolean = placeText(rawText, feedback, feedbackDurationMs, arm) == Placement.INSERTED

    /** Puts [rawText] on the clipboard and into the original field when it can. Says what really happened, so the take is marked delivered only when it was. */
    private fun placeText(
        rawText: String,
        feedback: String? = getString(R.string.copied_to_clipboard),
        feedbackDurationMs: Long = 2000,
        arm: Boolean = false,
        /** Join the words to the text before the cursor. A plain dictation does; [arm] also prepares Undo. */
        space: Boolean = arm,
    ): Placement {
        lastInsertion?.node?.recycle(); lastInsertion = null
        val text = sanitizeInsertedText(rawText)
        if (instance !== this || !prefs().getBoolean("service_master_enabled", true)) return Placement.NONE
        // Nothing is pasted when the copy failed: the clipboard would still hold something else.
        if (!copyToClipboard(text)) { showFeedback(getString(R.string.l10n_fin_a_copy_failed), 3000); return Placement.NONE }

        // Bind insertion to the field that was focused when recording began.
        // A new app/field must never receive a delayed transcription.
        val target = recordingTarget
        val focused = focusProvider()
        val valid = target != null && target.refresh() && target.isFocused && !isPasswordField(target) && target == focused
        focused?.recycle()
        val candidates = if (valid) listOf(AccessibilityNodeInfo.obtain(target!!)) else emptyList()
        Log.i(TAG, "Inserting into original dictation field: $valid") // language-neutral-ok: log line, never shown
        // Undo is decided here, from the field as it is before the paste. Only a plain dictation arms it: a voice command passes arm = false.
        val before = if (valid && (space || arm) && undoAllowed()) AccessibilityUndoNode(target!!) else null
        // Only dictated words are spaced, from the same read Undo makes. The paste reads the clipboard, so it holds the spaced words until then.
        val view = before?.view()
        var spaced = if (view == null) text else spacedFor(view, text)
        if (spaced != text && !copyToClipboard(spaced)) spaced = text
        val expectation = view?.takeIf { arm }?.let { OverlayUndoRules.prepare(it, spaced, spaced.length - text.length) }

        var injected = false
        try {
            for (candidate in candidates) {
                if (tryInjectIntoNode(candidate, spaced)) {
                    injected = true
                    break
                }
            }
        } finally {
            candidates.forEach { it.recycle() }
        }

        Log.i(TAG, if (injected) "Text injection action reported success" else "No injection action succeeded; clipboard fallback only") // language-neutral-ok: log line, never shown
        // The fallback never carries the space. After a paste the spaced words stay: a later write could overwrite something the person copied.
        if (!injected && spaced != text) copyToClipboard(text)
        if (!injected) feedback?.let { showFeedback(it, feedbackDurationMs) }
        if (injected && expectation != null) lastInsertion = PreparedInsertion(expectation, before!!.copy(), target!!.windowId, targetGeneration)
        return if (injected) Placement.INSERTED else Placement.CLIPBOARD
    }

    /** [privacy] Puts dictated text on the clipboard (needed: paste-based
     * injection and the manual fallback read it from there), marked as
     * sensitive. Android 13+ then hides it in the clipboard preview, and
     * keyboards that honour the flag keep it out of clipboard suggestions.
     * Pasting is unaffected. The extra's key is the literal value of
     * ClipDescription.EXTRA_IS_SENSITIVE (API 33), so this compiles and runs
     * on minSdk 30, where it is simply ignored. False when the system refused the write. */
    private fun copyToClipboard(text: String): Boolean = runCatching {
        val clip = ClipData.newPlainText("babblescribe", text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
    }.isSuccess

    /** [text] with the joining space the field calls for. A password type, a hint, an unknown cursor or an email or number field leaves it as it is. */
    private fun spacedFor(v: NodeView, text: String): String {
        val start = minOf(v.selStart, v.selEnd)
        val end = maxOf(v.selStart, v.selEnd)
        if (OverlayUndoRules.passwordLike(v) || takesNoSpaces(v.inputType) || v.hint || start < 0 || end > v.text.length) return text
        return joinSpace(v.text.substring(0, start), text, v.text.substring(end))
    }

    /** Email, number, phone and date fields. Not web address fields: browser address bars report that type, and people dictate searches there. A field that reports no type is treated as ordinary text. */
    private fun takesNoSpaces(type: Int): Boolean {
        val cls = type and InputType.TYPE_MASK_CLASS
        if (cls != InputType.TYPE_CLASS_TEXT) return cls != 0
        val variation = type and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
    }

    private fun tryInjectIntoNode(node: AccessibilityNodeInfo, text: String): Boolean {
        logNode("Trying node", node) // language-neutral-ok: log line, never shown

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

        // [safety] Standard paste, then our own set text, then an app action that is exactly "paste".
        for (step in pasteStepsFor(node.actionList.map { it.id to it.label })) {
            val ok = when (step) {
                PasteStep.Standard -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                PasteStep.SetText -> trySetText(node, text)
                is PasteStep.Custom -> node.performAction(step.id)
            }
            Log.i(TAG, "Paste step $step => $ok") // language-neutral-ok: log line, never shown
            if (ok) return true
        }

        return false
    }

    private fun trySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (!(node.isEditable || node.className?.toString()?.contains("EditText") == true)) return false
        val hint = showsHint(node)
        val current = fieldValue(node)
        if (current.length >= MAX_SET_TEXT) return false   // Android trims longer text: setting it back would lose the rest
        val start = if (!hint && node.textSelectionStart >= 0) node.textSelectionStart else current.length
        val end = if (!hint && node.textSelectionEnd >= 0) node.textSelectionEnd else start
        if (maxOf(start, end) > current.length) return false
        val replacementStart = minOf(start, end)
        val replacementEnd = maxOf(start, end)
        val updated = current.replaceRange(replacementStart, replacementEnd, text)
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                updated
            )
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun logNode(prefix: String, node: AccessibilityNodeInfo) {
        val actions = node.actionList.joinToString { it.id.toString() }
        // [privacy] Never log a field's contents or accessibility label (it can
        // be the user's message, email, etc.) -- only its length/presence.
        // Logcat is readable over adb and is bundled into bug reports, and the
        // app can't control how long it's kept.
        // [privacy] Package and class names reveal which apps the user dictates into, so debug builds only.
        if (BuildConfig.DEBUG) Log.i(
            TAG,
            "$prefix package=${node.packageName} class=${node.className} focused=${node.isFocused} editable=${node.isEditable} textLen=${node.text?.length ?: 0} hasDesc=${node.contentDescription != null} actions=[$actions]"
        )
    }

    private fun prefs() = getSharedPreferences(Prefs.FILE, MODE_PRIVATE)
    private fun toast(msg: String) { handler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
}
