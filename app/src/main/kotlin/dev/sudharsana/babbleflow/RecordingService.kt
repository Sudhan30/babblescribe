package dev.sudharsana.babbleflow

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChangedBy

/** Process wide facts about the voice keyboard. The IME runs in the app process, so plain fields are enough. */
object VoiceKeyboardPresence {
    @Volatile var showing=false;private set
    @Volatile var ownedSession:String?=null
    /** A keyboard take whose keyboard was destroyed mid take. Still owned (no clipboard copy) but the notification is posted. */
    @Volatile var orphanedSession:String?=null
    fun show(visible:Boolean) {if(showing!=visible) {showing=visible;DictationOverlayService.instance?.refreshMasterEnabled()}}
    fun owns(id:String)=id.isNotBlank() && ownedSession==id
    fun notifies(id:String)=!owns(id) || orphanedSession==id
}

/** The "Transcript ready" or "needs attention" notification, shared by the service and the voice keyboard. */
internal fun postResultNotification(c:Context,state:StudioState,title:String?=null,text:String?=null) {
    val channel="recording"
    runCatching {
        val manager=c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(channel,c.getString(R.string.recording_channel_name),NotificationManager.IMPORTANCE_LOW).apply {setShowBadge(false)})
        // A saved take opens its own note: the Recorder shows whatever take is newest. The data keeps one note's intent apart from another's.
        val note=state.entryId?.takeIf {state.phase==StudioPhase.READY && state.source!="meeting"}
        val target=if(note!=null)Intent(c,OpenNoteActivity::class.java).setData(android.net.Uri.fromParts("note",note,null)).putExtra(OpenNoteActivity.EXTRA_NOTE,note).putExtra(OpenNoteActivity.EXTRA_RETRY,state.cleanupRetry)
            else Intent(c,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if(note==null) {if(state.source=="meeting")target.putExtra("screen",Routes.MEETING) else target.putExtra("screen","studio")}
        val open=PendingIntent.getActivity(c,40,target,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Tagged with the note, so deleting that note takes its notice away (StaleNotices).
        manager.notify(state.entryId,StaleNotices.RECORDING_RESULT,NotificationCompat.Builder(c,channel).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title ?: c.getString(if(state.phase==StudioPhase.READY)R.string.recording_notify_ready_title else R.string.recording_notify_attention_title))
            .setContentText(text ?: state.text?.warning?.let {UserText.show(c,it)} ?: c.getString(if(state.phase==StudioPhase.READY)R.string.recording_notify_open_copy else R.string.recording_notify_open_retry))
            .setContentIntent(open).setAutoCancel(true).setSilent(true).build())
    }
}

object AppVisibility {
    private val activities=java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.app.Activity,Boolean>())
    @Synchronized fun visible(activity:android.app.Activity,value:Boolean) {
        if(value)activities.add(activity) else activities.remove(activity)
        DictationOverlayService.instance?.refreshMasterEnabled()
    }
    val isVisible:Boolean @Synchronized get()=activities.isNotEmpty()
}

/** Android refused to start the recording service, for example from the background. The take ends in ERROR with [MESSAGE]. */
class ForegroundStartRefused(cause:Throwable?=null):RuntimeException(MESSAGE,cause) {
    companion object {const val MESSAGE="Android did not let BabbleScribe record from the background. Try again."}
}

/** Starts the recording service. ForegroundServiceStartNotAllowedException is an IllegalStateException; a microphone start can also raise SecurityException. */
internal fun startRecordingService(c:Context) {
    try {ContextCompat.startForegroundService(c,Intent(c,RecordingService::class.java))}
    catch(e:IllegalStateException) {throw ForegroundStartRefused(e)}
    catch(e:SecurityException) {throw ForegroundStartRefused(e)}
}

/** One application-scoped session. The FGS owns its operating lifetime, UIs only send commands. */
object RecordingRuntime {
    @Volatile private var controller:StudioController?=null
    /** The session if one exists, without making one. No session means the Private session switch cannot be on. */
    fun peek():StudioController?=controller
    /** Test only: makes [c] the session the app-wide readers (Tidy, Rewrite, Suggest title) look at. Pass null to clear. */
    internal fun installForTest(c:StudioController?) {controller=c}
    fun get(c:Context):StudioController=controller ?: synchronized(this) {
        controller ?: StudioController(c.applicationContext,TranscriptRepository.get(c),audioFactory={
            object:StudioAudioSource {
                private val capture=AndroidStudioAudio(c.applicationContext)
                override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {
                    val state=get(c).state.value
                    val meeting=get(c).meetingCapture()
                    val history=TranscriptRepository.get(c)
                    // A meeting is always kept; a dictation only while history stays on.
                    capture.configure(state.sessionId,meeting!=null || history.policy(state.privateResult).enabled,meeting) {meeting!=null || history.policy().enabled}
                    // Fallback B for the voice keyboard: no microphone foreground service, because Android may refuse one
                    // started from an input method (device gate G1). Recording is only safe while the keyboard panel is
                    // showing, so the session stops it on hide, screen off and destroy. Every take that enters PROCESSING (at Stop, Retry,
                    // a recovered recording, polishing again) asks for the data sync service and its wake lock through processingStarted. Stop, the language pair take and the
                    // frozen language Retry ask as soon as the phase changes and again in process(); Retry, a recovered recording and polishing again ask once.
                    if(meeting!=null) {
                        // A meeting starts the service only after the microphone is open: a start that fails (no storage, microphone busy) then never
                        // creates a service that would have to be promoted as something else. A refused service start keeps the audio (startRefused).
                        startMeetingCapture(capture,c,{refused->get(c).startRefused(refused)},onLevel,onComplete,onError)
                        return
                    }
                    if(state.source!="keyboard")startRecordingService(c)
                    capture.start(onLevel,onComplete,onError)
                }
                override fun stop()=capture.stop()
                override fun cancel()=capture.cancel()
                override fun pause()=capture.pause()
                override fun resume()=capture.resume()
            }
        },processingStarted={
            // Every source asks, so a start Android refuses (from the background, say) is never allowed to throw into the take. The service promotes itself again on a repeat start.
            runCatching {ContextCompat.startForegroundService(c,Intent(c,RecordingService::class.java))}}).also {controller=it}
    }
}

/**
 * The partial wake lock held while a take is PROCESSING, so the CPU keeps working with the screen off. Unlike [MeetingWakeLock] it has no flag: it is on
 * whenever the service promotes a PROCESSING take. It is time capped, and [release] is safe from any exit path. The cap runs from the first [acquire];
 * a repeat call while the lock object exists never extends it, so a long progress run cannot hold the CPU for ever.
 */
internal class ProcessingWakeLock(private val context:Context) {
    private var lock:android.os.PowerManager.WakeLock?=null
    /** Never throws: a lock that cannot be taken (no WAKE_LOCK permission, say) must not be mistaken for a refused service start. */
    @Synchronized fun acquire() {
        if(lock!=null)return
        runCatching {
            val manager=context.getSystemService(android.os.PowerManager::class.java) ?: return@runCatching
            lock=manager.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"babblescribe:processing").apply {
                setReferenceCounted(false)
                acquire(TIMEOUT_MS)
            }
        }
    }
    @Synchronized fun release() {
        lock?.let {if(it.isHeld)it.release()}
        lock=null
    }
    companion object {const val TIMEOUT_MS=2L*60*60_000}
}

class RecordingService:Service() {
    companion object {
        /** Test seam: replaces the call that promotes the service to the foreground, so a test can make Android refuse it. */
        @Volatile internal var foregroundStarter:((RecordingService,Int,android.app.Notification,Int)->Unit)?=null
    }
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val channel="recording"
    private val notificationId=42
    private lateinit var controller:StudioController
    private var originalSessionId=""
    private lateinit var wakeLock:MeetingWakeLock
    private lateinit var processingLock:ProcessingWakeLock
    /** Set once the service is ending, so a late notification update can never take the wake lock again after it was released. */
    private var closing=false
    /** Set by the first promotion Android accepted. A later promotion that fails on this instance while the take is processing never ends it (see [showOrEnd]). */
    private var promoted=false
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate() {
        super.onCreate();controller=RecordingRuntime.get(this);originalSessionId=controller.state.value.sessionId;wakeLock=MeetingWakeLock(this);processingLock=ProcessingWakeLock(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel,getString(R.string.recording_channel_name),NotificationManager.IMPORTANCE_LOW).apply {setShowBadge(false)})
        if(!showOrEnd(controller.state.value,inCreate=true))return
        scope.launch {
            controller.state.distinctUntilChangedBy {listOf(it.phase,it.paused,it.message,it.sessionId)}.collect {state->
                if(state.phase in setOf(StudioPhase.RECORDING,StudioPhase.PROCESSING)) {showOrEnd(state)}
                else {
                    wakeLock.release();processingLock.release()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    if(state.phase in setOf(StudioPhase.READY,StudioPhase.ERROR) && !AppVisibility.isVisible && VoiceKeyboardPresence.notifies(state.sessionId)) {
                        if(VoiceKeyboardPresence.owns(state.sessionId))postResultNotification(this@RecordingService,state,getString(R.string.vk_notify_kept_title),getString(R.string.vk_notify_orphan_text))
                        else postResultNotification(this@RecordingService,state)
                    }
                    stopSelf()
                }
            }
        }
    }
    private fun open()=PendingIntent.getActivity(this,40,Intent(this,MainActivity::class.java).putExtra("screen",if(controller.state.value.source=="meeting")Routes.MEETING else "studio")
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun action(name:String)=PendingIntent.getService(this,name.hashCode(),Intent(this,RecordingService::class.java).setAction(name),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    /** While recording the chronometer shows the time, so the body never carries a duration that would freeze at post time. Paused has no chronometer, so it keeps the time. */
    private fun recordingBody(state:StudioState)=if(state.paused)getString(R.string.recording_notify_paused_text,recordingTime(state.durationMs)) else getString(R.string.recording_notify_tap_open)
    /** The ongoing notice for [state]. A private or ephemeral take that is processing gets a fixed body and a secret lock screen visibility. */
    private fun notice(state:StudioState):android.app.Notification {
        val recording=state.phase==StudioPhase.RECORDING
        val meeting=recording && state.source=="meeting"
        // Nothing about a private or ephemeral take that is processing may show on the lock screen.
        val hidden=state.phase==StudioPhase.PROCESSING && state.privateResult
        val builder=NotificationCompat.Builder(this,channel).setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(if(meeting)if(state.paused)R.string.recording_notify_title_meeting_paused else R.string.recording_notify_title_meeting else if(recording)if(state.paused)R.string.recording_notify_title_paused else R.string.recording_notify_title_recording else if(state.stage==StudioStage.CLEANING)R.string.recording_notify_title_polishing else R.string.recording_notify_title_transcribing))
            // A private or ephemeral take that is processing shows a fixed body: the progress message could name a language, a step or a field.
            .setContentText(if(recording)recordingBody(state) else if(hidden)getString(R.string.recording_notify_tap_open) else state.message)
            .setContentIntent(open()).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE).setVisibility(if(hidden)NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE)
        if(recording) {
            if(!state.paused)builder.setWhen(System.currentTimeMillis()-state.durationMs).setUsesChronometer(true)
            builder.addAction(0,getString(if(state.paused)R.string.recording_notify_action_resume else R.string.recording_notify_action_pause),action("pause"))
                .addAction(0,getString(if(meeting)R.string.recording_notify_action_end else R.string.recording_notify_action_stop),action("stop"))
        }
        return builder.build()
    }
    private fun show(state:StudioState,forcedType:Int?=null) {
        val recording=state.phase==StudioPhase.RECORDING
        val meeting=recording && state.source=="meeting"
        val type=forcedType ?: if(recording)ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        val promote=foregroundStarter
        val notice=notice(state)
        if(promote!=null)promote(this,notificationId,notice,type)
        else if(Build.VERSION.SDK_INT>=29)startForeground(notificationId,notice,type) else startForeground(notificationId,notice)
        promoted=true
        // Only after Android accepted the promotion: a refused start never holds the CPU awake.
        if(meeting && !closing)wakeLock.acquire()
        // Held for the whole of processing, released the moment the take is anything else (a new recording, READY, ERROR).
        if(state.phase==StudioPhase.PROCESSING && !closing)processingLock.acquire() else processingLock.release()
    }
    /**
     * A start Android refuses must not crash the process. [inCreate] is the first promotion, before any take could have been saved. Returns false when the service stopped itself.
     * A repeat promotion of a take that is processing, on an instance that was already promoted, never ends the service: Android keeps it in the foreground as it was, so
     * the take stays protected and keeps its wake lock (a redundant start could never end a working service before the processing service existed). Every Stop sends
     * at least two starts, so this matters. Only an instance that was never promoted, or a take still being recorded (it must be stopped so its audio is saved), ends.
     */
    private fun showOrEnd(state:StudioState,inCreate:Boolean=false):Boolean {
        try {show(state);return true}
        catch(e:IllegalStateException) {return keepOrEnd(state,e,inCreate)}
        catch(e:SecurityException) {return keepOrEnd(state,e,inCreate)}
    }
    private fun keepOrEnd(state:StudioState,cause:Exception,inCreate:Boolean):Boolean {
        if(promoted && state.phase==StudioPhase.PROCESSING) {
            // The first promotion may have been the microphone one, so the lock may not be held yet: take it now, it is time capped and released with the take.
            if(!closing)processingLock.acquire()
            // The notice of the first promotion may still say Recording (with buttons that now do nothing, and a visibility that is not secret for a private take):
            // update it in place for this state. This only posts, it does not promote.
            runCatching {getSystemService(NotificationManager::class.java).notify(notificationId,notice(state))}
            return true
        }
        refused(state,cause,inCreate)
        return false
    }
    private fun refused(state:StudioState,cause:Exception,inCreate:Boolean) {
        // A meeting session never uses the data sync type, not even for this fallback: it has no microphone to give up, so it just ends.
        if(cause is SecurityException && state.source!="meeting") {
            // The service was started with startForegroundService, and from Android 14 it must reach startForeground or the
            // system raises its own exception. A data sync promotion needs no microphone capability, so it is the one that can
            // still succeed; the notification is removed again at once.
            runCatching {show(state,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);stopForeground(STOP_FOREGROUND_REMOVE)}
        }
        closing=true;wakeLock.release();processingLock.release()
        if(state.phase==StudioPhase.RECORDING) {
            // At the first promotion nothing is saved yet, so the take ends in ERROR and the mic is released. In the middle of a
            // take (Pause or Resume) stop it normally, so the parts saved so far stay recoverable in Recordings.
            if(inCreate)controller.startRefused(ForegroundStartRefused(cause))
            else {
                // The service ends before the take is handed on. Handing it on can start the service again (processing asks for it), and a start that
                // reached this instance after its foreground notice was removed would owe a startForeground it can no longer make, which Android punishes
                // by crashing the app. A fresh service is made for the new start instead.
                stopSelf();controller.stop(measured=false,fromService=true)
            }
        }
        stopSelf()
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        when(intent?.action) {"stop"->controller.stop();"pause"->controller.pauseResume()}
        // Every startForegroundService must reach startForeground, also on a service that is already running (a Retry or a keyboard take after Stop starts
        // it again). While a take is processing, promote again as the data sync type: the call is harmless when repeated.
        val now=controller.state.value
        if(now.phase==StudioPhase.PROCESSING && !closing)showOrEnd(now)
        return START_NOT_STICKY
    }
    /**
     * Android gave this service's time budget to someone else. What was captured is kept: a take being recorded is stopped (as [onDestroy] does), so the
     * audio is saved and recoverable, never cancelled. A take that is only processing is left alone, whatever its audio: Android only requires the service to stop. The scope ends first so no
     * late state update can promote the service again after the timeout. When the app is not on screen a short notice says what happened.
     */
    override fun onTimeout(startId:Int,fgsType:Int) {
        closing=true;wakeLock.release();processingLock.release();scope.cancel()
        // The service ends before the take is handed on, for the reason given in [refused]: stopping the take can ask for the service again.
        stopForeground(STOP_FOREGROUND_REMOVE);stopSelf()
        val state=controller.state.value
        val mine=state.sessionId==originalSessionId
        val recording=state.phase==StudioPhase.RECORDING && mine
        // A service of an older session must not touch a newer take (as onDestroy), so it leaves the controller alone.
        // A take that is only processing is left alone, whatever its audio: Android only requires the service to stop. Cancelling would lose a keyboard
        // take's insertion (history on) or its words (temporary audio), and a keyboard take processed with no service at all before this one existed.
        if(recording)controller.stop(measured=false,fromService=true) else if(mine && state.phase!=StudioPhase.PROCESSING)controller.cancel()
        if(recording && !AppVisibility.isVisible)postResultNotification(this,controller.state.value,getString(R.string.recording_timeout_title),getString(R.string.recording_timeout_text))
    }
    override fun onDestroy() {closing=true;wakeLock.release();processingLock.release();if(controller.state.value.phase==StudioPhase.RECORDING && controller.state.value.sessionId==originalSessionId)controller.stop(measured=false,fromService=true);scope.cancel();super.onDestroy()}
}
