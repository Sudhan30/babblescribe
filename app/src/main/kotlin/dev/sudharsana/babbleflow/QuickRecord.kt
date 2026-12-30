package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import dev.sudharsana.babbleflow.ui.components.clearOfSideEdges
import dev.sudharsana.babbleflow.ui.rememberReducedMotion
import dev.sudharsana.babbleflow.ui.theme.BabbleMotion
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.verticalScroll

import androidx.compose.foundation.rememberScrollState

import androidx.compose.ui.text.rememberTextMeasurer

import androidx.compose.ui.unit.Constraints

import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.tabular
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalDensity
import android.view.MotionEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.TextAutoSize

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import kotlin.math.sin

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun BottomBar(screen:String,state:StudioState,navigate:(String)->Unit,
    start:()->Boolean,stop:()->Unit,cancel:()->Unit,lock:()->Unit={},pause:()->Unit={},lockByTap:()->Unit={},interacted:()->Unit={},
    /** Ends a finished failure of this session, so it stops following the user once it was seen (W-021). */
    dismissError:(String)->Unit={}) {
    var confirmDiscard by remember {mutableStateOf(false)}
    // The Recorder screen is the full recording UI, so the compact panels show on every other screen.
    // The Meeting screen has the meeting's own controls, so a second panel for the same take would only repeat them.
    val panels=screen!=Routes.STUDIO && !(screen==Routes.MEETING && state.source=="meeting")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compactHeight = maxHeight < 480.dp
        if(confirmDiscard && state.phase==StudioPhase.RECORDING && state.source!="meeting") {
            AdaptiveAlertDialog(
                onDismissRequest={confirmDiscard=false;interacted()},
                title={Text(stringResource(R.string.bar_mic_discard_title))},
                text={Text(stringResource(R.string.l10n_st_discard_body))},
                confirmButton={TextButton({confirmDiscard=false;cancel()},Modifier.testTag("bar-discard-confirm")) {Text(stringResource(R.string.bar_mic_discard_confirm))}},
                dismissButton={TextButton({confirmDiscard=false;interacted()}) {Text(stringResource(R.string.bar_mic_discard_keep))}}, protectTaps = true)
        } else if(confirmDiscard)confirmDiscard=false
        // The recording target stays anchored while a finger is held on it.
        Column(modifier=if (state.phase == StudioPhase.RECORDING) Modifier else Modifier.animateContentSize()) {
            if(panels && state.phase == StudioPhase.RECORDING) {
                Surface(
                    color=MaterialTheme.colorScheme.surface,
                    tonalElevation=0.dp,
                    border=androidx.compose.foundation.BorderStroke(1.dp,BabbleScribe.colors.hairline),
                    shape=androidx.compose.foundation.shape.RoundedCornerShape(topStart=22.dp, topEnd=22.dp),
                    modifier=Modifier.fillMaxWidth().weight(1f, fill = false)
                ) {
                    Column(Modifier.fillMaxWidth().clearOfSideEdges().verticalScroll(rememberScrollState()).padding(horizontal=20.dp, vertical=12.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween, verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.align(Alignment.CenterVertically), verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(10.dp).clip(CircleShape).background(BabbleScribe.colors.recording))
                                Text(recordingTime(state.durationMs), style=MaterialTheme.typography.titleMedium.tabular())
                            }
                            Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                                IconButton(onClick=pause, modifier=Modifier.size(48.dp)) {
                                    Icon(if(state.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, stringResource(if(state.paused) R.string.bar_mic_action_resume else R.string.bar_mic_action_pause), tint=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                // Nothing discards a meeting, so the button is not offered for one.
                                if(state.source!="meeting")IconButton(onClick={interacted();confirmDiscard=true}, modifier=Modifier.size(48.dp).testTag("bar-discard")) {
                                    Icon(Icons.Rounded.Close, stringResource(R.string.bar_mic_action_discard), tint=BabbleScribe.colors.recording)
                                }
                                Button(
                                    onClick=stop,
                                    shape=MaterialTheme.shapes.medium,
                                    colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.primary),
                                    contentPadding=PaddingValues(horizontal=14.dp, vertical=6.dp)
                                ) {
                                    Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(compactStopLabel(state)))
                                }
                            }
                        }
                        // The text cue stays in compact height; only the waveform goes.
                        Text(
                            stringResource(if(state.paused)R.string.bar_mic_panel_paused else if(state.locked && state.lockedByTap)R.string.bar_mic_panel_locked_silence else if(state.locked)R.string.bar_mic_panel_locked else R.string.bar_mic_panel_hold),
                            style=MaterialTheme.typography.bodySmall,
                            color=MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines=if(compactHeight)1 else Int.MAX_VALUE,
                            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier=Modifier.testTag("bar-panel-cue").semantics {liveRegion=LiveRegionMode.Polite}
                        )
                        if (!compactHeight) {
                        val latest by rememberUpdatedState(state)
                        // Level 0 while paused (waveformLevel), so the bars settle to dots and the timer stops: nothing animates forever.
                        Waveform(
                            level={waveformLevel(latest.phase,latest.paused,latest.level)},
                            active=state.phase==StudioPhase.RECORDING && !state.paused,
                            modifier=Modifier.fillMaxWidth().height(36.dp).testTag("bar-waveform"),
                            color=BabbleScribe.colors.recording,
                        )
                        }
                    }
                }
            } else if(panels && barBanner(state)) {
                // Dismiss hides this phase of this take only: the next phase (processing, then the result) shows again.
                var dismissed by rememberSaveable(state.sessionId,state.phase) {mutableStateOf(false)}
                // A take with no speech needs no action: its banner goes by itself, instead of staying on every screen until the next take (W-021).
                val expiresMs=errorBannerLifetimeMs(state)
                if(expiresMs!=null)LaunchedEffect(state.sessionId,state.phase) {kotlinx.coroutines.delay(expiresMs);dismissError(state.sessionId)}
                if(!dismissed)Surface(modifier=Modifier.weight(1f, fill = false), color=MaterialTheme.colorScheme.primaryContainer) {
                    Row(Modifier.fillMaxWidth().clearOfSideEdges().verticalScroll(rememberScrollState()).padding(horizontal=16.dp,vertical=5.dp).testTag("bar-banner"),verticalAlignment=Alignment.CenterVertically) {
                        if(state.phase==StudioPhase.PROCESSING)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        else Icon(when(state.phase) {StudioPhase.ERROR->Icons.Rounded.ErrorOutline;else->Icons.Rounded.CheckCircle},null,Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(if(state.phase==StudioPhase.PROCESSING)state.message.ifBlank {stringResource(R.string.bar_banner_processing)} else userText(androidx.compose.ui.platform.LocalContext.current,state.message),
                            Modifier.weight(1f).semantics {liveRegion=LiveRegionMode.Polite}.testTag("bar-banner-text"),style=MaterialTheme.typography.bodySmall)
                        if(state.phase in setOf(StudioPhase.READY,StudioPhase.ERROR))TextButton({navigate("studio")}) {Text(stringResource(R.string.bar_banner_open))}
                        TextButton({dismissed=true;if(state.phase==StudioPhase.ERROR)dismissError(state.sessionId)},Modifier.testTag("bar-banner-dismiss")) {Text(stringResource(R.string.bar_banner_dismiss))}
                    }
                }
            }
            HorizontalDivider(color=BabbleScribe.colors.hairline)
            val itemColors=ShortNavigationBarItemDefaults.colors(
                selectedIconColor=MaterialTheme.colorScheme.primary,selectedTextColorTopIconPosition=MaterialTheme.colorScheme.primary,selectedTextColorStartIconPosition=MaterialTheme.colorScheme.primary,
                selectedIndicatorColor=MaterialTheme.colorScheme.primaryContainer,
                unselectedIconColor=MaterialTheme.colorScheme.onSurfaceVariant,unselectedTextColor=MaterialTheme.colorScheme.onSurfaceVariant)
            val home=stringResource(R.string.bar_home)
            val notes=stringResource(R.string.bar_notes)
            val settings=stringResource(R.string.bar_settings)
            // Material's short navigation bar: Home, Notes, one large Record button, Settings.
            // Material keeps the buttons clear of a side cutout and side navigation buttons; the surface reaches the edge.
            ShortNavigationBar(Modifier.testTag("bottom-bar"),containerColor=MaterialTheme.colorScheme.surface) {
                BarSlots.forEach {slot->
                    when(slot) {
                        BarSlot.RECORD->Box(Modifier.fillMaxHeight(),contentAlignment=Alignment.Center) {
                            HoldToRecordButton(state,start,stop,cancel,lock,pause,lockByTap,{navigate(Routes.MEETING)},{interacted();confirmDiscard=true})
                        }
                        else->{
                            val (route,label,icon)=when(slot) {
                                BarSlot.HOME->Triple(BarItem.HOME.route,home,Icons.Rounded.Home)
                                BarSlot.NOTES->Triple(BarItem.NOTES.route,notes,Icons.AutoMirrored.Rounded.Notes)
                                else->Triple(BarItem.SETTINGS.route,settings,Icons.Rounded.Settings)}
                            ShortNavigationBarItem(selected=navSelected(screen,route),onClick={navigate(route)},icon={Icon(icon,null)},
                                label={BarLabel(label)},
                                colors=itemColors)
                        }
                    }
                }
            }
        }
    }
}

/** The compact panel's primary button: copying happens only for a quick capture, and a meeting ends rather than stops. */
internal fun compactStopLabel(state:StudioState):Int=when {
    state.source=="meeting"->R.string.bar_panel_end_meeting
    // Floating mic and keyboard takes are inserted into the field, not copied; only the bar and Recorder copy.
    state.quickCapture && state.source=="studio"->R.string.bar_panel_stop_copy
    else->R.string.bar_panel_stop
}

/**
 * The processing and result banner above the bar. Every studio take gets it (not only a quick capture), and any take that is processing.
 * A keyboard or floating mic result has its own surface, so it does not show here once it is done.
 */
internal fun barBanner(state:StudioState)=when(state.phase) {
    StudioPhase.PROCESSING->true
    StudioPhase.READY,StudioPhase.ERROR->state.quickCapture || state.source=="studio"
    else->false
}

/** How long the banner of a take that heard nothing stays; null for every banner that needs the user (a failure with a retry, a result). */
internal fun errorBannerLifetimeMs(state:StudioState):Long?=
    if(state.phase==StudioPhase.ERROR && state.failure?.fault==StudioFault.NO_SPEECH) NO_SPEECH_BANNER_MS else null
internal const val NO_SPEECH_BANNER_MS=15_000L

/** True when a drag left by [dx] pixels and [dy] (negative is up) is a cancel: sideways travel must win only while the drag drifts upward. */
internal fun swipeLeftWins(dx:Float,dy:Float)=dy>=0f || kotlin.math.abs(dx)>kotlin.math.abs(dy)

/** Bar labels shrink to fit but never below this size. */
internal const val BAR_LABEL_MIN_SP=9
/**
 * One bar label. The slot is a quarter of the width, so the label keeps 4 dp of air on each side and shrinks rather than touch the window edge or lose
 * its last letters. The smallest size is [BAR_LABEL_MIN_SP] in dp whatever the text scale: at 200 percent a 9 sp floor is 18 dp, and a long word such as
 * "Configurações" cannot fit a quarter of 320 dp at that size.
 */
@Composable private fun BarLabel(label:String) {
    val style=MaterialTheme.typography.labelMedium
    val scale=androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceAtLeast(1f)
    Text(label,Modifier.padding(horizontal=4.dp),style=style,maxLines=1,textAlign=androidx.compose.ui.text.style.TextAlign.Center,
        autoSize=TextAutoSize.StepBased(minFontSize=(BAR_LABEL_MIN_SP/scale).sp,maxFontSize=style.fontSize))
}

/** The four bar slots in order. Record is the only slot that is not a destination. */
internal enum class BarSlot {HOME,NOTES,RECORD,SETTINGS}
internal val BarSlots=BarSlot.entries.toList()

/** Which tab is lit for a screen, read from the routing table: Insights belongs to Notes, Models to Settings. */
internal fun navSelected(screen:String,route:String):Boolean {
    val item=BarItem.entries.firstOrNull {it.route==route} ?: return screen==route
    return Routes.barItem(screen)==item
}

private const val BUTTON_CIRCLE=0.5f
private const val BUTTON_SQUIRCLE=0.32f

@OptIn(ExperimentalComposeUiApi::class)
@Composable private fun HoldToRecordButton(state:StudioState,start:()->Boolean,stop:()->Unit,cancel:()->Unit,lock:()->Unit,pause:()->Unit,lockByTap:()->Unit,openMeeting:()->Unit,askDiscard:()->Unit) {
    val phase=state.phase
    val density=LocalDensity.current.density
    val haptic=LocalHapticFeedback.current
    val pausing by rememberUpdatedState(pause)
    val currentState by rememberUpdatedState(state)
    // Stable handlers: entering RECORDING must not cancel the finger that started it.
    val begin by rememberUpdatedState(start)
    val finish by rememberUpdatedState(stop)
    val abort by rememberUpdatedState(cancel)
    val locking by rememberUpdatedState(lock)
    val tapLocking by rememberUpdatedState(lockByTap)
    val meeting by rememberUpdatedState(openMeeting)
    val discarding by rememberUpdatedState(askDiscard)
    val currentPhase by rememberUpdatedState(phase)
    val actions=remember {
        object:BarMicActions {
            override fun start()=begin()
            override fun stop()=finish()
            override fun cancel()=abort()
            override fun lockByTap()=tapLocking()
            override fun lock()=locking()
        }
    }
    val gesture=remember {BarMicGesture(actions)}
    var downX by remember {mutableStateOf(0f)}
    var downY by remember {mutableStateOf(0f)}
    var keyboardCapture by remember {mutableStateOf(false)}
    val description=stringResource(R.string.bar_mic_description)
    val stateText=stringResource(when {
        phase==StudioPhase.RECORDING && state.paused->R.string.bar_mic_state_paused
        phase==StudioPhase.RECORDING && state.locked->R.string.bar_mic_state_locked
        phase==StudioPhase.RECORDING->R.string.bar_mic_state_recording
        phase==StudioPhase.PROCESSING->R.string.bar_mic_state_working
        else->R.string.bar_mic_state_ready})
    val dictate=stringResource(R.string.bar_mic_action_dictate)
    val recordMeeting=stringResource(R.string.bar_mic_action_meeting)
    val pauseLabel=stringResource(if(state.paused)R.string.bar_mic_action_resume else R.string.bar_mic_action_pause)
    val stopLabel=stringResource(R.string.bar_mic_action_stop)
    val discardLabel=stringResource(R.string.bar_mic_action_discard)
    // The same corner rule as MicOrb: a circle while recording, a squircle otherwise. Both read reduce motion and snap when it is on.
    val reduced=rememberReducedMotion()
    val corner by animateFloatAsState(if(phase==StudioPhase.RECORDING)BUTTON_CIRCLE else BUTTON_SQUIRCLE,BabbleMotion.button(reduced),label="bar-mic-corner")
    val fill by animateColorAsState(if(phase==StudioPhase.RECORDING)BabbleScribe.colors.recording else MaterialTheme.colorScheme.primary,BabbleMotion.effects(reduced),label="bar-mic-fill")
    Surface(shape=RoundedCornerShape((56f*corner).dp),color=fill,
        contentColor=MaterialTheme.colorScheme.onPrimary,
        modifier=Modifier.size(56.dp).testTag("quick-record-button")
            .semantics {
                contentDescription=description
                role=Role.Button
                stateDescription=stateText
                if(phase==StudioPhase.PROCESSING)disabled()
                customActions=when(phase) {
                    StudioPhase.RECORDING->if(state.source=="meeting")listOf(
                        CustomAccessibilityAction(pauseLabel) {pausing();true},
                        CustomAccessibilityAction(stopLabel) {finish();true})
                    else listOf(
                        CustomAccessibilityAction(pauseLabel) {pausing();true},
                        CustomAccessibilityAction(stopLabel) {finish();true},
                        CustomAccessibilityAction(discardLabel) {discarding();true})
                    StudioPhase.PROCESSING->emptyList()
                    else->listOf(
                        CustomAccessibilityAction(dictate) {gesture.click(currentPhase)},
                        CustomAccessibilityAction(recordMeeting) {meeting();true})
                }
                // TalkBack activation starts and locks, then stops, instead of requiring a hold.
                onClick(label=if(phase==StudioPhase.RECORDING)stopLabel else dictate) {gesture.click(currentPhase)}
            }
            .onKeyEvent {event->
                if(event.key !in setOf(Key.Spacebar,Key.Enter))false
                else {
                    if(event.type==KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount==0 && !keyboardCapture) {if(currentPhase==StudioPhase.RECORDING && currentState.locked)finish() else keyboardCapture=begin()}
                    if(event.type==KeyEventType.KeyUp && keyboardCapture) {keyboardCapture=false;if(!currentState.locked)finish()}
                    true
                }
            }.focusable()
            .pointerInteropFilter {event->
                when(event.actionMasked) {
                    MotionEvent.ACTION_DOWN->{
                        downX=event.x;downY=event.y
                        gesture.down(event.eventTime,currentPhase,currentState.locked)
                    }
                    MotionEvent.ACTION_MOVE->{
                        val dx=event.x-downX;val dy=event.y-downY
                        if(dy<=-72*density) {if(gesture.swipeUp())haptic.performHapticFeedback(HapticFeedbackType.LongPress)}
                        // A drag that drifts upward must be mostly sideways to cancel; a down-left drag cancels as before.
                        else if(dx<=-96*density && swipeLeftWins(dx,dy)) {if(gesture.swipeLeft())haptic.performHapticFeedback(HapticFeedbackType.LongPress)}
                        true
                    }
                    MotionEvent.ACTION_UP->{gesture.up(event.eventTime,currentState.locked);true}
                    MotionEvent.ACTION_CANCEL->{gesture.cancel(currentState.locked);true}
                    else->false
                }
            }
            ) {
        Box(contentAlignment=Alignment.Center) {
            if(phase==StudioPhase.PROCESSING)CircularProgressIndicator(Modifier.size(24.dp),color=MaterialTheme.colorScheme.onPrimary,strokeWidth=2.dp)
            else Icon(if(phase==StudioPhase.RECORDING)if(state.locked)Icons.Rounded.Stop else Icons.Rounded.LockOpen else Icons.Rounded.Mic,null,Modifier.size(26.dp))
        }
    }
    DisposableEffect(Unit) {onDispose {gesture.dispose(currentState.locked);if(keyboardCapture) {stopKeyboardTakeOnLeave(true,currentState.locked,actions);keyboardCapture=false}}}
}
