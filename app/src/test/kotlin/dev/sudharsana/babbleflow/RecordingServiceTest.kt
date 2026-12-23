package dev.sudharsana.babbleflow

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ServiceInfo
import android.view.View
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class RecordingServiceTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private lateinit var controller:StudioController
    private var service:RecordingService?=null
    private var overlay:DictationOverlayService?=null
    private var activity:Activity?=null
    private val runtimeField get()=RecordingRuntime::class.java.getDeclaredField("controller").apply {isAccessible=true}
    private class Mic:StudioAudioSource {
        var stops=0;var pauses=0;var resumes=0
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {onLevel(.5f,4000)}
        override fun stop() {stops++}
        override fun pause() {pauses++}
        override fun resume() {resumes++}
        override fun cancel() {}
    }
    private val mic=Mic()
    @Before fun setup() {
        // A take with saved audio schedules the voice sync worker. It is cancelled again in cleanup (see there).
        runCatching {androidx.work.WorkManager.initialize(app,androidx.work.Configuration.Builder().build())}
        app.appPrefs().edit().clear().putBoolean("use_local",false).commit()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS)
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"notification-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        controller=StudioController(app,repo,{mic},StudioSpeechProcessor {_,_->StudioText("Hello")},
            {StudioRoute(false,"whisper-large-v3","Fixture",ServerConfig("https://speech.example",allowNoKey=true))},{true})
        runtimeField.set(null,controller)
    }
    @After fun cleanup() {
        // The voice sync worker has a network constraint, so WorkManager starts a constraint tracker on a background thread. Cancel the work and wait for it, so no
        // tracker is left running when the Robolectric sandbox is torn down (it would fail whichever class runs next in the fork).
        // androidx.work:work-testing (WorkManagerTestInitHelper) is not a dependency, and adding one needs its own PR.
        runCatching {androidx.work.WorkManager.getInstance(app).cancelAllWork().result.get(10,java.util.concurrent.TimeUnit.SECONDS)}
        activity?.let {AppVisibility.visible(it,false)}
        overlay?.onDestroy();service?.onDestroy();controller.close();runtimeField.set(null,null)
    }
    private fun idle()=shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
    @Test fun `notification exposes pause resume and stop for the same background session`() {
        controller.start(copyOnReady=true);controller.lock();controller.onHidden()
        val running=Robolectric.buildService(RecordingService::class.java).create().get();service=running;idle()
        val notification=shadowOf(running).lastForegroundNotification
        assertTrue(notification.actions.any {it.title.toString()=="Pause"})
        assertTrue(notification.actions.any {it.title.toString()=="Stop & Transcribe"})
        assertTrue(notification.flags and android.app.Notification.FLAG_ONGOING_EVENT!=0)
        running.onStartCommand(Intent().setAction("pause"),0,1);idle()
        assertTrue(controller.state.value.paused);assertEquals(1,mic.pauses)
        assertTrue(shadowOf(running).lastForegroundNotification.actions.any {it.title.toString()=="Resume"})
        running.onStartCommand(Intent().setAction("pause"),0,2);idle()
        assertFalse(controller.state.value.paused);assertEquals(1,mic.resumes)
        running.onStartCommand(Intent().setAction("stop"),0,3)
        running.onStartCommand(Intent().setAction("stop"),0,4)
        assertEquals(1,mic.stops);assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
    }
    @Test fun `the body never holds a frozen duration while recording but keeps it when paused`() {
        controller.start(copyOnReady=true);idle()
        val running=Robolectric.buildService(RecordingService::class.java).create().get();service=running;idle()
        val live=shadowOf(running).lastForegroundNotification
        assertFalse(live.extras.getString(android.app.Notification.EXTRA_TEXT)!!.contains("captured"))
        assertTrue(live.extras.getBoolean(android.app.Notification.EXTRA_SHOW_CHRONOMETER))
        running.onStartCommand(Intent().setAction("pause"),0,1);idle()
        assertTrue(shadowOf(running).lastForegroundNotification.extras.getString(android.app.Notification.EXTRA_TEXT)!!.contains("captured"))
    }
    @Test fun `a notification action with no live take does nothing and a service that dies mid take stops it once`() {
        val idleService=Robolectric.buildService(RecordingService::class.java).create().get();service=idleService;idle()
        idleService.onStartCommand(Intent().setAction("stop"),0,1);idleService.onStartCommand(Intent().setAction("pause"),0,2)
        assertEquals(0,mic.stops);assertEquals(0,mic.pauses);assertEquals(StudioPhase.IDLE,controller.state.value.phase)
        service=null
        controller.start(copyOnReady=true);idle()
        val running=Robolectric.buildService(RecordingService::class.java).create().get();idle()
        running.onDestroy()
        assertEquals(1,mic.stops);assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
    }
    @Test fun `an old service going away never stops a newer take`() {
        controller.start(copyOnReady=true);idle()
        val old=Robolectric.buildService(RecordingService::class.java).create().get();idle()
        controller.cancel();controller.start(copyOnReady=true);idle()
        old.onDestroy()
        assertEquals(0,mic.stops);assertEquals(StudioPhase.RECORDING,controller.state.value.phase)
    }
    @Test fun `a timeout for an old session never stops or cancels a newer take`() {
        controller.start(copyOnReady=true);idle()
        val old=Robolectric.buildService(RecordingService::class.java).create().get();service=old;idle()
        controller.cancel();controller.start(copyOnReady=true);idle()
        old.onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);idle()
        assertEquals(0,mic.stops);assertEquals(StudioPhase.RECORDING,controller.state.value.phase)
    }
    @Test fun `the system timing out the microphone service ends the take instead of leaving it recording`() {
        controller.start(copyOnReady=true);idle()
        val running=Robolectric.buildService(RecordingService::class.java).create().get();service=running;idle()
        running.onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);idle()
        // G-007: the take is stopped and handed on, never cancelled, so what was captured is kept.
        assertEquals(1,mic.stops)
        assertNotEquals(StudioPhase.RECORDING,controller.state.value.phase)
        assertNotNull(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(43))
    }
    @Test fun `a timeout while the app is on screen saves the take without a notice`() {
        controller.start(copyOnReady=true);idle()
        val running=Robolectric.buildService(RecordingService::class.java).create().get();service=running;idle()
        val screen=Robolectric.buildActivity(Activity::class.java).setup().get();activity=screen;AppVisibility.visible(screen,true)
        running.onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);idle()
        assertEquals(1,mic.stops)
        assertNull(shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(43))
    }
    @Test fun `overlay hides and becomes untouchable inside BabbleScribe without stopping recording`() {
        val floating=Robolectric.buildService(DictationOverlayService::class.java).create().get();overlay=floating
        val appWindow=android.view.accessibility.AccessibilityWindowInfo.obtain().apply {
            shadowOf(this).setType(android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION)
            shadowOf(this).setActive(true)
            shadowOf(this).setRoot(android.view.accessibility.AccessibilityNodeInfo.obtain().apply {packageName="com.example.other"})
        }
        val keyboard=android.view.accessibility.AccessibilityWindowInfo.obtain().apply {shadowOf(this).setType(android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD)}
        shadowOf(floating).setWindows(listOf(appWindow,keyboard))
        DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply {isAccessible=true}.invoke(floating);idle()
        val view=DictationOverlayService::class.java.getDeclaredField("overlayView").apply {isAccessible=true}.get(floating) as View
        assertEquals(View.VISIBLE,view.visibility)
        controller.start();idle()
        val own=Robolectric.buildActivity(Activity::class.java).create().start().resume().get();activity=own
        AppVisibility.visible(own,true);idle()
        assertEquals(View.INVISIBLE,view.visibility)
        assertTrue((view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE!=0)
        assertEquals(StudioPhase.RECORDING,controller.state.value.phase);assertEquals(0,mic.stops)
        shadowOf(floating).setWindows(listOf(appWindow,keyboard))
        shadowOf(floating).setRootInActiveWindow(android.view.accessibility.AccessibilityNodeInfo.obtain().apply {packageName="com.example.other"})
        AppVisibility.visible(own,false);idle()
        assertEquals(View.VISIBLE,view.visibility)
        assertEquals(StudioPhase.RECORDING,controller.state.value.phase)
        shadowOf(floating).setWindows(listOf(appWindow))
        floating.onAccessibilityEvent(android.view.accessibility.AccessibilityEvent.obtain(android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED));idle()
        assertEquals(View.INVISIBLE,view.visibility)
        assertEquals(StudioPhase.RECORDING,controller.state.value.phase);assertEquals(0,mic.stops)
    }
    private fun readyTake(source:String):String {
        var done:((CapturedAudio)->Unit)?=null
        val capture=object:StudioAudioSource {
            override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete}
            override fun stop() {}
            override fun cancel() {}
        }
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"ready-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        controller.close()
        controller=StudioController(app,repo,{capture},StudioSpeechProcessor {_,_->StudioText("Hello there")},
            {StudioRoute(false,"whisper-large-v3","Fixture",ServerConfig("https://speech.example",allowNoKey=true))},{true})
        runtimeField.set(null,controller)
        controller.start(copyOnReady=true,source=source)
        done!!(CapturedAudio(TestPcm.speech1s()))
        waitFor(StudioPhase.READY)
        return controller.state.value.sessionId
    }
    private fun notified()=app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {it.id==43}
    @Test fun `a ready take owned by the voice keyboard posts no transcript ready notification`() {
        val id=readyTake("keyboard")
        VoiceKeyboardPresence.ownedSession=id
        try {
            service=Robolectric.buildService(RecordingService::class.java).create().get();idle()
            assertFalse(notified())
        } finally {VoiceKeyboardPresence.ownedSession=null}
    }
    @Test fun `unowned keyboard studio and overlay takes still post the notification`() {
        for(source in listOf("keyboard","studio","overlay")) {
            app.getSystemService(android.app.NotificationManager::class.java).cancelAll()
            readyTake(source)
            val running=Robolectric.buildService(RecordingService::class.java).create().get();idle()
            assertTrue(source,notified())
            running.onDestroy()
        }
    }

    // ---- a processing take keeps the foreground service and a time capped wake lock (reliability-03) ----
    private class Capture:StudioAudioSource {
        var done:((CapturedAudio)->Unit)?=null;var fail:((String)->Unit)?=null
        /** Runs when the controller stops the audio: a test reads what the service had already done by then. */
        var onStop:()->Unit={}
        override fun start(onLevel:(Float,Long)->Unit,onComplete:(CapturedAudio)->Unit,onError:(String)->Unit) {done=onComplete;fail=onError}
        override fun stop() {onStop()}
        override fun cancel() {}
    }
    private val types=mutableListOf<Int>()
    /** Every notice the service tried to promote with, newest last. */
    private val notices=mutableListOf<android.app.Notification>()
    /** The processing wake lock only: a meeting lock never counts. */
    private fun lockHeld():Boolean {
        val lock=ShadowPowerManager.getLatestWakeLock() ?: return false
        return shadowOf(lock).tag=="babblescribe:processing" && lock.isHeld
    }
    /** The speech step for a test that must hold a take in PROCESSING with its audio in hand. Released by [releaseSpeech], and always at the end of the test. */
    private val speechGate=java.util.concurrent.CountDownLatch(1)
    private fun releaseSpeech() {speechGate.countDown()}
    /** A take that has been stopped and is PROCESSING, with no service yet. [speech] decides how it ends. */
    private fun processingTake(capture:Capture,speech:StudioSpeechProcessor=StudioSpeechProcessor {_,_->StudioText("Hello there")},ephemeral:Boolean=false,privateSession:Boolean=false) {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"processing-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        controller.close()
        controller=StudioController(app,repo,{capture},speech,{StudioRoute(false,"whisper-large-v3","Fixture",ServerConfig("https://speech.example",allowNoKey=true))},{true})
        runtimeField.set(null,controller)
        if(privateSession)controller.setPrivateSessionForTest(true)
        controller.start(copyOnReady=true,source="keyboard",ephemeral=ephemeral);idle()
        controller.stop();idle()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        RecordingService.foregroundStarter={_,_,notice,type->types+=type;notices+=notice}
    }
    private fun processingService():RecordingService {
        val running=Robolectric.buildService(RecordingService::class.java).create().get();service=running;idle();return running
    }
    /**
     * The speech work runs on the real IO dispatcher inside the controller and has no test seam, so a take can only be seen to finish by letting the main
     * looper run until the result is posted back to it. This spins on the looper with no sleep and ends at once when the phase is reached; the deadline
     * is only a guard against a hang.
     */
    private fun waitFor(phase:StudioPhase) {
        val deadline=System.nanoTime()+30_000_000_000L
        while(controller.state.value.phase!=phase && System.nanoTime()<deadline) {idle();Thread.yield()}
        assertEquals(phase,controller.state.value.phase)
    }
    @After fun clearStarter() {RecordingService.foregroundStarter=null;releaseSpeech()}
    @Test fun `a service created while a take is processing promotes as data sync and holds a wake lock`() {
        processingTake(Capture());processingService()
        assertTrue("types $types",types.isNotEmpty() && types.all {it==ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC})
        assertTrue(lockHeld())
    }
    @Test fun `the wake lock is released when the take becomes READY`() {
        val capture=Capture();processingTake(capture);processingService();assertTrue(lockHeld())
        capture.done!!(CapturedAudio(TestPcm.speech1s()));waitFor(StudioPhase.READY)
        assertFalse(lockHeld())
    }
    @Test fun `the wake lock is released when the take becomes ERROR`() {
        val capture=Capture();processingTake(capture);processingService();assertTrue(lockHeld())
        capture.fail!!("The microphone stopped.");idle()
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        assertFalse(lockHeld())
    }
    @Test fun `the wake lock is released when Android times the service out`() {
        val running=run {processingTake(Capture());processingService()};assertTrue(lockHeld())
        running.onTimeout(1,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertFalse(lockHeld())
    }
    @Test fun `the wake lock is released when the service is destroyed`() {
        val running=run {processingTake(Capture());processingService()};assertTrue(lockHeld())
        running.onDestroy();service=null
        assertFalse(lockHeld())
    }
    @Test fun `the wake lock lets go on its own after its cap and a repeat start never extends it`() {
        processingTake(Capture());val running=processingService();assertTrue(lockHeld())
        // Most of the cap passes, a repeat start arrives (a Retry, say), then the cap passes: the lock must be gone, not renewed by the repeat start.
        ShadowSystemClock.advanceBy(Duration.ofMillis(ProcessingWakeLock.TIMEOUT_MS-60_000))
        assertTrue("still inside the cap",lockHeld())
        running.onStartCommand(Intent(),0,2);assertTrue(lockHeld())
        ShadowSystemClock.advanceBy(Duration.ofMillis(120_000))
        assertFalse("the cap ran from the first acquire",lockHeld())
    }
    @Test fun `a second start on a running service promotes it again while processing and never when finished`() {
        val capture=Capture();processingTake(capture);val running=processingService()
        val created=types.size;assertTrue(created>=1)
        running.onStartCommand(Intent(),0,2);assertEquals("promoted again",created+1,types.size)
        assertTrue(types.all {it==ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC})
        capture.done!!(CapturedAudio(TestPcm.speech1s()));waitFor(StudioPhase.READY)
        val before=types.size
        running.onStartCommand(Intent(),0,3);assertEquals("a finished take is not promoted",before,types.size)
    }
    @Test fun `a processing start that Android refuses does not crash and holds no lock`() {
        processingTake(Capture())
        RecordingService.foregroundStarter={_,_,_,_->throw IllegalStateException("not allowed from the background")}
        val running=processingService()
        assertFalse(lockHeld());assertTrue(shadowOf(running).isStoppedBySelf)
        assertEquals("the take itself carries on",StudioPhase.PROCESSING,controller.state.value.phase)
    }
    @Test fun `a repeat start that Android refuses never ends a service that already promoted or releases its lock`() {
        for(refusal in listOf<RuntimeException>(IllegalStateException("not allowed from the background"),SecurityException("no permission from the background"))) {
            types.clear();processingTake(Capture());val running=processingService();assertTrue(lockHeld())
            RecordingService.foregroundStarter={_,_,_,_->throw refusal}
            running.onStartCommand(Intent(),0,2)
            assertTrue("the lock stays: ${refusal.javaClass.simpleName}",lockHeld());assertFalse(shadowOf(running).isStoppedBySelf)
            assertEquals("the take carries on protected",StudioPhase.PROCESSING,controller.state.value.phase)
            // The service still works: a later start that Android accepts promotes it again.
            val before=types.size
            RecordingService.foregroundStarter={_,_,_,type->types+=type}
            running.onStartCommand(Intent(),0,3);assertEquals(before+1,types.size);assertTrue(lockHeld())
            running.onDestroy();service=null;releaseSpeech()
            assertFalse(lockHeld())
        }
    }
    @Test fun `a repeat promotion that is refused after a microphone promotion still holds the processing lock`() {
        val capture=Capture();val running=recordingService(capture)
        assertFalse(lockHeld())
        // The take moves on to processing and the data sync promotion is refused: the service keeps the microphone notice it has, and the take keeps its lock.
        RecordingService.foregroundStarter={_,_,_,type->if(type==ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)throw SecurityException("no data sync")}
        controller.stop();idle()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        assertTrue(lockHeld());assertFalse(shadowOf(running).isStoppedBySelf)
        // The notice the microphone promotion left must not go on saying Recording, with buttons that now do nothing.
        val notice=shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(42)
        assertEquals(app.getString(R.string.recording_notify_title_transcribing),notice.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertTrue(notice.actions==null || notice.actions.isEmpty())
        assertFalse(notice.extras.getBoolean(android.app.Notification.EXTRA_SHOW_CHRONOMETER))
    }
    /** A take that is RECORDING from the microphone service (not a keyboard take), with the service created for it. */
    private fun recordingService(capture:Capture):RecordingService {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"recording-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
        controller.close()
        controller=StudioController(app,repo,{capture},StudioSpeechProcessor {_,_->StudioText("Hello")},{StudioRoute(false,"whisper-large-v3","Fixture",ServerConfig("https://speech.example",allowNoKey=true))},{true})
        runtimeField.set(null,controller)
        controller.start(copyOnReady=true);idle()
        assertEquals(StudioPhase.RECORDING,controller.state.value.phase)
        return Robolectric.buildService(RecordingService::class.java).create().get().also {service=it;idle()}
    }
    @Test fun `a repromotion that is refused in the middle of a take ends the service before the take is stopped`() {
        val capture=Capture();val running=recordingService(capture)
        var endedAtStop:Boolean?=null
        capture.onStop={endedAtStop=shadowOf(running).isStoppedBySelf}
        // The microphone type is refused from now on (the app lost the right to the microphone); the data sync fallback is still allowed.
        RecordingService.foregroundStarter={_,_,_,type->if(type==ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)throw SecurityException("no microphone from the background")}
        running.onStartCommand(Intent().setAction("pause"),0,2);idle()
        assertEquals("the take was stopped",StudioPhase.PROCESSING,controller.state.value.phase)
        assertEquals("the service had already ended when the take was stopped",true,endedAtStop)
    }
    @Test fun `a timeout in the middle of a take ends the service before the take is stopped`() {
        val capture=Capture();val running=recordingService(capture)
        var endedAtStop:Boolean?=null
        capture.onStop={endedAtStop=shadowOf(running).isStoppedBySelf}
        running.onTimeout(1,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);idle()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        assertEquals(true,endedAtStop)
    }
    @Test fun `a wake lock that cannot be taken never ends the service`() {
        val blocked=object:android.content.ContextWrapper(app) {
            override fun getSystemService(name:String):Any? =
                if(name==android.content.Context.POWER_SERVICE)throw SecurityException("no WAKE_LOCK") else super.getSystemService(name)
        }
        // Taking the lock fails quietly: inside the service this call sits in the promotion's try block, where a throw would read as a refused start.
        ProcessingWakeLock(blocked).acquire()
    }
    @Test fun `a processing keyboard take whose audio is not saved survives the service timing out`() {
        val capture=Capture()
        processingTake(capture,StudioSpeechProcessor {_,_->speechGate.await(30,java.util.concurrent.TimeUnit.SECONDS);StudioText("Hello there")})
        val running=processingService();assertTrue(lockHeld())
        capture.done!!(CapturedAudio(TestPcm.speech1s()));idle()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        running.onTimeout(1,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertFalse(lockHeld());assertTrue(shadowOf(running).isStoppedBySelf)
        assertEquals("the words are not discarded",StudioPhase.PROCESSING,controller.state.value.phase)
        releaseSpeech();waitFor(StudioPhase.READY)
        assertEquals("Hello there",controller.state.value.text?.text)
    }

    /** A keyboard take whose audio is a saved recording (history on): speech is held at [speechGate], so the take stays PROCESSING. */
    private fun savedAudioTake():Capture {
        val capture=Capture()
        processingTake(capture,StudioSpeechProcessor {_,_->speechGate.await(30,java.util.concurrent.TimeUnit.SECONDS);StudioText("Hello there")})
        return capture
    }
    private fun savedAudio():CapturedAudio {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        val store=VoiceRecordingStore(java.io.File(app.cacheDir,"timeout-${UUID.randomUUID()}"),AesHistoryCipher {key})
        val id=UUID.randomUUID().toString();store.create(id,16000);store.append(id,TestPcm.speechMs(30_000))
        return CapturedAudio(recording=store.get(id).copy(status="saved"),store=store)
    }
    @Test fun `a processing keyboard take whose audio is saved survives the service timing out and still delivers`() {
        val capture=savedAudioTake();val running=processingService();assertTrue(lockHeld())
        capture.done!!(savedAudio());idle()
        assertEquals(StudioPhase.PROCESSING,controller.state.value.phase)
        running.onTimeout(1,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertFalse(lockHeld());assertTrue("Android only requires the service to stop",shadowOf(running).isStoppedBySelf)
        assertEquals("the insertion is not cancelled",StudioPhase.PROCESSING,controller.state.value.phase)
        releaseSpeech();waitFor(StudioPhase.READY)
        assertEquals("Hello there",controller.state.value.text?.text)
    }
    @Test fun `a timeout still cancels a take of this session that is not recording or processing`() {
        val capture=Capture();processingTake(capture);val running=processingService()
        capture.fail!!("The microphone stopped.");idle()
        assertEquals(StudioPhase.ERROR,controller.state.value.phase)
        running.onTimeout(1,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertEquals("the other side of the guard: a take that is not processing is cancelled",StudioPhase.IDLE,controller.state.value.phase)
    }

    // ---- a private or ephemeral take shows no words and nothing on the lock screen while it processes ----
    private fun noticeText(n:android.app.Notification,key:String)=n.extras.getCharSequence(key)?.toString()
    @Test fun `an incognito keyboard take shows a secret notice with a fixed title and no words while it processes`() {
        processingTake(Capture(),ephemeral=true);processingService()
        val notice=notices.last()
        assertEquals(android.app.Notification.VISIBILITY_SECRET,notice.visibility)
        assertEquals(app.getString(R.string.recording_notify_title_transcribing),noticeText(notice,android.app.Notification.EXTRA_TITLE))
        assertEquals("a fixed body, never the progress message",app.getString(R.string.recording_notify_tap_open),noticeText(notice,android.app.Notification.EXTRA_TEXT))
        assertNotEquals(controller.state.value.message,noticeText(notice,android.app.Notification.EXTRA_TEXT))
        assertNull(notice.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))
        assertTrue(lockHeld())
    }
    @Test fun `a private session take is hidden from the lock screen the same way`() {
        processingTake(Capture(),privateSession=true);processingService()
        assertTrue(controller.state.value.privateResult)
        assertEquals(android.app.Notification.VISIBILITY_SECRET,notices.last().visibility)
        assertEquals(app.getString(R.string.recording_notify_tap_open),noticeText(notices.last(),android.app.Notification.EXTRA_TEXT))
    }
    @Test fun `an ordinary processing take keeps its private visibility and its progress message`() {
        processingTake(Capture());processingService()
        val notice=notices.last()
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE,notice.visibility)
        assertEquals(controller.state.value.message,noticeText(notice,android.app.Notification.EXTRA_TEXT))
    }

    private fun resultScreen(state:StudioState):String? {
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        postResultNotification(app,state)
        val posted=shadowOf(manager).allNotifications.single()
        manager.cancelAll()
        return shadowOf(posted.contentIntent).savedIntent.getStringExtra("screen")
    }

    @Test @Config(qualifiers="ja") fun `a result notification shows a polishing notice in the phone's language`() {
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        postResultNotification(app,StudioState(phase=StudioPhase.READY,entryId="n2",text=StudioText("a",warning=PolishNotices.BUSY)))
        val body=noticeText(shadowOf(manager).allNotifications.single(),android.app.Notification.EXTRA_TEXT)
        manager.cancelAll()
        assertEquals(userText(app,PolishNotices.BUSY),body)
        assertFalse(body,body.orEmpty().contains("Server busy"))
    }

    @Test fun `a meeting result notification opens the Meeting screen and a take opens the Recorder`() {
        assertEquals(Routes.MEETING,resultScreen(StudioState(phase=StudioPhase.READY,source="meeting")))
        assertEquals("studio",resultScreen(StudioState(phase=StudioPhase.READY,source="studio")))
    }

    @Test fun `each Transcript ready notification opens its own note, also when a newer take exists`() {
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        postResultNotification(app,StudioState(phase=StudioPhase.READY,entryId="older",source="studio"))
        postResultNotification(app,StudioState(phase=StudioPhase.READY,entryId="newer",source="overlay"))
        for(id in listOf("older","newer")) {
            val intent=shadowOf(shadowOf(manager).getNotification(id,43).contentIntent).savedIntent
            assertEquals(id,OpenNoteActivity::class.java.name,intent.component?.className)
            OpenNote.take()
            Robolectric.buildActivity(OpenNoteActivity::class.java,intent).create()
            assertEquals(id,OpenNote.take())
        }
        manager.cancelAll()
    }

    @Suppress("UNCHECKED_CAST")
    private fun recorderHolds(state:StudioState) {
        val field=StudioController::class.java.getDeclaredField("mutable").apply {isAccessible=true}
        (field.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<StudioState>).value=state
    }
    /** Taps [id]'s notice and answers where it led: the Recorder, or the note it names. */
    private fun tap(id:String):String {
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        val intent=shadowOf(shadowOf(manager).getNotification(id,43).contentIntent).savedIntent
        OpenNote.take()
        val opener=Robolectric.buildActivity(OpenNoteActivity::class.java,intent).create().get()
        val screen=shadowOf(opener).nextStartedActivity.getStringExtra("screen")
        val note=OpenNote.take()
        return if(screen==Routes.STUDIO && note==null)"recorder" else "note $note"
    }

    @Test fun `a take whose polishing failed leads to the Recorder while the Recorder still holds it`() {
        val failed=StudioState(phase=StudioPhase.READY,entryId="n1",cleanupRetry=true,text=StudioText("a"))
        recorderHolds(failed);postResultNotification(app,failed)
        assertEquals("recorder",tap("n1"))
        recorderHolds(failed.copy(phase=StudioPhase.PROCESSING,cleanupRetry=false))
        assertEquals("while the retry runs","recorder",tap("n1"))
        recorderHolds(StudioState(phase=StudioPhase.READY,entryId="n2",cleanupRetry=true,text=StudioText("b")))
        assertEquals("a newer take replaced it","note n1",tap("n1"))
        recorderHolds(failed.copy(cleanupRetry=false))
        assertEquals("polished since","note n1",tap("n1"))
        runtimeField.set(null,null)
        assertEquals("a new process","note n1",tap("n1"))
        runtimeField.set(null,controller)
    }

    @Test fun `a take with typed edits on the Recorder leads there, whether or not the notice asks for a retry`() {
        val saved=StudioState(phase=StudioPhase.READY,entryId="n1",text=StudioText("a"))
        recorderHolds(saved);postResultNotification(app,saved)
        assertEquals("nothing typed","note n1",tap("n1"))
        recorderHolds(saved.copy(draft="edited",draftDirty=true))
        assertEquals("recorder",tap("n1"))
        recorderHolds(saved.copy(entryId="n2",draft="edited",draftDirty=true))
        assertEquals("another take's edits","note n1",tap("n1"))
        val failed=saved.copy(cleanupRetry=true)
        recorderHolds(failed);postResultNotification(app,failed)
        recorderHolds(failed.copy(cleanupRetry=false,draft="edited",draftDirty=true))
        assertEquals("edits after a retry","recorder",tap("n1"))
    }

    @Test fun `an unsaved take and a failed take still open the Recorder`() {
        assertEquals("studio",resultScreen(StudioState(phase=StudioPhase.READY,source="studio",entryId=null)))
        assertEquals("studio",resultScreen(StudioState(phase=StudioPhase.ERROR,source="studio",entryId="n1")))
    }

    @Test fun `a result notification is tagged with its note so deleting the note can take it away`() {
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        postResultNotification(app,StudioState(phase=StudioPhase.READY,entryId="n1"))
        assertNotNull(shadowOf(manager).getNotification("n1",43))
        StaleNotices.forget(app,"other")
        assertNotNull(shadowOf(manager).getNotification("n1",43))
        StaleNotices.forget(app,"n1")
        assertNull(shadowOf(manager).getNotification("n1",43))
    }
}
