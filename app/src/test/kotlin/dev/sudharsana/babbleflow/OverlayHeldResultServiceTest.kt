package dev.sudharsana.babbleflow

import android.os.Looper
import android.view.HapticFeedbackConstants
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
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.locks.LockSupport
import javax.crypto.KeyGenerator

/**
 * A tap on the floating mic never replaces a result only the shared state holds (unsaved words, an edited draft, a failed take's temporary recording). No
 * dialog can show over another app, so one line appears on the feedback pill and a tap on it opens the Recorder. The refusal comes before anything else in
 * the start: no take, no vibration cue, the error clock and the bubble stay as they were, and a second tap is refused the same way. A saved take, and the
 * floating mic's own delivered result, do not block.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayHeldResultServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private lateinit var repo: TranscriptRepository
    private lateinit var service: DictationOverlayService
    private var starts = 0
    private var speech: () -> StudioText = { StudioText("Meet me at noon") }
    private var complete: ((CapturedAudio) -> Unit)? = null
    private var data: () -> CapturedAudio = { CapturedAudio(TestPcm.speech1s()) }

    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { starts++; complete = onComplete }
        override fun stop() { complete?.invoke(data()) }
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).putInt(Prefs.A11Y_DISCLOSURE_VERSION, AccessibilityDisclosure.VERSION).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-held-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> speech() },
            { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }, { true })
        runtimeField.set(null, controller)
        service = Robolectric.buildService(DictationOverlayService::class.java).create().get().also {
            DictationOverlayService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(it)
        }
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
    }

    @After fun cleanup() { service.onDestroy(); controller.close(); runtimeField.set(null, null) }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun field(name: String) = DictationOverlayService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun view() = field("overlayView").get(service) as FrameLayout
    private fun feedback() = field("feedbackView").get(service) as TextView
    private fun feedbackParams() = field("feedbackLayoutParams").get(service) as WindowManager.LayoutParams
    private fun bubble() = field("layoutParams").get(service) as WindowManager.LayoutParams
    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        while (!done() && System.nanoTime() < deadline) { idleFor(50); LockSupport.parkNanos(1_000_000) }
        assertTrue("$what: ${controller.state.value.phase}", done())
    }

    /** A take on the Recorder's own surface, finished with [data]. */
    private fun recorderTake() {
        controller.start(); idleFor(50); controller.stop()
        until("the take to finish") { controller.state.value.phase == StudioPhase.READY || controller.state.value.phase == StudioPhase.ERROR }
        idleFor(100)
    }

    private fun filesOf(root: File): Map<String, List<Byte>> = root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to it.readBytes().toList() }

    /** One tap on the bubble with the error clock set to a marker, a cue sentinel on the view, and the bubble's place noted. */
    private fun tapAndAssertRefused(held: StudioState, files: () -> Map<String, List<Byte>> = { emptyMap() }) {
        assertEquals("no pill takes the tap", PillKind.HIDDEN, service.pillSnapshot().kind)
        field("errorKey").set(service, "marker:ERROR"); field("errorSince").set(service, 1234L)
        val started = starts; val x = bubble().x; val y = bubble().y; val before = files()
        repeat(2) { round ->
            view().performHapticFeedback(SENTINEL)
            view().performClick(); idleFor(300)
            assertEquals("round $round: no take started", started, starts)
            assertEquals("round $round: the held result is untouched", held, controller.state.value)
            assertEquals("round $round: no vibration cue", SENTINEL, shadowOf(view()).lastHapticFeedbackPerformed())
            assertEquals("round $round: the error clock is not cleared", "marker:ERROR", field("errorKey").get(service))
            assertEquals(1234L, field("errorSince").get(service))
            assertEquals("the bubble did not move", x to y, bubble().x to bubble().y)
            assertEquals(app.getString(R.string.vk_finish_last_take), feedback().text.toString())
            assertEquals(android.view.View.VISIBLE, feedback().visibility)
            assertEquals("the line takes a tap", 0, feedbackParams().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            assertEquals(PillKind.HIDDEN, service.pillSnapshot().kind)
        }
        assertEquals(before, files())
    }

    @Test fun `an unsaved Recorder result is not replaced by a tap on the bubble`() {
        controller.privateSession(true); recorderTake()
        val held = controller.state.value
        assertEquals(StudioPhase.READY, held.phase); assertNull(held.entryId)
        tapAndAssertRefused(held)
        assertTrue(runBlockingEntries().isEmpty())
    }

    @Test fun `an edited unsaved draft is not replaced by a tap on the bubble`() {
        recorderTake()
        assertNotNull(controller.state.value.entryId)
        controller.setDraft(controller.state.value.sessionId, "typed on the Recorder")
        tapAndAssertRefused(controller.state.value)
    }

    @Test fun `a failed take with a temporary recording and Retry is not replaced by a tap on the bubble`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(File(app.cacheDir, "held-${UUID.randomUUID()}"), AesHistoryCipher { key })
        val pcm = CapturedAudio(TestPcm.speech1s())
        store.create("held-take", 16000); store.append("held-take", pcm.pcm)
        speech = { throw SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection to your server") }
        data = { CapturedAudio(recording = store.get("held-take"), store = store, temporary = true) }
        controller.privateSession(true); recorderTake()
        val held = controller.state.value
        assertEquals(StudioPhase.ERROR, held.phase); assertTrue(held.retry)
        assertTrue(filesOf(store.root).isNotEmpty())
        tapAndAssertRefused(held) { filesOf(store.root) }
        store.root.deleteRecursively()
    }

    @Test fun `a tap on the line opens the Recorder, and every other line stays read only`() {
        controller.privateSession(true); recorderTake()
        view().performClick(); idleFor(300)
        feedback().performClick(); idleFor(100)
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Routes.STUDIO, opened.getStringExtra("screen"))
        assertEquals(MainActivity::class.java.name, opened.component?.className)
        assertNull("one tap opens it once", shadowOf(app).nextStartedActivity)
        assertNotEquals("the line is gone and lets touches through", 0, feedbackParams().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test fun `the refusal line lets touches through again once it has faded`() {
        controller.privateSession(true); recorderTake()
        view().performClick(); idleFor(300)
        assertEquals(0, feedbackParams().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        idleFor(4000)
        assertNotEquals(0, feedbackParams().flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test fun `a saved Recorder result does not block a tap on the bubble`() {
        recorderTake()
        assertNotNull(controller.state.value.entryId); assertFalse(controller.state.value.holdsUnsavedText)
        val started = starts
        view().performClick(); idleFor(300)
        assertEquals(started + 1, starts); assertEquals("overlay", controller.state.value.source); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        controller.cancel()
    }

    @Test fun `the floating mic's own delivered result does not block its next take`() {
        controller.privateSession(true)
        controller.start(copyOnReady = true, fromOverlay = true); idleFor(50); controller.stop()
        until("the take to finish") { controller.state.value.phase == StudioPhase.READY }
        idleFor(50)
        // The words are delivered (copied: no field is focused) and the result is unsaved; the pill is gone once it was read.
        idleFor(10_000)
        val own = controller.state.value
        assertEquals(StudioPhase.READY, own.phase); assertNull(own.entryId); assertEquals("overlay", own.source); assertFalse(own.copyPending)
        assertEquals(PillKind.HIDDEN, service.pillSnapshot().kind)
        val started = starts
        view().performClick(); idleFor(300)
        assertEquals(started + 1, starts); assertEquals(StudioPhase.RECORDING, controller.state.value.phase)
        controller.cancel()
    }

    private fun runBlockingEntries(): List<TranscriptEntry> = kotlinx.coroutines.runBlocking { repo.entries() }

    private companion object { const val SENTINEL = HapticFeedbackConstants.KEYBOARD_TAP }
}
