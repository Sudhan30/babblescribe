package dev.sudharsana.babbleflow

import android.app.Activity
import android.app.KeyguardManager
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import javax.crypto.KeyGenerator

/**
 * The floating mic stays on screen with the keyboard closed for as long as its own take needs it: recording, processing, or an error chip waiting to be
 * acted on (for at most [DictationOverlayService.ERROR_KEEP_MS]). It still hides over the lock screen, inside BabbleScribe, under the voice keyboard
 * and when the master switch is off, and a take from another source never keeps it. Each way the bubble goes away again has its own trigger, and each is
 * tested alone: the state collector (take ends, error cleared), and the focus poll (keyguard, time out), with the other switched off.
 * The window holds the screen on during the take also with the keyboard closed, which is what makes the screen off hold of the floating mic work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayOwnTakeVisibleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var service: DictationOverlayService
    private var gate = CountDownLatch(0)
    private var screen: Activity? = null
    /** What the speech step does: waits for [gate] and answers, unless a test makes it fail. */
    private var speech: () -> StudioText = { gate.await(10, TimeUnit.SECONDS); StudioText("Meet me at noon") }
    private var clock = 1_000_000L
    /** The route a take starts on. A test makes it throw to give the take a setup failure (it never began, so its session id is empty). */
    private var route: () -> StudioRoute = { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }

    private val mic = object : StudioAudioSource {
        var fail: ((String) -> Unit)? = null
        private var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; fail = onError }
        override fun stop() { complete?.invoke(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-own-take-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> speech() },
            { route() }, { true })
        runtimeField.set(null, controller)
        connect()
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        keyboard(true); advance(450)
    }
    /** A service as the system binds it: the accessibility switch turned on. */
    private fun connect() {
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            it.elapsed = { clock }
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }
    @After fun cleanup() {
        gate.countDown(); screen?.let { AppVisibility.visible(it, false) }; VoiceKeyboardPresence.show(false)
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        runCatching { service.onDestroy() }; controller.close(); runtimeField.set(null, null)
    }

    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val view get() = field("overlayView").get(service) as View
    private val handler get() = field("handler").get(service) as android.os.Handler
    private val poller get() = field("focusPoller").get(service) as Runnable
    private fun idleNow() = shadowOf(Looper.getMainLooper()).idle()
    /** Switches off the two other things that ask again whether the bubble shows (the focus poll, the window insets), so only the state collector can. */
    private fun onlyTheCollectorMayAsk() { handler.removeCallbacks(poller); view.setOnApplyWindowInsetsListener(null) }
    /** Moves the test clock and the main looper by the same time. */
    private fun advance(ms: Long) { clock += ms; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }
    private fun call(name: String, vararg args: Any) = DictationOverlayService::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        .apply { isAccessible = true }.invoke(service, *args)

    /** A keyboard open or closed in another app, as the accessibility service would report it. */
    private fun keyboard(open: Boolean, appPackage: String = "com.example.other") {
        val root = AccessibilityNodeInfo.obtain().apply { packageName = appPackage; isEditable = true; isFocused = true }
        val appWindow = AccessibilityWindowInfo.obtain().apply { shadowOf(this).setType(AccessibilityWindowInfo.TYPE_APPLICATION); shadowOf(this).setActive(true); shadowOf(this).setRoot(root) }
        val windows = mutableListOf(appWindow)
        if (open) windows += AccessibilityWindowInfo.obtain().apply { shadowOf(this).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD) }
        shadowOf(service).setWindows(windows); shadowOf(service).setRootInActiveWindow(root)
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }
    private fun params() = view.layoutParams as WindowManager.LayoutParams
    /** On screen and usable: visible, not faded out, touchable. */
    private fun shown() = view.visibility == View.VISIBLE && view.alpha > .1f && params().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
    private fun hidden() = view.visibility == View.INVISIBLE && params().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0
    /** The window manager's own copy of the flags, changed only by a layout pass. */
    private fun managerKeepsScreenOn(): Boolean {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(view) ?: error("the overlay window is not attached")
        val attrs = root.javaClass.getDeclaredField("mWindowAttributes").apply { isAccessible = true }.get(root) as WindowManager.LayoutParams
        return attrs.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    }
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (!done() && System.nanoTime() < deadline) { advance(50); LockSupport.parkNanos(1_000_000) }
        assertTrue("$what: ${controller.state.value.phase}", done())
    }
    private fun record(source: String) { controller.start(source = source, copyOnReady = true); idleNow() }
    private fun closeKeyboard() { keyboard(false); advance(450) }
    /** The error the floating mic shows: the microphone fails during a take. */
    private fun failTake() {
        record("overlay")
        mic.fail!!.invoke("Microphone interrupted; the captured audio has been kept.")
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        assertEquals("overlay", controller.state.value.source)
    }

    @Test fun `with the keyboard open the bubble shows and closing the keyboard hides it, as before`() {
        assertTrue(shown())
        closeKeyboard()
        assertTrue(hidden())
    }

    @Test fun `closing the keyboard during a floating mic take keeps the bubble visible, touchable and holding the screen`() {
        record("overlay")
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        closeKeyboard()
        assertTrue("visible and touchable with the keyboard closed", shown())
        assertTrue("the window holds the screen on, as PR 10 intends, not only the service's params", managerKeepsScreenOn())
        advance(5_000)
        assertTrue("still there later", shown())
        assertTrue(managerKeepsScreenOn())
    }

    @Test fun `a take that is processing keeps the bubble, and the result takes it away`() {
        record("overlay")
        gate = CountDownLatch(1)
        controller.stop(); until("processing") { controller.state.value.phase == StudioPhase.PROCESSING }
        closeKeyboard()
        assertTrue("processing, keyboard closed", shown())
        assertFalse("nothing to hold the screen for once it is processing", managerKeepsScreenOn())
        gate.countDown()
        until("the result") { controller.state.value.phase == StudioPhase.READY }
        assertTrue("a finished result does not keep it", hidden())
    }

    @Test fun `the end of the take hides the bubble at once from the state collector, with the other triggers switched off`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        onlyTheCollectorMayAsk()
        controller.cancel(); idleNow()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertTrue("hidden by the change of phase alone", hidden())
    }

    @Test fun `clearing the error hides the bubble at once from the state collector, with the other triggers switched off`() {
        failTake()
        closeKeyboard()
        assertTrue("the error chip keeps the bubble", shown())
        onlyTheCollectorMayAsk()
        val id = controller.state.value.sessionId
        val error = OverlayError(ErrorClass.TEMPORARY, "x", listOf(ErrorAction.DISMISS))
        service.performErrorAction(ErrorAction.DISMISS, id, error); idleNow()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertTrue("hidden by the change of phase alone", hidden())
    }

    @Test fun `an error chip nobody acts on keeps the bubble for a minute at most, found by the focus poll, and the error stays pending`() {
        failTake()
        closeKeyboard()
        assertTrue(shown())
        advance(DictationOverlayService.ERROR_KEEP_MS - 5_000)
        assertTrue("still there just before the time", shown())
        advance(6_000)
        assertTrue("gone after the time", hidden())
        assertEquals("the failure and its kept audio are not touched", StudioPhase.ERROR, controller.state.value.phase)
        keyboard(true); advance(450)
        assertTrue("the chip comes back with the next open keyboard", shown())
    }

    private fun lock(on: Boolean) = shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(on)
    private fun screenOff() {
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(false)
        app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF)); idleNow()
    }
    private val offline get() = SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection")
    private val someError = OverlayError(ErrorClass.TEMPORARY, "x", listOf(ErrorAction.RETRY, ErrorAction.DISMISS))

    @Test fun `an error that happened over the lock screen has used its minute when the phone is unlocked`() {
        record("overlay")
        closeKeyboard()
        lock(true); advance(600)
        assertTrue(hidden())
        mic.fail!!.invoke("Microphone interrupted; the captured audio has been kept.")
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        advance(DictationOverlayService.ERROR_KEEP_MS + 5_000)
        lock(false); advance(900)
        assertTrue("the minute ran while the phone was locked, so no chip over the next app", hidden())
        assertEquals("the error and its audio stay pending", StudioPhase.ERROR, controller.state.value.phase)
        keyboard(true); advance(450)
        assertTrue("it comes back with the next open keyboard", shown())
    }

    @Test fun `an error that happened inside BabbleScribe has used its minute when the app is left`() {
        record("overlay")
        closeKeyboard()
        val own = Robolectric.buildActivity(Activity::class.java).create().start().resume().get(); screen = own
        AppVisibility.visible(own, true); advance(450)
        assertTrue(hidden())
        mic.fail!!.invoke("Microphone interrupted; the captured audio has been kept.")
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        advance(DictationOverlayService.ERROR_KEEP_MS + 5_000)
        AppVisibility.visible(own, false); advance(900)
        assertTrue("the minute ran while BabbleScribe was in front, so no chip over the next app", hidden())
    }

    @Test fun `a retry that fails again with the same message is shown, with its own minute`() {
        speech = { throw offline }
        record("overlay"); controller.stop()
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        val first = controller.state.value
        closeKeyboard()
        advance(DictationOverlayService.ERROR_KEEP_MS + 5_000)
        assertTrue("the first chip timed out", hidden())
        keyboard(true); advance(450)
        assertTrue(shown())
        gate = CountDownLatch(1)
        speech = { gate.await(10, TimeUnit.SECONDS); throw offline }
        // The field the take started in is still the focused one, so Retry is offered.
        val target = AccessibilityNodeInfo.obtain().apply { isFocused = true; isEditable = true }
        field("recordingTarget").set(service, target); field("focusProvider").set(service, { target })
        service.performErrorAction(ErrorAction.RETRY, first.sessionId, someError)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        closeKeyboard()
        assertTrue("processing keeps it", shown())
        gate.countDown()
        until("the second failure") { controller.state.value.phase == StudioPhase.ERROR }
        advance(450)
        assertEquals("the same message, the same session", first.message, controller.state.value.message)
        assertEquals(first.sessionId, controller.state.value.sessionId)
        assertTrue("the person who tapped Retry sees the new failure", shown())
        advance(DictationOverlayService.ERROR_KEEP_MS - 5_000)
        assertTrue("and it has a minute of its own", shown())
        advance(6_000)
        assertTrue(hidden())
    }

    @Test fun `an error panel the person is reading keeps the bubble past the minute, and closing it lets the bubble go`() {
        failTake()
        closeKeyboard()
        advance(DictationOverlayService.ERROR_KEEP_MS - 5_000)
        call("showErrorPanel")
        assertTrue("the panel is open", field("errorPanel").get(service) != null)
        advance(30_000)
        assertTrue("past the minute with the panel open", shown())
        assertTrue(field("errorPanel").get(service) != null)
        call("hideErrorPanel"); advance(600)
        assertTrue("panel closed, time is up", hidden())
    }

    /** Writes a new message into the live session, as the app does when it reconciles History: same session, same phase, a changed message. */
    @Suppress("UNCHECKED_CAST")
    private fun rewriteMessage(message: String) {
        val flow = StudioController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<StudioState>
        flow.value = flow.value.copy(message = message)
        idleNow()
    }

    @Test fun `a new message on the same error does not start its minute again`() {
        failTake()
        val failed = controller.state.value
        closeKeyboard()
        advance(DictationOverlayService.ERROR_KEEP_MS + 5_000)
        assertTrue("the minute is used up", hidden())
        rewriteMessage("This note was removed from History")
        advance(900)
        assertEquals("same session, same phase, a new message", failed.sessionId, controller.state.value.sessionId)
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        assertFalse("the message is the new one", failed.message == controller.state.value.message)
        assertTrue("a rewritten message is not a new error: no bubble over the next app", hidden())
        assertEquals("nothing is lost", StudioPhase.ERROR, controller.state.value.phase)
        keyboard(true); advance(450)
        assertTrue("it still comes back with the next open keyboard", shown())
    }

    @Test fun `a second floating mic start that fails at setup gets its own minute, though a setup failure has no session id`() {
        keyboard(true); advance(450)
        // The field a tap on the bubble dictates into; the provider is replaced because the test's accessibility tree is not sealed.
        val target = AccessibilityNodeInfo.obtain().apply { isFocused = true; isEditable = true }
        field("focusProvider").set(service, { target })
        route = { error("Choose a speech engine in Settings.") }
        call("startRecording")
        until("the first setup failure") { controller.state.value.phase == StudioPhase.ERROR }
        assertEquals("overlay", controller.state.value.source)
        assertEquals("a setup failure has no session", "", controller.state.value.sessionId)
        closeKeyboard()
        assertTrue("the first failure keeps the bubble", shown())
        advance(DictationOverlayService.ERROR_KEEP_MS + 5_000)
        assertTrue("and its minute is used up", hidden())
        keyboard(true); advance(450)
        assertTrue(shown())
        route = { error("Not enough free storage to record.") }
        call("startRecording")
        advance(450)
        assertEquals("Not enough free storage to record.", controller.state.value.message)
        assertEquals("", controller.state.value.sessionId)
        closeKeyboard()
        assertTrue("the second failure is a new error: the bubble stays", shown())
        advance(DictationOverlayService.ERROR_KEEP_MS - 5_000)
        assertTrue("for its own minute", shown())
        advance(6_000)
        assertTrue("and no longer", hidden())
    }

    @Test fun `a first emission that throws does not make the next real error look like one that was pending`() {
        record("overlay")
        runCatching { service.onDestroy() }
        var armed = true
        var threw = 0
        // Fails only when asked from the state collector's own lambda, which is where the first emission runs.
        val fromCollector = { Throwable().stackTrace.any { it.className.contains("\$onServiceConnected\$") } }
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            it.elapsed = { if (armed && fromCollector()) { threw++; error("the first emission fails") } else clock }
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        armed = false
        assertTrue("the first emission did throw", threw > 0)
        keyboard(true); advance(450)
        mic.fail!!.invoke("Microphone interrupted; the captured audio has been kept.")
        until("the failure") { controller.state.value.phase == StudioPhase.ERROR }
        closeKeyboard()
        assertTrue("an error that appeared after the connection keeps the bubble", shown())
        advance(DictationOverlayService.ERROR_KEEP_MS - 5_000)
        assertTrue("for its minute", shown())
        advance(6_000)
        assertTrue("and no longer", hidden())
    }

    @Test fun `a service connected while an error is pending does not count it as new`() {
        failTake()
        closeKeyboard()
        assertTrue(shown())
        runCatching { service.onDestroy() }
        connect()
        keyboard(true); advance(450)
        assertTrue(shown())
        closeKeyboard()
        assertTrue("an error from before the service connected does not keep the bubble", hidden())
    }

    @Test fun `a dark screen hides the bubble at once, before the keyguard has caught up, and the wake brings back a take that still needs it`() {
        keyboard(true); advance(450)
        assertTrue(shown())
        screenOff()
        assertTrue("screen off hides it with no wait for the poll or the keyguard", hidden())
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(true); advance(900)
        assertTrue("awake and unlocked with the keyboard still open", shown())
    }

    @Test fun `a take the screen off stop moves to processing keeps no bubble over a dark screen and comes back at wake`() {
        record("overlay")
        gate = CountDownLatch(1)
        closeKeyboard()
        assertTrue(shown())
        screenOff()
        until("processing") { controller.state.value.phase == StudioPhase.PROCESSING }
        assertTrue(hidden())
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).turnScreenOn(true); advance(900)
        assertTrue("awake, unlocked, still processing", shown())
    }

    @Test fun `the lock screen hides it, found by the focus poll, and it returns after unlock`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        advance(600)
        assertTrue("over the lock screen", hidden())
        assertEquals("the take goes on", StudioPhase.RECORDING, controller.state.value.phase)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        advance(900)
        assertTrue("unlocked, the take is still the floating mic's", shown())
    }

    @Test fun `the same holds for an error chip over the lock screen`() {
        failTake()
        closeKeyboard()
        assertTrue(shown())
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        advance(600)
        assertTrue(hidden())
    }

    @Test fun `inside BabbleScribe it hides and comes back outside`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        val own = Robolectric.buildActivity(Activity::class.java).create().start().resume().get(); screen = own
        AppVisibility.visible(own, true); advance(450)
        assertTrue("BabbleScribe is on screen", hidden())
        AppVisibility.visible(own, false); advance(900)
        assertTrue("outside again", shown())
    }

    @Test fun `when the foreground app is BabbleScribe itself it hides`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        keyboard(false, appPackage = service.packageName); advance(450)
        assertTrue(hidden())
    }

    @Test fun `the voice keyboard hides it and it returns when that keyboard goes`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        VoiceKeyboardPresence.show(true); advance(450)
        assertTrue(hidden())
        VoiceKeyboardPresence.show(false); advance(900)
        assertTrue(shown())
    }

    @Test fun `the master switch hides it`() {
        record("overlay")
        closeKeyboard()
        assertTrue(shown())
        app.appPrefs().edit().putBoolean("service_master_enabled", false).commit()
        service.refreshMasterEnabled(); advance(450)
        assertTrue(hidden())
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `a take from the keyboard, the Recorder or a meeting does not keep it`() {
        // The meeting goes last: ending one saves its audio on its own schedule.
        listOf("keyboard", "studio", "meeting").forEach { source ->
            keyboard(true); advance(450)
            assertTrue("$source: shown with the keyboard open", shown())
            record(source)
            assertEquals(source, StudioPhase.RECORDING, controller.state.value.phase)
            closeKeyboard()
            assertTrue("$source: hidden when the keyboard closes", hidden())
            controller.cancel(); idleNow()
        }
    }

    @Test fun `a take that did not begin as the floating mic's does not appear because it is processing`() {
        keyboard(true); advance(450)
        record("studio")
        gate = CountDownLatch(1)
        controller.stop(); until("processing") { controller.state.value.phase == StudioPhase.PROCESSING }
        closeKeyboard()
        assertTrue(hidden())
    }
}
