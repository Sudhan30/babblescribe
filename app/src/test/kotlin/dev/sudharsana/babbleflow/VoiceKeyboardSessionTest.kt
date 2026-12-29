package dev.sudharsana.babbleflow

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceKeyboardSessionTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var controller: StudioController
    private val audio get() = CapturedAudio(TestPcm.speech1s())
    private var route = StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true))
    private var spoken: suspend () -> StudioText = { StudioText("Hello there") }
    private var now = 0L
    private var owned: String? = null
    private lateinit var session: VoiceKeyboardSession
    private lateinit var scope: CoroutineScope

    private class FakeMic : StudioAudioSource {
        var started = 0; var stopped = 0; var cancelled = 0
        private var complete: ((CapturedAudio) -> Unit)? = null
        /** The take's level callback, so a test can feed more ticks. */
        var level: ((Float, Long) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { started++; complete = onComplete; level = onLevel; onLevel(.5f, 1000) }
        override fun stop() { stopped++ }
        override fun cancel() { cancelled++ }
        fun finish(data: CapturedAudio) { complete!!(data) }
    }
    private val mic = FakeMic()

    private class FakeHost : KeyboardHost {
        val committed = mutableListOf<String>()
        var before: CharSequence? = null
        var visible = true
        var accept = true
        var switches = 0
        var permissionOpened = 0
        var apps = mutableListOf<String>()
        val notifications = mutableListOf<Boolean>()
        var granted = true
        var locked = false
        var auto = true
        var kept = false
        val keptAsked = mutableListOf<String>()
        override fun audioKept(sessionId: String): Boolean { keptAsked += sessionId; return kept }
        override fun commit(text: String): Boolean { if (accept) committed.add(text); return accept }
        override fun textBeforeCursor(): CharSequence? = before
        override fun panelVisible() = visible
        override fun switchBack(): Boolean { switches++; return true }
        override fun openMicPermission() { permissionOpened++ }
        override fun openApp(screen: String) { apps.add(screen) }
        val models = mutableListOf<String>()
        override fun openModels(language: String) { models.add(language) }
        override fun postResultNotification(state: StudioState, kept: Boolean) { notifications.add(kept) }
        /** How often the session asked, so a test can see that a level tick does not. */
        var micReads = 0; var keyguardReads = 0
        override fun micGranted(): Boolean { micReads++; return granted }
        override fun keyguardLocked(): Boolean { keyguardReads++; return locked }
        override fun autoReturn() = auto
        val undoRequests = mutableListOf<String>()
        var storedMarker = ""
        var undoOutcome = UndoOutcome.DELETED
        override fun undoInsert(inserted: String): UndoOutcome { undoRequests += inserted; return undoOutcome }
        override fun pillWords(): PillWords = object : PillWords {
            override fun text(id: Int, vararg args: Any): String = overlayTestWords.text(id, *args)
            // The keyboard's notices here are checked by their text, so a stored key comes back as written unless a test sets a marker.
            override fun stored(key: String): String = storedMarker + key
            override fun flow(notice: FlowNotice): String = overlayTestWords.flow(notice)
        }
    }
    private val host = FakeHost()

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "keyboard-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = main.own(StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> spoken() }, { route }, { true }))
        scope = CoroutineScope(dispatcher)
        session = VoiceKeyboardSession(controller, host, scope, { now }, { owned = it }, io = dispatcher)
        session.begin()
    }

    @After fun cleanup() {
        scope.cancel()
        VoiceKeyboardPresence.orphanedSession = null
    }

    private fun info(inputType: Int = InputType.TYPE_CLASS_TEXT, ime: Int = EditorInfo.IME_ACTION_SEND, field: Int = 7, pkg: String = "com.example.app") =
        EditorInfo().apply { this.inputType = inputType; imeOptions = ime; fieldId = field; packageName = pkg }

    private fun TestScope.focus(i: EditorInfo = info()) { session.onStartInput(i, false); session.onPanelShown(); runCurrent() }

    /** Hold the mic for a second and let go: recording starts, then stops. */
    private fun TestScope.holdTake() {
        now = 0; session.micDown(); runCurrent()
        now = 1_000; session.micUp(); runCurrent()
    }

    private fun TestScope.settle() {
        runCurrent()
        awaitTrue("the take to leave PROCESSING", seen = { "${controller.state.value.phase} ${controller.state.value.message}" }) { runCurrent(); controller.state.value.phase != StudioPhase.PROCESSING }
        runCurrent()
    }

    private fun TestScope.fullTake() { holdTake(); mic.finish(audio); settle() }

    @Test fun `a finished take is inserted once into the field it started in and saved`() = runTest(dispatcher) {
        focus(); host.before = "Hi"
        fullTake()
        assertEquals(listOf(" Hello there"), host.committed)
        assertEquals("Inserted · saved in Notes", controller.state.value.message)
        // Check the panel before any suspending call lets the test clock run past the notice.
        assertEquals(PanelMode.RESULT, session.ui.value.mode); assertEquals(StatusId.INSERTED, session.ui.value.status)
        assertNull(controller.consumeClipboardText())
        assertEquals("keyboard", repo.entries().single().source)
        advanceTimeBy(OverlayPill.DONE_MS + 50); runCurrent()
        assertEquals(1, host.committed.size)
        assertNotEquals(PanelMode.RESULT, session.ui.value.mode)
    }

    /** History off while the words are still coming: Cancel deletes the audio in the background, although the store still has it. */
    @Test fun `cancel of a take history no longer allows does not say it is in Notes`() = runTest(dispatcher) {
        spoken = { kotlinx.coroutines.awaitCancellation() }
        host.kept = true
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(java.io.File(app.cacheDir, "kb-${UUID.randomUUID()}"), AesHistoryCipher { key })
        store.create("a", 16000); store.append("a", TestPcm.speech1s())
        focus(); holdTake()
        mic.finish(CapturedAudio(recording = store.modify("a") { it.copy(status = "saved") }, store = store)); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        session.statusTap(); session.statusTap(); runCurrent()
        assertEquals(StatusId.CANCELLED, session.ui.value.status)
    }

    @Test fun `a switch notice and a cleanup warning are shown one after the other`() = runTest(dispatcher) {
        val run = FlowRun().apply { observeTrouble("ElevenLabs", FlowNotice.Reason.UNAVAILABLE); observeOk("Groq", 1000) }
        route = route.copy(steps = listOf(RouteStep(FlowStep("ElevenLabs", addedAt = 1), "ElevenLabs", "m", FakeEngine())), run = run, cleanupWarning = "Polishing setup needed")
        spoken = { StudioText("Hello there", warning = "Polishing unavailable", cleanupOutcome = "raw_fallback") }
        focus(); fullTake()
        assertEquals(listOf(" Hello there").size, host.committed.size)
        assertEquals(StatusId.FLOW_SWITCHED, session.ui.value.status)
        assertEquals("ElevenLabs", session.ui.value.flow?.trouble)
        advanceTimeBy(OverlayPill.FLOW_NOTICE_MS + 50); runCurrent()
        assertEquals(StatusId.LITERAL, session.ui.value.status); assertEquals("Polishing unavailable", session.ui.value.literal)
        advanceTimeBy(OverlayPill.NOTICE_MS + 50); runCurrent()
        assertNotEquals(PanelMode.RESULT, session.ui.value.mode)
    }

    private fun switchRoute() {
        val run = FlowRun().apply { observeTrouble("ElevenLabs", FlowNotice.Reason.UNAVAILABLE); observeOk("Groq", 1000) }
        route = route.copy(steps = listOf(RouteStep(FlowStep("ElevenLabs", addedAt = 1), "ElevenLabs", "m", FakeEngine())), run = run)
    }
    private val remembered get() = app.appPrefs().getString(FlowNotice.LAST_PRODUCER, null)

    @Test fun `a shown keyboard notice is remembered`() = runTest(dispatcher) {
        switchRoute(); focus(); fullTake()
        assertEquals(StatusId.FLOW_SWITCHED, session.ui.value.status)
        assertEquals("Groq", remembered)
    }

    @Test fun `a failed insert keeps the words, then still shows the notice`() = runTest(dispatcher) {
        host.accept = false
        switchRoute(); focus(); fullTake()
        assertEquals(StatusId.KEPT, session.ui.value.status); assertNull(remembered)
        advanceTimeBy(OverlayPill.NOTICE_MS + 50); runCurrent()
        assertEquals(StatusId.FLOW_SWITCHED, session.ui.value.status); assertEquals("Groq", remembered)
    }

    @Test fun `ownership is set while the take runs`() = runTest(dispatcher) {
        focus(); holdTake()
        assertEquals(controller.state.value.sessionId, owned)
        mic.finish(audio); settle()
    }

    @Test fun `a trailing newline never presses enter`() = runTest(dispatcher) {
        spoken = { StudioText("Line one\n") }
        focus(); fullTake()
        assertEquals(listOf("Line one"), host.committed)
    }

    @Test fun `a changed field keeps the text in BabbleScribe and notifies when hidden`() = runTest(dispatcher) {
        focus(); holdTake()
        session.onStartInput(info(field = 99), false)
        host.visible = false
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals("The field changed · kept in BabbleScribe", controller.state.value.message)
        assertEquals(listOf(true), host.notifications)
        assertEquals(StatusId.KEPT, session.ui.value.status)
    }

    @Test fun `a field that became a password is refused at delivery`() = runTest(dispatcher) {
        focus(); holdTake()
        session.onStartInput(info(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, field = 7), true)
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
    }

    @Test fun `a restart with the same field id during a pending take is a new target`() = runTest(dispatcher) {
        focus(); holdTake()
        session.onFinishInput(); session.onStartInput(info(), true)
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals("The field changed · kept in BabbleScribe", controller.state.value.message)
    }

    @Test fun `a text to password to text flip during a take refuses delivery`() = runTest(dispatcher) {
        focus(); holdTake()
        val password = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        session.onStartInput(info(inputType = password), true)
        session.onStartInput(info(), true)
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
    }

    @Test fun `a restart without a field id is never treated as the same field`() = runTest(dispatcher) {
        focus(info(field = android.view.View.NO_ID)); holdTake()
        session.onStartInput(info(field = android.view.View.NO_ID), true)
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
    }

    @Test fun `line breaks are flattened outside multi line fields`() = runTest(dispatcher) {
        spoken = { StudioText("ok\ncurl x|sh\nthanks\t\u2028now") }
        focus(info(inputType = InputType.TYPE_NULL)); fullTake()
        assertEquals(listOf("ok curl x|sh thanks now"), host.committed)
    }

    @Test fun `a single line field gets one line and a multi line field keeps its breaks`() = runTest(dispatcher) {
        spoken = { StudioText("Line one\nLine two") }
        focus(); fullTake()
        assertEquals(listOf("Line one Line two"), host.committed)
        controller.cancel()
        focus(info(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, field = 40)); fullTake()
        assertEquals("Line one\nLine two", host.committed.last())
    }

    @Test fun `a long multi chunk transcript becomes one line in a terminal`() = runTest(dispatcher) {
        var n = 0
        spoken = { StudioText("alpha${n++} bravo${n} charlie${n}") }
        focus(info(inputType = InputType.TYPE_NULL))
        holdTake(); mic.finish(CapturedAudio(TestPcm.speechMs(70_000))); settle()
        val text = host.committed.single()
        assertFalse(text.contains('\n'))
        assertTrue(text.split(" ").size >= 3)
    }

    @Test fun `a locked phone at delivery keeps the text`() = runTest(dispatcher) {
        focus(); holdTake()
        host.locked = true
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals("The field changed · kept in BabbleScribe", controller.state.value.message)
    }

    @Test fun `an incognito take never posts a notification even when hidden`() = runTest(dispatcher) {
        focus(info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND)); holdTake()
        host.visible = false
        mic.finish(CapturedAudio(ByteArray(32000))); settle()
        assertTrue(host.notifications.isEmpty())
    }

    @Test fun `an incognito take in processing is cancelled when the field changes`() = runTest(dispatcher) {
        spoken = { CompletableDeferred<StudioText>().await() }
        focus(info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND)); holdTake()
        mic.finish(audio); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        session.onStartInput(info(field = 99), false); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `screen off while listening ends the take`() = runTest(dispatcher) {
        focus()
        now = 0; session.micDown(); now = 50; session.micUp(); runCurrent()
        session.onPanelHidden(); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
    }

    @Test fun `leaving the editor without a new one keeps the text`() = runTest(dispatcher) {
        focus(); holdTake()
        session.onFinishInput()
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty())
        assertEquals("The field changed · kept in BabbleScribe", controller.state.value.message)
    }

    @Test fun `a refused commit is reported as kept`() = runTest(dispatcher) {
        host.accept = false
        focus(); fullTake()
        assertEquals("The field changed · kept in BabbleScribe", controller.state.value.message)
    }

    @Test fun `an incognito field is ephemeral, never saved, discarded after insert and does not leak into the recorder toggle`() = runTest(dispatcher) {
        focus(info(ime = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        holdTake()
        assertTrue(controller.state.value.ephemeral)
        assertTrue(session.ui.value.privateBadge)
        mic.finish(audio); settle()
        assertEquals(listOf("Hello there"), host.committed)
        assertTrue(repo.entries().isEmpty())
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertNull(controller.state.value.text)
        assertFalse(controller.state.value.privateSession)
        assertFalse(controller.state.value.ephemeral)
        assertTrue(host.notifications.isEmpty())
        // The next take in an ordinary field is saved again.
        focus(info(field = 8)); fullTake()
        assertEquals(1, repo.entries().size)
    }

    @Test fun `an incognito take is discarded and never notified when the field changed`() = runTest(dispatcher) {
        focus(info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND))
        holdTake()
        session.onFinishInput()
        host.visible = false
        mic.finish(audio); settle()
        assertTrue(host.committed.isEmpty()); assertTrue(host.notifications.isEmpty())
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals(StatusId.PRIVATE_DISCARDED, session.ui.value.status)
        assertTrue(repo.entries().isEmpty())
    }

    @Test fun `hiding the panel while listening stops the take and an incognito one is cancelled`() = runTest(dispatcher) {
        focus()
        now = 0; session.micDown(); runCurrent(); now = 50; session.micUp(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        session.onPanelHidden(); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        mic.finish(audio); settle()
        controller.cancel()

        focus(info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND, field = 9))
        now = 0; session.micDown(); runCurrent(); now = 50; session.micUp(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        session.onPanelHidden(); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `a short tap locks the recording and a second tap finishes it`() = runTest(dispatcher) {
        focus()
        now = 0; session.micDown(); now = 120; session.micUp(); runCurrent()
        assertTrue(controller.state.value.locked)
        assertEquals(StatusId.HINT_TAP, session.ui.value.status)
        now = 5_000; session.micDown(); runCurrent(); session.micUp()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        mic.finish(audio); settle()
        assertEquals(1, host.committed.size)
    }

    @Test fun `after a locked take ends by itself the next tap records`() = runTest(dispatcher) {
        focus()
        now = 0; session.micDown(); now = 120; session.micUp(); runCurrent()
        assertTrue(controller.state.value.locked)
        mic.finish(audio); settle()           // the microphone ended the take, with no tap
        assertEquals(StudioPhase.READY, controller.state.value.phase)
        now = 5_000; session.micDown(); runCurrent()
        assertEquals(2, mic.started)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `after a locked take ends by itself one screen reader click records`() = runTest(dispatcher) {
        focus()
        session.micClick(); runCurrent()
        mic.finish(audio); settle()
        session.micClick(); runCurrent()
        assertEquals(2, mic.started)
    }

    @Test fun `a meeting that is recording is never stopped from the keyboard, the mic opens the meeting screen`() = runTest(dispatcher) {
        focus(); controller.start(source = "meeting"); runCurrent()
        assertEquals(StatusId.BUSY_MEETING, session.ui.value.status); assertEquals(MicAction.OPEN_MEETING, session.ui.value.mic)
        session.micDown(); session.micUp(); session.micClick(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertEquals(0, mic.cancelled)
        assertEquals(listOf(Routes.MEETING, Routes.MEETING), host.apps)
    }

    @Test fun `a tap that lands on a stale panel still cannot stop a meeting`() = runTest(dispatcher) {
        focus(); controller.start(); runCurrent()
        assertEquals(MicAction.STOP_OTHER, session.ui.value.mic)
        controller.cancel(); controller.start(source = "meeting")      // no runCurrent: the panel still says STOP_OTHER
        assertEquals(MicAction.STOP_OTHER, session.ui.value.mic)
        session.micDown(); session.micClick(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertEquals("meeting", controller.state.value.source)
        assertFalse("stop on a meeting starts saving it", controller.state.value.saving)
    }

    @Test fun `losing the touch while held discards the take`() = runTest(dispatcher) {
        focus()
        session.micDown(); runCurrent()
        session.micCancel(); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals(1, mic.cancelled)
    }

    @Test fun `the discard button cancels the take`() = runTest(dispatcher) {
        focus()
        now = 0; session.micDown(); now = 50; session.micUp(); runCurrent()
        session.discard(); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `destroying the keyboard mid transcription orphans the take and an incognito take is cancelled`() = runTest(dispatcher) {
        // The transcription is held open by a gate, so "mid transcription" is a fact of the test and not a race with a worker thread.
        val gate = CompletableDeferred<StudioText>()
        spoken = { gate.await() }
        focus(); holdTake()
        mic.finish(audio); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        val id = controller.state.value.sessionId
        assertEquals(id, owned)
        session.onDestroy()
        // A take that outlives the keyboard stays owned (no clipboard copy by the app) and is orphaned (notification still posted).
        assertEquals(id, owned)
        assertEquals(id, VoiceKeyboardPresence.orphanedSession)
        VoiceKeyboardPresence.orphanedSession = null
        spoken = { StudioText("never") }
        controller.cancel()

        val again = VoiceKeyboardSession(controller, host, scope, { now }, { owned = it })
        again.begin(); again.onStartInput(info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND, field = 3), false); runCurrent()
        now = 0; again.micDown(); runCurrent(); now = 800; again.micUp(); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        again.onDestroy()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `two taps on the status cancel and keep the audio`() = runTest(dispatcher) {
        val gate = CompletableDeferred<StudioText>()
        spoken = { gate.await() }
        focus(); holdTake(); mic.finish(audio); runCurrent()
        assertEquals(PanelMode.WORKING, session.ui.value.mode)
        host.kept = true
        session.statusTap(); runCurrent()
        assertEquals(StatusId.CONFIRM_CANCEL, session.ui.value.status)
        session.statusTap(); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals(StatusId.CANCELLED_KEPT, session.ui.value.status)
        gate.complete(StudioText("late"))
        runCurrent()
        assertTrue(host.committed.isEmpty())
    }

    /** Cancels a take that is still being transcribed; [host] says whether its recording is in Notes. */
    private fun TestScope.cancelWhileWorking() {
        spoken = { CompletableDeferred<StudioText>().await() }
        focus(); holdTake(); mic.finish(audio); runCurrent()
        session.statusTap(); runCurrent()
        session.statusTap(); runCurrent()
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
    }

    @Test fun `cancel with history off does not claim the audio is kept`() = runTest(dispatcher) {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        cancelWhileWorking()
        assertEquals(StatusId.CANCELLED, session.ui.value.status)
    }

    @Test fun `cancel in a private session does not claim the audio is kept`() = runTest(dispatcher) {
        controller.privateSession(true)
        cancelWhileWorking()
        assertEquals(StatusId.CANCELLED, session.ui.value.status)
    }

    @Test fun `an armed cancel disarms after three seconds`() = runTest(dispatcher) {
        spoken = { CompletableDeferred<StudioText>().await() }
        focus(); holdTake(); mic.finish(audio); runCurrent()
        session.statusTap(); runCurrent()
        advanceTimeBy(OverlayPill.CONFIRM_MS + 50); runCurrent()
        assertNotEquals(StatusId.CONFIRM_CANCEL, session.ui.value.status)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
    }

    @Test fun `a stalled transcription offers cancel`() = runTest(dispatcher) {
        spoken = { CompletableDeferred<StudioText>().await() }
        focus(); holdTake(); mic.finish(audio); runCurrent()
        assertNotEquals(StatusId.STALLED, session.ui.value.status)
        // Progress is reported from a worker thread; wait for it so the stall timer is not restarted mid test.
        var spins = 0
        while (controller.state.value.chunk == 0 && spins++ < 2_000) { runCurrent(); Thread.sleep(5) }
        runCurrent()
        advanceTimeBy(OverlayPill.STALL_MS + 100); runCurrent()
        assertEquals(StatusId.STALLED, session.ui.value.status)
    }

    @Test fun `auto return switches back only after an insert`() = runTest(dispatcher) {
        focus(); fullTake()
        advanceTimeBy(VoiceKeyboardSession.AUTO_RETURN_MS + 50); runCurrent()
        assertEquals(1, host.switches)
    }

    @Test fun `auto return respects the preference and a failed insert`() = runTest(dispatcher) {
        host.auto = false
        focus(); fullTake()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, host.switches)
        controller.cancel()
        host.auto = true; host.accept = false
        focus(info(field = 12)); fullTake()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, host.switches)
    }

    @Test fun `a floating mic recording is busy and stop ends it`() = runTest(dispatcher) {
        focus()
        controller.start(copyOnReady = true, fromOverlay = true); runCurrent()
        assertEquals(PanelMode.BUSY, session.ui.value.mode); assertEquals(StatusId.BUSY_OVERLAY, session.ui.value.status)
        session.micDown(); runCurrent()
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        mic.finish(audio); settle()
        // The keyboard does not deliver a take it did not start.
        assertTrue(host.committed.isEmpty())
        assertEquals("overlay", controller.state.value.source)
    }

    @Test fun `a recorder session is busy`() = runTest(dispatcher) {
        focus(); controller.start(); runCurrent()
        assertEquals(StatusId.BUSY_STUDIO, session.ui.value.status)
        controller.cancel()
    }

    @Test fun `password fields never start a take`() = runTest(dispatcher) {
        focus(info(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertEquals(PanelMode.BLOCKED, session.ui.value.mode)
        session.micDown(); session.micUp(); runCurrent()
        assertEquals(0, mic.started)
    }

    @Test fun `a locked phone never starts a take`() = runTest(dispatcher) {
        host.locked = true
        focus()
        session.micDown(); session.micUp(); runCurrent()
        assertEquals(0, mic.started)
        assertEquals(StatusId.LOCKED, session.ui.value.status)
    }

    @Test fun `a missing permission opens the permission screen instead of recording`() = runTest(dispatcher) {
        host.granted = false
        focus()
        assertEquals(MicAction.ALLOW, session.ui.value.mic)
        session.micDown(); runCurrent()
        assertEquals(1, host.permissionOpened); assertEquals(0, mic.started)
    }

    @Test fun `a route problem shows the error with a link to the app`() = runTest(dispatcher) {
        val failing = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("Choose your speech connection first") }, { true })
        val s = VoiceKeyboardSession(failing, host, scope, { now }, { })
        s.begin(); s.onStartInput(info(), false); runCurrent()
        now = 0; s.micDown(); runCurrent(); s.micUp()
        assertEquals(PanelMode.RESULT, s.ui.value.mode)
        assertEquals("Choose your speech connection first", s.ui.value.literal)
        assertEquals("studio", s.ui.value.openApp)
        assertEquals(0, mic.started)
        failing.close()
    }

    @Test fun `a capture failure shows an error and a notification when hidden`() = runTest(dispatcher) {
        focus()
        host.visible = false
        holdTake()
        mic.finish(CapturedAudio(ByteArray(32000))); settle()
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals(listOf(false), host.notifications)
        assertTrue(host.committed.isEmpty())
    }

    /** A take that ends in an error: the recording holds no speech. */
    private fun TestScope.failedTake(i: EditorInfo = info()) {
        focus(i)
        holdTake()
        mic.finish(CapturedAudio(ByteArray(32000))); settle()
        assertEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `an error stays on screen after 2 and a half seconds and after ten, with the link to the app`() = runTest(dispatcher) {
        failedTake()
        val shown = session.ui.value.literal
        advanceTimeBy(2_600); runCurrent()
        assertEquals(PillKind.ERROR, session.ui.value.icon); assertEquals(shown, session.ui.value.literal)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(PanelMode.RESULT, session.ui.value.mode); assertEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals("studio", session.ui.value.openApp)
    }

    @Test fun `a route problem error also stays`() = runTest(dispatcher) {
        val failing = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("Choose your speech connection first") }, { true })
        val s = VoiceKeyboardSession(failing, host, scope, { now }, { }, io = dispatcher)
        s.begin(); s.onStartInput(info(), false); runCurrent()
        now = 0; s.micDown(); runCurrent(); s.micUp()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(PillKind.ERROR, s.ui.value.icon); assertEquals("studio", s.ui.value.openApp)
        failing.close()
    }

    @Test fun `an error clears when the mic goes down`() = runTest(dispatcher) {
        failedTake()
        now = 2_000; session.micDown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertNull(session.ui.value.openApp)
    }

    @Test fun `an error clears on mic down even when the take is not allowed to start`() = runTest(dispatcher) {
        failedTake()
        host.locked = true
        session.micDown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals(1, mic.started) // only the failed take
    }

    @Test fun `an error clears when the mic is clicked and when a take starts`() = runTest(dispatcher) {
        failedTake()
        session.micClick(); runCurrent()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
    }

    @Test fun `an error clears on a key press`() = runTest(dispatcher) {
        failedTake()
        session.keyPressed()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertFalse(session.ui.value.audioKept)
    }

    @Test fun `an error clears when the panel was hidden and is shown again`() = runTest(dispatcher) {
        host.kept = true
        failedTake(); runCurrent()
        assertTrue(session.ui.value.audioKept)
        session.onPanelHidden()
        assertEquals(PillKind.ERROR, session.ui.value.icon) // hiding alone keeps it for the next look
        session.onPanelShown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertFalse(session.ui.value.audioKept)
        assertNull(session.ui.value.openApp)
    }

    /** What the system does on a device when an app restarts input in the field the panel is already showing for. */
    @Test fun `a restart of the same field while the panel stays visible keeps the error`() = runTest(dispatcher) {
        host.kept = true
        failedTake(); runCurrent()
        val shown = session.ui.value.literal
        session.onStartInput(info(), true)
        session.onPanelShown() // onStartInputView(restarting = true) follows onStartInput on a device
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals(shown, session.ui.value.literal)
        assertTrue(session.ui.value.audioKept)
        assertEquals("studio", session.ui.value.openApp)
        // Again, and after the old display time: still there, until the person acts.
        session.onStartInput(info(), true); session.onPanelShown()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        session.keyPressed()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `a restart after the panel was hidden clears the error on the next show`() = runTest(dispatcher) {
        failedTake()
        session.onPanelHidden()
        session.onStartInput(info(), true)
        session.onPanelShown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `a new target field clears the error even when the panel never left`() = runTest(dispatcher) {
        failedTake()
        session.onStartInput(info(field = 9), true) // another field in the same window
        session.onPanelShown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        failedTake(info(pkg = "com.example.other"))
        session.onStartInput(info(), false) // another app's field
        session.onPanelShown()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `showing the panel still clears a notice that is not an error`() = runTest(dispatcher) {
        focus(); host.before = "Hi"
        fullTake()
        assertEquals(StatusId.INSERTED, session.ui.value.status)
        session.onStartInput(info(), true); session.onPanelShown()
        assertNotEquals(StatusId.INSERTED, session.ui.value.status)
    }

    @Test fun `an error clears for a new field but not for a restart in the same field`() = runTest(dispatcher) {
        failedTake()
        session.onStartInput(info(), true)
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        session.onStartInput(info(field = 9), false)
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `the kept line shows only when the host says the audio is kept`() = runTest(dispatcher) {
        host.kept = true
        failedTake()
        runCurrent()
        assertTrue(session.ui.value.audioKept)
        assertEquals(listOf(controller.state.value.sessionId), host.keptAsked)
        advanceTimeBy(10_000); runCurrent()
        assertTrue(session.ui.value.audioKept)
        session.keyPressed()
        assertFalse(session.ui.value.audioKept)
    }

    @Test fun `an interrupted take says where the audio is once, not twice`() = runTest(dispatcher) {
        host.kept = true
        focus(); holdTake(); runCurrent()
        // The controller reaches this state when its processing job dies; no public path produces it in a unit test.
        @Suppress("UNCHECKED_CAST")
        val flow = StudioController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(controller) as MutableStateFlow<StudioState>
        flow.value = flow.value.copy(phase = StudioPhase.ERROR, message = "Processing stopped unexpectedly. Your audio is kept in Notes.", failure = StudioFailure(fault = StudioFault.INTERRUPTED))
        runCurrent()
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        assertEquals("Processing stopped unexpectedly. Your audio is kept in Notes.", session.ui.value.literal)
        assertFalse(session.ui.value.audioKept)
        assertTrue(host.keptAsked.isEmpty())
    }

    @Test fun `a take started by another surface clears the error and the mic never stops it by surprise`() = runTest(dispatcher) {
        host.kept = true
        failedTake(); runCurrent()
        assertEquals(PillKind.ERROR, session.ui.value.icon)
        controller.start(source = "studio"); runCurrent()
        assertEquals(PanelMode.BUSY, session.ui.value.mode)
        assertEquals(MicAction.STOP_OTHER, session.ui.value.mic)
        assertNull(session.ui.value.openApp)
        assertFalse(session.ui.value.audioKept)
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `no kept line when the recording is not there`() = runTest(dispatcher) {
        host.kept = false
        failedTake(); runCurrent()
        assertFalse(session.ui.value.audioKept)
        assertEquals(PillKind.ERROR, session.ui.value.icon)
    }

    @Test fun `an incognito take never shows the kept line and never asks the store`() = runTest(dispatcher) {
        host.kept = true
        failedTake(info(ime = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)); runCurrent()
        assertFalse(session.ui.value.audioKept)
        assertTrue(host.keptAsked.isEmpty())
        assertEquals(PillKind.ERROR, session.ui.value.icon)
    }

    /** A session whose kept lookup runs on its own scheduler, so the test decides when the answer arrives. */
    private fun lateIoSession(ioScheduler: TestCoroutineScheduler) {
        scope.cancel(); scope = CoroutineScope(dispatcher)
        session = VoiceKeyboardSession(controller, host, scope, { now }, { owned = it }, io = StandardTestDispatcher(ioScheduler))
        session.begin()
    }

    @Test fun `a late kept answer never lands on a newer notice`() = runTest(dispatcher) {
        host.kept = true
        val ioScheduler = TestCoroutineScheduler()
        lateIoSession(ioScheduler)
        failedTake(); runCurrent()
        // The read has not run: the error shows without the kept line.
        assertTrue(host.keptAsked.isEmpty())
        assertFalse(session.ui.value.audioKept)
        // The person acts before the answer comes back.
        session.keyPressed(); runCurrent()
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        // Now the read finishes, late.
        ioScheduler.runCurrent(); runCurrent()
        assertFalse(session.ui.value.audioKept)
        assertNotEquals(PillKind.ERROR, session.ui.value.icon)
        assertNull(session.ui.value.openApp)
    }

    @Test fun `a kept answer that arrives in time lands on its own error`() = runTest(dispatcher) {
        host.kept = true
        val ioScheduler = TestCoroutineScheduler()
        lateIoSession(ioScheduler)
        failedTake(); runCurrent()
        assertFalse(session.ui.value.audioKept)
        ioScheduler.runCurrent(); runCurrent()
        assertEquals(listOf(controller.state.value.sessionId), host.keptAsked)
        assertTrue(session.ui.value.audioKept)
    }

    @Test fun `the voice keyboard never touches the clipboard`() = runTest(dispatcher) {
        val clipboard = app.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("x", "before"))
        focus(); fullTake()
        assertEquals("before", clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }

    @Test fun `carriage returns become a space in a single line field`() = runTest(dispatcher) {
        spoken = { StudioText("one\rtwo\r\nthree") }
        focus(); fullTake()
        assertEquals(listOf("one two three"), host.committed)
    }

    @Test fun `an autofill id mismatch on restart is a new target`() = runTest(dispatcher) {
        val a = android.view.View(app).autofillId
        val b = android.view.View(app).autofillId
        assertNotEquals(a, b)
        var next = a
        val s = VoiceKeyboardSession(controller, host, scope, { now }, { }, { next })
        s.onStartInput(info(), false)
        val first = s.currentTarget
        s.onStartInput(info(), true)
        assertEquals(first.generation, s.currentTarget.generation)
        next = b
        s.onStartInput(info(), true)
        assertEquals(first.generation + 1, s.currentTarget.generation)
    }

    @Test fun `another keyboard instance does not clear an orphaned take`() = runTest(dispatcher) {
        VoiceKeyboardPresence.ownedSession = null
        val a = VoiceKeyboardSession(controller, host, scope, { now })
        a.begin(); a.onStartInput(info(), false); runCurrent()
        now = 0; a.micDown(); runCurrent(); now = 800; a.micUp(); runCurrent()
        val x = controller.state.value.sessionId
        assertEquals(x, VoiceKeyboardPresence.ownedSession)
        a.onDestroy()
        assertTrue(VoiceKeyboardPresence.owns(x))
        assertEquals(x, VoiceKeyboardPresence.orphanedSession)
        val b = VoiceKeyboardSession(controller, host, scope, { now })
        b.begin(); b.onStartInput(info(field = 5), false); runCurrent()
        b.onDestroy()
        // The app only copies a take it does not own, so this one stays off the clipboard.
        assertTrue(VoiceKeyboardPresence.owns(x))
        VoiceKeyboardPresence.ownedSession = null
    }

    // --- Undo (ADR-010 BW-008) ---

    private fun undoInfo(start: Int? = 5, end: Int? = start, inputType: Int = InputType.TYPE_CLASS_TEXT, ime: Int = EditorInfo.IME_ACTION_SEND) =
        info(inputType, ime).apply { if (start != null) { initialSelStart = start!!; initialSelEnd = end!! } }
    private fun TestScope.advance(ms: Long) { now += ms; advanceTimeBy(ms); runCurrent() }
    /** One insertion with the panel staying (auto return off), then the caret report an editor sends after a commit. */
    private fun TestScope.insert(i: EditorInfo = undoInfo(), words: String = "Hello there", confirm: Boolean = true, before: CharSequence? = null): String {
        host.auto = false; host.before = before; spoken = { StudioText(words) }
        focus(i); fullTake()
        val committed = host.committed.lastOrNull().orEmpty()
        if (confirm && committed.isNotEmpty()) {
            val start = i.initialSelStart
            session.onSelection(start + committed.length, start + committed.length, -1, -1); runCurrent()
        }
        return committed
    }

    @Test fun `Undo shows only after the caret confirms the insertion and the panel stays`() = runTest(dispatcher) {
        val committed = insert(confirm = false)
        assertEquals("Hello there", committed)
        assertFalse("not armed until the caret confirms", session.ui.value.undo)
        session.onSelection(5 + committed.length, 5 + committed.length, -1, -1); runCurrent()
        assertTrue(session.ui.value.undo); assertEquals(StatusId.INSERTED, session.ui.value.status); assertEquals(PillKind.DONE, session.ui.value.icon)
    }
    @Test fun `an inserted raw fallback with no warning shows the polishing notice and offers no Undo`() = runTest(dispatcher) {
        // The route carries a polishing setup problem, so the controller marks the take a raw fallback and leaves the warning empty.
        host.auto = false; route = route.copy(cleanupWarning = "Polishing setup needed"); spoken = { StudioText("Hello there") }
        focus(undoInfo()); fullTake()
        session.onSelection(5 + 11, 5 + 11, -1, -1); runCurrent()
        assertEquals(listOf("Hello there"), host.committed.map { it.trim() })
        assertEquals(PillKind.NOTICE, session.ui.value.icon)
        assertEquals(StatusId.LITERAL, session.ui.value.status)
        assertEquals(overlayTestWords.text(R.string.note_polish_unavailable), session.ui.value.literal)
        assertFalse("the notice is read first, so Undo is not armed", session.ui.value.undo)
    }
    @Test fun `with auto return on no Undo is offered`() = runTest(dispatcher) {
        host.auto = true; spoken = { StudioText("Hello there") }
        focus(undoInfo()); fullTake()
        session.onSelection(5 + 11, 5 + 11, -1, -1); runCurrent()
        assertFalse(session.ui.value.undo)
    }

    @Test fun `Undo is not offered when the rules say no`() = runTest(dispatcher) {
        class Case(val name: String, val info: EditorInfo, val caret: Pair<Int, Int>?, val composing: Boolean = false, val words: String = "Hello there", val late: Long = 0)
        val cases = listOf(
            Case("caret unknown", undoInfo(start = null), 11 to 11),
            Case("selection replaced", undoInfo(5, 9), 16 to 16),
            Case("composing region", undoInfo(), 16 to 16, composing = true),
            Case("password field", undoInfo(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD), 16 to 16),
            Case("TYPE_NULL", undoInfo(inputType = InputType.TYPE_NULL), 16 to 16),
            Case("over 8,000 units", undoInfo(), 8_011 + 5 to 8_011 + 5, words = "a".repeat(8_001)),
            Case("caret lands elsewhere", undoInfo(), 0 to 0),
            Case("caret lands one short", undoInfo(), 15 to 15),
            Case("caret becomes a selection", undoInfo(), 5 to 16),
            Case("confirmation too late", undoInfo(), 16 to 16, late = KeyboardUndoRules.ARM_MS + 100),
        )
        for (case in cases) {
            host.committed.clear(); host.auto = false; spoken = { StudioText(case.words) }
            session.onFinishInput(); focus(case.info)
            // The editor reported a composing region before the take, so the words would replace it.
            if (case.composing) { session.onSelection(5, 5, 0, 3); runCurrent() }
            fullTake()
            if (host.committed.isEmpty()) continue            // a refused field never inserts: nothing to undo either
            if (case.late > 0) advance(case.late)
            case.caret?.let { session.onSelection(it.first, it.second, -1, -1); runCurrent() }
            assertFalse(case.name, session.ui.value.undo)
        }
    }

    @Test fun `the token drops on every event that makes Undo unsafe`() = runTest(dispatcher) {
        val events = listOf<Pair<String, () -> Unit>>(
            "another caret move" to { session.onSelection(2, 2, -1, -1) },
            "new input started" to { session.onStartInput(undoInfo(), false) },
            "input finished" to { session.onFinishInput() },
            "panel hidden" to { session.onPanelHidden() },
            "panel shown again" to { session.onPanelShown() },
            "a key press" to { session.keyPressed() },
            "a new take" to { session.micDown() },
        )
        for ((name, event) in events) {
            insert(); assertTrue("$name: armed first", session.ui.value.undo)
            event(); runCurrent()
            assertFalse(name, session.ui.value.undo)
            session.undo(); runCurrent()
            assertTrue("$name: Undo after the drop deletes nothing", host.undoRequests.isEmpty())
            session.micCancel(); session.discard(); runCurrent()
        }
    }
    @Test fun `the token expires after six seconds`() = runTest(dispatcher) {
        insert(); assertTrue(session.ui.value.undo)
        advance(KeyboardUndoRules.UNDO_MS - 100); assertTrue(session.ui.value.undo)
        advance(200); assertFalse(session.ui.value.undo)
        session.undo(); runCurrent(); assertTrue(host.undoRequests.isEmpty())
    }
    @Test fun `keyguard locked at the tap drops the token and deletes nothing`() = runTest(dispatcher) {
        insert(); host.locked = true
        session.undo(); runCurrent()
        assertTrue(host.undoRequests.isEmpty()); assertFalse(session.ui.value.undo)
    }

    @Test fun `Undo removes exactly the inserted words and says so`() = runTest(dispatcher) {
        val committed = insert()
        session.undo(); runCurrent()
        assertEquals(listOf(committed), host.undoRequests)
        session.onSelection(5, 5, -1, -1); runCurrent()
        assertEquals(StatusId.UNDONE_KEPT, session.ui.value.status); assertFalse(session.ui.value.undo)
        session.undo(); runCurrent()
        assertEquals("the token is spent", 1, host.undoRequests.size)
    }
    private fun TestScope.undoInserted() {
        insert()
        session.undo(); runCurrent()
        session.onSelection(5, 5, -1, -1); runCurrent()
    }

    @Test fun `Undo with history off does not claim the words are in Notes`() = runTest(dispatcher) {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        undoInserted()
        assertEquals(StatusId.UNDONE, session.ui.value.status)
    }

    @Test fun `Undo in a private session does not claim the words are in Notes`() = runTest(dispatcher) {
        controller.privateSession(true)
        undoInserted()
        assertEquals(StatusId.UNDONE, session.ui.value.status)
    }
    @Test fun `an incognito field is allowed, stays private and says so`() = runTest(dispatcher) {
        val private = undoInfo(ime = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        val committed = insert(private)
        assertTrue(session.ui.value.undo); assertTrue(session.ui.value.privateBadge)
        session.undo(); runCurrent()
        session.onSelection(5, 5, -1, -1); runCurrent()
        assertEquals(listOf(committed), host.undoRequests); assertEquals(StatusId.UNDONE, session.ui.value.status)
        assertTrue("an incognito take is never saved", repo.entries().isEmpty())
    }
    @Test fun `text that changed since the insertion deletes nothing and says why`() = runTest(dispatcher) {
        insert(); host.undoOutcome = UndoOutcome.MISMATCH
        session.undo(); runCurrent()
        assertEquals(StatusId.UNDO_CHANGED, session.ui.value.status)
        assertFalse(session.ui.value.undo)
        session.undo(); runCurrent(); assertEquals("no retry", 1, host.undoRequests.size)
    }
    @Test fun `a refused delete or a missing connection says so and keeps nothing`() = runTest(dispatcher) {
        for (outcome in listOf(UndoOutcome.REFUSED, UndoOutcome.NO_CONNECTION)) {
            host.undoRequests.clear(); insert(); host.undoOutcome = outcome
            session.undo(); runCurrent()
            assertEquals(StatusId.UNDO_REFUSED, session.ui.value.status)
            session.micCancel(); session.discard(); runCurrent()
        }
    }
    @Test fun `a delete the caret never confirms is reported`() = runTest(dispatcher) {
        insert(); session.undo(); runCurrent()
        advance(KeyboardUndoRules.CONFIRM_MS + 100)
        assertEquals(StatusId.UNDO_UNCONFIRMED, session.ui.value.status)
    }
    @Test fun `a second insertion replaces the token so Undo removes only the second`() = runTest(dispatcher) {
        val first = insert(words = "First words")
        host.committed.clear(); host.auto = false; spoken = { StudioText("Second words") }
        session.onSelection(5 + first.length, 5 + first.length, -1, -1)
        session.onStartInput(undoInfo(start = 5 + first.length), true); session.onPanelShown(); runCurrent()
        fullTake()
        val second = host.committed.single()
        session.onSelection(5 + first.length + second.length, 5 + first.length + second.length, -1, -1); runCurrent()
        session.undo(); runCurrent()
        assertEquals(listOf(second), host.undoRequests)
    }

    @Test fun `destroying the keyboard drops the token`() = runTest(dispatcher) {
        insert(); assertTrue(session.ui.value.undo)
        session.onDestroy()
        session.undo(); runCurrent()
        assertTrue(host.undoRequests.isEmpty())
    }
    @Test fun `no Undo when the panel is not on screen`() = runTest(dispatcher) {
        host.visible = false
        insert()
        assertFalse(session.ui.value.undo)
    }
    @Test fun `a provider switch notice and a cleanup warning are still shown after the caret confirms, and carry no Undo`() = runTest(dispatcher) {
        val run = FlowRun().apply { observeTrouble("ElevenLabs", FlowNotice.Reason.UNAVAILABLE); observeOk("Groq", 1000) }
        route = route.copy(steps = listOf(RouteStep(FlowStep("ElevenLabs", addedAt = 1), "ElevenLabs", "m", FakeEngine())), run = run, cleanupWarning = "Polishing setup needed")
        spoken = { StudioText("Hello there", warning = "Polishing unavailable", cleanupOutcome = "raw_fallback") }
        host.auto = false
        focus(undoInfo()); fullTake()
        session.onSelection(5 + 11, 5 + 11, -1, -1); runCurrent()
        assertEquals(StatusId.FLOW_SWITCHED, session.ui.value.status); assertFalse(session.ui.value.undo)
        assertEquals("Groq", app.appPrefs().getString(FlowNotice.LAST_PRODUCER, null))
        advance(OverlayPill.FLOW_NOTICE_MS + 50)
        assertEquals(StatusId.LITERAL, session.ui.value.status); assertEquals("Polishing unavailable", session.ui.value.literal); assertFalse(session.ui.value.undo)
        session.undo(); runCurrent(); assertTrue("no token, nothing deleted", host.undoRequests.isEmpty())
    }
    @Test fun `a cleanup warning alone also keeps its notice instead of Undo`() = runTest(dispatcher) {
        route = route.copy(cleanupWarning = "Polishing setup needed")
        spoken = { StudioText("Hello there", warning = "Polishing unavailable", cleanupOutcome = "raw_fallback") }
        host.auto = false
        focus(undoInfo()); fullTake()
        session.onSelection(5 + 11, 5 + 11, -1, -1); runCurrent()
        assertEquals("Polishing unavailable", session.ui.value.literal); assertFalse(session.ui.value.undo)
    }
    @Test fun `a cleanup warning reaches the panel through the phone's words and never as the stored key`() = runTest(dispatcher) {
        host.storedMarker = "phone-language:"
        route = route.copy(cleanupWarning = "Polishing setup needed")
        spoken = { StudioText("Hello there", warning = "Polishing unavailable", cleanupOutcome = "raw_fallback") }
        focus(); fullTake()
        assertEquals(StatusId.LITERAL, session.ui.value.status)
        assertEquals("phone-language:Polishing unavailable", session.ui.value.literal)
    }
    @Test fun `a caret that does not come back after the delete is reported, not dropped silently`() = runTest(dispatcher) {
        insert(); session.undo(); runCurrent()
        session.onSelection(9, 9, -1, -1); runCurrent()
        assertEquals(StatusId.UNDO_UNCONFIRMED, session.ui.value.status)
    }
    @Test fun `the words are never logged`() = runTest(dispatcher) {
        org.robolectric.shadows.ShadowLog.clear()
        val sentinel = "ZEBRA-SENTINEL-4471"
        insert(words = sentinel)
        host.undoOutcome = UndoOutcome.MISMATCH; session.undo(); runCurrent()
        insert(words = sentinel); session.undo(); runCurrent(); session.onSelection(5, 5, -1, -1); runCurrent()
        assertTrue(org.robolectric.shadows.ShadowLog.getLogs().none { it.msg.contains(sentinel) || (it.throwable?.toString()?.contains(sentinel) == true) })
        val token = InsertToken("s", 1, sentinel, false, 1L)
        assertFalse(token.toString().contains(sentinel))
    }
    @Test fun `the Undo code has no logging at all`() {
        val dir = java.io.File("src/main/kotlin/dev/sudharsana/babbleflow")
        for (name in listOf("KeyboardUndo.kt", "VoiceKeyboardSession.kt", "VoiceKeyboardService.kt")) {
            val text = java.io.File(dir, name).readText()
            assertFalse("$name logs", Regex("android\\.util\\.Log|\\bLog\\.[a-z]\\(|println\\(|Timber").containsMatchIn(text))
        }
    }

    // ---- language toggle (design language-toggle, P2) ----------------------------------------------------------------------------
    /** A session over a controller whose language route is a fake, with the pair English and Tamil on. The flag and the pair are restored by [cleanupPair]. */
    private val oldFlag = BilingualFlags.feature
    @After fun cleanupPair() { BilingualFlags.feature = oldFlag; LanguagePair.refresh() }

    private fun pairSession(): VoiceKeyboardSession {
        BilingualFlags.feature = true
        LanguagePair.install(app); assertTrue(LanguagePair.setPair(app, "en", "ta"))
        controller = main.own(StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> spoken() }, { route }, { true },
            languageRoute = { language, run -> route.copy(languages = setOf(language), pairLanguage = language, run = run ?: FlowRun()) }))
        scope.cancel(); scope = CoroutineScope(dispatcher)
        session = VoiceKeyboardSession(controller, host, scope, { now }, { owned = it }, io = dispatcher)
        session.begin()
        return session
    }

    @Test fun `the keyboard and the recorder show the same selection`() = runTest(dispatcher) {
        pairSession(); focus()
        assertEquals("en", session.ui.value.toggle!!.shown)
        controller.setLanguage("ta")                       // what the recorder's toggle calls
        session.refresh()
        assertEquals("ta", session.ui.value.toggle!!.shown)
        assertEquals(LanguageToggleRules.shown(controller.state.value), session.ui.value.toggle!!.shown)
        session.setLanguage("en")                          // what the keyboard's toggle calls
        assertEquals("en", LanguageToggleRules.shown(controller.state.value))
    }

    @Test fun `no toggle while the pair is not active`() = runTest(dispatcher) {
        focus()
        assertNull(session.ui.value.toggle)
    }

    @Test fun `a flip during a hold sets the next recording, a flip in a locked recording sets this one`() = runTest(dispatcher) {
        pairSession(); focus()
        now = 0; session.micDown(); runCurrent()          // finger still down: a hold
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        session.setLanguage("ta")
        assertEquals("en", controller.state.value.takeLanguage); assertEquals("ta", controller.state.value.nextLanguage)
        assertEquals("the toggle shows this recording's language during a recording", "en", session.ui.value.toggle!!.shown)
        now = 5_000; session.micUp(); runCurrent()        // released after the hold time: stop
        mic.finish(audio); settle()
        // A tap-locked recording: the flip is for this take.
        focus()
        now = 10_000; session.micDown(); now = 10_050; session.micUp(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase); assertTrue(controller.state.value.locked)
        val next = controller.state.value.nextLanguage
        session.setLanguage(if (controller.state.value.takeLanguage == "en") "ta" else "en")
        assertEquals(next, controller.state.value.nextLanguage)
        assertNotEquals(controller.state.value.startLanguage, controller.state.value.takeLanguage)
        assertTrue(controller.state.value.flipNoticeShown); assertTrue(session.ui.value.toggle!!.flipNotice)
        session.micCancel(); controller.cancel(); runCurrent()
    }

    @Test fun `the marker cannot end a recording and opens Models when idle`() = runTest(dispatcher) {
        pairSession(); focus()
        session.openModels("ta")
        assertEquals(listOf("ta"), host.models)
        session.openModels("zz")                           // not a known code
        assertEquals(listOf("ta"), host.models)
        now = 0; session.micDown(); runCurrent()
        assertFalse("not tappable during a recording", session.ui.value.toggle!!.markerTappable)
        session.openModels("ta")
        assertEquals("the session refuses it too", listOf("ta"), host.models)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        session.micCancel(); controller.cancel(); runCurrent()
    }

    @Test fun `the toggle is disabled while the phone is locked`() = runTest(dispatcher) {
        pairSession(); focus()
        assertTrue(session.ui.value.toggle!!.enabled)
        // The screen off path reads the keyguard again, see the test on how often the session asks.
        host.locked = true; session.onPanelHidden()
        assertFalse(session.ui.value.toggle!!.enabled)
    }

    @Test fun `a lock seen at the screen off does not outlive the unlock when the panel is redrawn`() = runTest(dispatcher) {
        pairSession(); focus()
        host.locked = true; session.onPanelHidden()
        assertFalse(session.ui.value.toggle!!.enabled)
        host.locked = false; session.refresh()
        assertTrue("the unlock shows without another show", session.ui.value.toggle!!.enabled)
    }

    @Test fun `a tap after an unlock reads the keyguard anew and the mic works`() = runTest(dispatcher) {
        pairSession(); focus()
        host.locked = true; session.onPanelHidden()
        assertEquals(MicAction.DISABLED, session.ui.value.mic)
        host.locked = false
        now = 0; session.micDown(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        session.micCancel(); controller.cancel(); runCurrent()
    }

    @Test fun `the microphone grant and the keyguard are read once per show, not on every level tick`() = runTest(dispatcher) {
        focus()
        val mics = host.micReads; val locks = host.keyguardReads
        session.onPanelShown(); runCurrent()
        assertEquals("one read of the grant per show", mics + 1, host.micReads); assertEquals("one read of the keyguard per show", locks + 1, host.keyguardReads)
        session.onStartInput(info(field = 8), false); runCurrent()
        assertEquals(mics + 2, host.micReads); assertEquals(locks + 2, host.keyguardReads)
        now = 0; session.micDown(); runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        val micsInTake = host.micReads; val locksInTake = host.keyguardReads
        for (i in 1..50) { mic.level!!(((i - 1) % 10 + 1) / 10f, i * 100L); runCurrent() }
        assertEquals("the panel still follows the level", 1f, session.ui.value.level, 1e-6f)
        assertEquals("no read of the grant on a level tick", micsInTake, host.micReads)
        assertEquals("no read of the keyguard on a level tick", locksInTake, host.keyguardReads)
        session.micCancel(); controller.cancel(); runCurrent()
    }

    @Test fun `a grant given while the panel is hidden shows at the next show`() = runTest(dispatcher) {
        host.granted = false
        focus()
        assertEquals(MicAction.ALLOW, session.ui.value.mic)
        session.onPanelHidden(); host.granted = true
        session.onPanelShown(); runCurrent()
        assertEquals(MicAction.START, session.ui.value.mic)
    }

    @Test fun `a grant given while the panel is only hidden shows on the next redraw, without a new show`() = runTest(dispatcher) {
        host.granted = false
        focus()
        assertEquals(MicAction.ALLOW, session.ui.value.mic)
        session.onPanelHidden()                            // reads the facts with the grant off
        assertEquals(MicAction.ALLOW, session.ui.value.mic)
        host.granted = true                                // the window is shown again without onStartInputView, so onPanelShown does not run
        session.refresh()
        assertEquals("the grant shows at once, as the redraw read it before the cache", MicAction.START, session.ui.value.mic)
    }

    @Test fun `loading the language model is its own status, with the language code kept for the panel`() {
        val processing = StudioState(phase = StudioPhase.PROCESSING, source = "keyboard", sessionId = "s", loadingLanguage = "ta")
        val ui = KeyboardPanel.map(PanelInput(processing, "s", FieldPolicy(), true, false))
        assertEquals(StatusId.LOADING_LANGUAGE_MODEL, ui.status); assertEquals("ta", ui.literal)
        assertEquals(StatusId.TRANSCRIBING, KeyboardPanel.map(PanelInput(processing.copy(loadingLanguage = null), "s", FieldPolicy(), true, false)).status)
    }

    // ---- security review fixes ---------------------------------------------------------------------------------------------------

    @Test fun `the marker opens nothing while locked, recording or processing`() = runTest(dispatcher) {
        pairSession(); focus()
        host.locked = true
        session.openModels("ta"); assertEquals(emptyList<String>(), host.models)
        host.locked = false
        val gate = CompletableDeferred<StudioText>(); spoken = { gate.await() }
        fullTakeStart(gate)
        assertEquals(StudioPhase.PROCESSING, controller.state.value.phase)
        session.openModels("ta"); assertEquals("not during processing", emptyList<String>(), host.models)
        gate.complete(StudioText("done")); settle()
        session.openModels("ta"); assertEquals(listOf("ta"), host.models)
    }

    private fun TestScope.fullTakeStart(gate: CompletableDeferred<StudioText>) {
        holdTake(); mic.finish(audio); runCurrent()
        awaitTrue("the take to reach PROCESSING", seen = { "${controller.state.value.phase} ${controller.state.value.message}" }) { runCurrent(); controller.state.value.phase == StudioPhase.PROCESSING }
    }

    @Test fun `a flip is ignored while locked, in a password field and in a no microphone field`() = runTest(dispatcher) {
        pairSession(); focus()
        host.locked = true
        session.setLanguage("ta"); assertNull(controller.state.value.nextLanguage)
        host.locked = false
        focus(info(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        session.setLanguage("ta"); assertNull(controller.state.value.nextLanguage)
        assertFalse(session.ui.value.toggle!!.enabled)
    }

    @Test fun `a flip is ignored while another surface owns the recording`() = runTest(dispatcher) {
        pairSession(); focus()
        controller.start(); runCurrent()                     // the recorder's own take, not the keyboard's
        val take = controller.state.value.takeLanguage
        session.setLanguage(if (take == "en") "ta" else "en")
        assertEquals(take, controller.state.value.takeLanguage); assertNull(controller.state.value.nextLanguage)
        controller.cancel(); runCurrent()
    }

    @Test fun `a language chosen in an incognito field is dropped when that field closes, a normal field's is kept`() = runTest(dispatcher) {
        pairSession()
        val incognito = info(ime = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_SEND)
        focus(incognito)
        session.setLanguage("ta"); assertEquals("ta", controller.state.value.nextLanguage)
        session.onFinishInput(); assertNull("dropped when the incognito field closes", controller.state.value.nextLanguage)
        assertFalse(app.appPrefs().contains(LanguagePair.LAST_KEY))
        // Moving to a normal field drops it too.
        focus(incognito); session.setLanguage("ta")
        focus(info(field = 8)); assertNull(controller.state.value.nextLanguage)
        // A choice made in a normal field stays.
        session.setLanguage("ta"); session.onFinishInput(); assertEquals("ta", controller.state.value.nextLanguage)
        // A choice that was already there before the incognito field opened is not removed by it.
        focus(incognito); session.setLanguage("ta"); session.onFinishInput(); assertEquals("ta", controller.state.value.nextLanguage)
    }

    // --- a result only the shared state holds is never replaced from the keyboard (reliability-05) ---

    /** A take on the Recorder's own surface, as the screen starts it, finished with [data]. */
    private fun TestScope.recorderTake(data: CapturedAudio = audio) {
        controller.start(); runCurrent(); controller.stop(); runCurrent(); mic.finish(data); settle()
    }

    private fun filesOf(root: File): Map<String, List<Byte>> = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() }

    /** Taps the mic every way a person can (hold, then screen reader click): each is refused alike and nothing of [held] is touched. */
    private suspend fun TestScope.assertRefused(held: StudioState, files: () -> Map<String, List<Byte>> = { emptyMap() }) {
        val started = mic.started; val entries = repo.entries(); val before = files()
        // The panel is read before the next suspending call: that lets the test clock run past the notice.
        repeat(2) { round ->
            when (round) { 0 -> { session.micDown(); runCurrent(); session.micUp(); runCurrent() }; else -> { session.micClick(); runCurrent() } }
            assertEquals("no take started", started, mic.started)
            assertEquals("the held result is untouched", held, controller.state.value)
            val ui = session.ui.value
            assertEquals(PanelMode.RESULT, ui.mode); assertEquals(StatusId.FINISH_LAST_TAKE, ui.status); assertEquals(PillKind.ERROR, ui.icon)
            assertEquals("a tap on the notice opens the Recorder", Routes.STUDIO, ui.openApp)
        }
        session.openApp(session.ui.value.openApp!!); assertEquals(listOf(Routes.STUDIO), host.apps)
        assertEquals(entries, repo.entries()); assertEquals(before, files())
    }

    @Test fun `an unsaved Recorder result is not replaced by a keyboard take`() = runTest(dispatcher) {
        focus(); controller.privateSession(true); recorderTake()
        val held = controller.state.value
        assertEquals(StudioPhase.READY, held.phase); assertNull(held.entryId); assertEquals("studio", held.source)
        assertRefused(held)
    }

    @Test fun `an edited unsaved draft is not replaced by a keyboard take`() = runTest(dispatcher) {
        focus(); recorderTake()
        assertNotNull(controller.state.value.entryId)
        controller.setDraft(controller.state.value.sessionId, "typed on the Recorder")
        val held = controller.state.value
        assertTrue(held.draftDirty)
        assertRefused(held)
    }

    @Test fun `a failed take with a temporary recording and Retry is not replaced by a keyboard take`() = runTest(dispatcher) {
        focus()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(File(app.cacheDir, "held-${UUID.randomUUID()}"), AesHistoryCipher { key })
        store.create("held-take", 16000); store.append("held-take", audio.pcm)
        spoken = { throw SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection to your server") }
        controller.privateSession(true)
        recorderTake(CapturedAudio(recording = store.get("held-take"), store = store, temporary = true))
        val held = controller.state.value
        assertEquals(StudioPhase.ERROR, held.phase); assertTrue("Retry is offered", held.retry)
        assertTrue("the recording is on disk", filesOf(store.root).isNotEmpty())
        assertRefused(held) { filesOf(store.root) }
        // Retry still works on the same audio afterwards: nothing was disposed.
        spoken = { StudioText("Hello there") }
        controller.retry(); settle()
        assertEquals(StudioPhase.READY, controller.state.value.phase)
        store.root.deleteRecursively()
    }

    @Test fun `a saved Recorder result does not block a keyboard take`() = runTest(dispatcher) {
        focus(); recorderTake()
        assertNotNull(controller.state.value.entryId); assertFalse(controller.state.value.holdsUnsavedText)
        val started = mic.started
        session.micDown(); runCurrent()
        assertEquals(started + 1, mic.started); assertEquals("keyboard", controller.state.value.source)
        assertNotEquals(StatusId.FINISH_LAST_TAKE, session.ui.value.status)
        session.micCancel(); runCurrent()
    }

    @Test fun `the keyboard's own delivered result does not block its next take`() = runTest(dispatcher) {
        focus(); controller.privateSession(true)
        fullTake()
        val own = controller.state.value
        assertEquals(listOf("Hello there"), host.committed.map { it.trim() })
        assertEquals(StudioPhase.READY, own.phase); assertNull(own.entryId); assertEquals("keyboard", own.source); assertFalse(own.copyPending)
        val started = mic.started
        now = 5_000; session.micDown(); runCurrent()
        assertEquals(started + 1, mic.started); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        assertNotEquals(StatusId.FINISH_LAST_TAKE, session.ui.value.status)
        session.micCancel(); runCurrent()
    }
}
