package dev.sudharsana.babbleflow

import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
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
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

/** The real overlay service driven by a real controller: an error stays until the user acts on it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayErrorServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private var service: DictationOverlayService? = null
    private var complete: ((CapturedAudio) -> Unit)? = null
    private var hang = false
    private var requests = 0
    private val audio = CapturedAudio(TestPcm.speech1s())

    /** Set, the app has no microphone permission. */
    private var noPermission = false
    private var failureKind = FailureKind.OFFLINE
    private var model = "whisper-large-v3"

    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.5f, 1000) }
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-error-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic },
            StudioSpeechProcessor { _, _ ->
                requests++
                if (hang) kotlinx.coroutines.awaitCancellation()
                throw SpeechFailed(failureKind, Delivery.NOT_SENT, "No connection to your server")
            },
            { StudioRoute(false, model, "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { !noPermission })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
    }

    @After fun cleanup() { service?.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun waitFor(phase: StudioPhase) {
        val deadline = System.currentTimeMillis() + 10_000
        while (controller.state.value.phase != phase && System.currentTimeMillis() < deadline) { idleFor(50); Thread.sleep(10) }
        idleFor(50)
        assertEquals(phase, controller.state.value.phase)
    }

    private fun fail() {
        controller.start(copyOnReady = true, fromOverlay = true)
        complete!!(audio)
        waitFor(StudioPhase.ERROR)
    }

    private fun overlay() = DictationOverlayService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }.get(service) as FrameLayout
    private fun panel() = DictationOverlayService::class.java.getDeclaredField("errorPanel").apply { isAccessible = true }.get(service) as View?
    private fun pillText() = (DictationOverlayService::class.java.getDeclaredField("pillText").apply { isAccessible = true }.get(service) as TextView).text.toString()

    private fun labels(view: View?): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }
    private fun row(label: String) = labels(panel()).firstOrNull { it.text.toString() == label && it.isClickable }

    @Test fun `an error is read then waits as a chip for as long as it takes, and a tap opens its options`() {
        fail()
        val first = service!!.pillSnapshot()
        assertEquals(PillKind.ERROR, first.kind);assertTrue(first.recoverable);assertFalse(first.collapsed)
        assertEquals(Problems.speech(FailureKind.OFFLINE, "No connection to your server"), pillText())
        idleFor(OverlayPill.ERROR_READ_MS + 100)
        assertTrue("settled into the chip", service!!.pillSnapshot().collapsed);assertEquals(app.getString(OverlayPill.CHIP_RES), pillText())
        idleFor(60 * 60 * 1000L)
        assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind);assertTrue(service!!.pillSnapshot().collapsed)
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        assertNull(panel())
        overlay().performClick()
        assertNotNull("tap opens the panel", panel())
        assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind)
        overlay().performClick()
        assertNull("a second tap closes it, the error stays", panel());assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind)
    }

    @Test fun `with no live text field the panel offers no retry and the audio is not resent`() {
        fail()
        val sent = requests
        overlay().performClick()
        assertNull("the field the take began in is gone", row("Retry"))
        assertNotNull(row("Dismiss"))
        // Even a forced Retry action is refused: the field check is repeated at the tap.
        service!!.performErrorAction(ErrorAction.RETRY, controller.state.value.sessionId, OverlayErrors.classify(controller.state.value, ErrorFacts(), overlayTestText))
        idleFor(200)
        assertEquals(sent, requests);assertEquals(StudioPhase.ERROR, controller.state.value.phase)
    }

    @Test fun `the panel never takes focus from the keyboard or the field`() {
        assertTrue(DictationOverlayService.ERROR_PANEL_FLAGS and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertEquals(0, DictationOverlayService.ERROR_PANEL_FLAGS and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
    }

    @Test fun `dismiss ends the error, removes the panel and leaves nothing covering the field`() {
        fail()
        overlay().performClick()
        row("Dismiss")!!.performClick()
        idleFor(300)
        assertNull(panel());assertEquals(PillKind.HIDDEN, service!!.pillSnapshot().kind)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        // A later take starts clean: the old failure is gone.
        controller.start(copyOnReady = true, fromOverlay = true)
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase);assertNull(controller.state.value.failure)
        controller.cancel()
    }

    private fun chooseSettings() = service!!.performErrorAction(ErrorAction.SETTINGS, controller.state.value.sessionId,
        OverlayErrors.classify(controller.state.value, ErrorFacts(), overlayTestText))

    @Test fun `Settings keeps a failed private take and its audio until Dismiss`() {
        failureKind = FailureKind.KEY_REJECTED
        controller.privateSession(true)
        fail()
        overlay().performClick()
        chooseSettings()
        idleFor(300)
        assertNull(panel()); assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind)
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        assertTrue("the take still offers Retry, so its audio is held", controller.state.value.retry)
        // What the Recorder's Retry does once the cause has cleared with the same connection and key: the same audio is sent again.
        val sent = requests
        controller.retry()
        val deadline = System.currentTimeMillis() + 10_000
        while (requests == sent && System.currentTimeMillis() < deadline) { idleFor(50); Thread.sleep(10) }
        assertEquals(sent + 1, requests)
        waitFor(StudioPhase.ERROR)
    }

    @Test fun `Settings keeps a take whose Retry was refused because the settings changed`() {
        failureKind = FailureKind.KEY_REJECTED
        fail()
        model = "another-model"
        controller.retry()
        idleFor(100)
        assertFalse(controller.state.value.retry)
        chooseSettings()
        idleFor(300)
        assertEquals("only Dismiss ends it", StudioPhase.ERROR, controller.state.value.phase)
        assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind)
    }

    @Test fun `Settings ends a microphone permission error, which holds no take`() {
        noPermission = true
        controller.start(copyOnReady = true, fromOverlay = true)
        waitFor(StudioPhase.ERROR)
        assertEquals(StudioFault.MIC_PERMISSION, controller.state.value.failure?.fault)
        chooseSettings()
        idleFor(300)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase); assertEquals(PillKind.HIDDEN, service!!.pillSnapshot().kind)
    }

    /** Bookkeeping that runs only when the test says, so a delete cannot win the race with what a surface says. */
    private class Held : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { queue.add(block) }
        fun runAll() { while (true) (queue.poll() ?: return).run() }
    }

    private fun historyOn(on: Boolean) { app.appPrefs().edit().putBoolean("save_history", on).commit() }

    /** A real take in the library behind a new controller and service, whose bookkeeping the test holds. */
    private fun libraryService(held: Held): VoiceRecordingStore {
        service!!.onDestroy(); controller.close()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore.createForTest(java.io.File(app.cacheDir, "overlay-${UUID.randomUUID()}"), AesHistoryCipher { key })
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-marked-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic },
            StudioSpeechProcessor { _, _ ->
                requests++
                if (hang) kotlinx.coroutines.awaitCancellation()
                throw SpeechFailed(failureKind, Delivery.NOT_SENT, "No connection to your server")
            },
            { StudioRoute(false, model, "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true }, bookkeeping = held)
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        return store
    }

    /** The take under the session's id, as the real recorder stores it: the surfaces look the recording up by that id. */
    private fun take(store: VoiceRecordingStore): CapturedAudio {
        val id = controller.state.value.sessionId
        store.create(id, 16000); store.append(id, TestPcm.speech1s())
        return CapturedAudio(recording = store.modify(id) { it.copy(status = "saved") }, store = store)
    }

    private fun until(held: Held, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done() && System.currentTimeMillis() < deadline) { held.runAll(); idleFor(50); Thread.sleep(10) }
        assertTrue(done())
    }

    @Test fun `a failed take switched off while recording offers no kept line and no Open, and Dismiss deletes it`() {
        val held = Held(); val store = libraryService(held)
        try {
            controller.start(copyOnReady = true, fromOverlay = true); historyOn(false); controller.stop()
            val take = take(store); val id = take.recording!!.id
            complete!!(take)
            until(held) { controller.state.value.phase == StudioPhase.ERROR }
            idleFor(100)
            overlay().performClick()
            val shown = labels(panel()).map { it.text.toString() }
            assertFalse(shown.toString(), shown.any { app.getString(R.string.notes_audio_kept) in it })
            assertNull(row(app.getString(R.string.notes_open_recording)))
            assertTrue("held until it is dismissed", store.exists(id))
            row("Dismiss")!!.performClick()
            until(held) { !store.exists(id) }
        } finally { VoiceRecordingStore.resetForTest() }
    }

    private fun feedback() = (DictationOverlayService::class.java.getDeclaredField("feedbackView").apply { isAccessible = true }.get(service) as TextView).text.toString()

    /** Cancel from the pill while the delete still waits: nothing may say the audio is in Notes. */
    private fun cancelFromPill(whileRecording: Boolean) {
        hang = true
        val held = Held(); val store = libraryService(held)
        try {
            controller.start(copyOnReady = true, fromOverlay = true)
            if (whileRecording) historyOn(false)
            val take = take(store); val id = take.recording!!.id
            controller.stop(); complete!!(take)
            until(held) { controller.state.value.phase == StudioPhase.PROCESSING && service!!.pillSnapshot().kind == PillKind.PROGRESS && requests == 1 && (!whileRecording || store.get(id).status == VoiceRecording.DISCARDED) }
            historyOn(false)
            overlay().performClick(); idleFor(50)
            overlay().performClick(); idleFor(50)
            assertTrue("the delete has not run yet", store.exists(id))
            assertEquals(app.getString(R.string.vk_cancelled), feedback())
        } finally { held.runAll(); VoiceRecordingStore.resetForTest() }
    }
    @Test fun `cancel of a take switched off while recording does not say it is in Notes`() = cancelFromPill(whileRecording = true)
    @Test fun `cancel of a take switched off while transcribing does not say it is in Notes`() = cancelFromPill(whileRecording = false)

    @Test fun `a processing pill that stalls says so, and a double tap cancels it`() {
        hang = true
        controller.start(copyOnReady = true, fromOverlay = true)
        complete!!(audio)
        waitFor(StudioPhase.PROCESSING)
        assertEquals(PillKind.PROGRESS, service!!.pillSnapshot().kind)
        idleFor(OverlayPill.STALL_MS - 1000)
        assertNotEquals(app.getString(OverlayPill.STALLED_RES), pillText())
        idleFor(2000)
        assertEquals(app.getString(OverlayPill.STALLED_RES), pillText())
        overlay().performClick();idleFor(50)
        assertEquals(app.getString(OverlayPill.CONFIRM_RES), pillText())
        overlay().performClick();idleFor(300)
        assertEquals(StudioPhase.IDLE, controller.state.value.phase);assertEquals(PillKind.HIDDEN, service!!.pillSnapshot().kind)
    }
}
