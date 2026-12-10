package dev.sudharsana.babbleflow

import android.view.View
import android.view.ViewGroup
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
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The words the floating mic shows, in the real service with a real controller: in the phone's language, said once, and one sentence on the
 * error panel. The Spanish run reads the values-es resources through the service's own context, so a literal left in Kotlin would show as English.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayWordsServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val runtimeField get() = RecordingRuntime::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private lateinit var controller: StudioController
    private var service: DictationOverlayService? = null
    private var complete: ((CapturedAudio) -> Unit)? = null
    private val audio = CapturedAudio(TestPcm.speech1s())
    private var spoken: suspend () -> StudioText = { throw SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection to your server") }
    private var route: () -> StudioRoute = { StudioRoute(false, "whisper-large-v3", "Fixture", ServerConfig("https://speech.example", allowNoKey = true)) }

    private val mic = object : StudioAudioSource {
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.5f, 1000) }
        override fun stop() {}
        override fun cancel() {}
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("use_local", false).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "overlay-words-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        controller = StudioController(app, repo, { mic }, StudioSpeechProcessor { _, _ -> spoken() }, { route() }, { true })
        runtimeField.set(null, controller)
        ShadowToast.reset()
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

    private fun take() {
        controller.start(copyOnReady = true, fromOverlay = true)
        complete!!(audio)
    }

    private fun overlay() = DictationOverlayService::class.java.getDeclaredField("overlayView").apply { isAccessible = true }.get(service) as FrameLayout
    private fun panel() = DictationOverlayService::class.java.getDeclaredField("errorPanel").apply { isAccessible = true }.get(service) as View?
    private fun pillText() = (DictationOverlayService::class.java.getDeclaredField("pillText").apply { isAccessible = true }.get(service) as TextView).text.toString()

    private fun labels(view: View?): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** A tap on the floating mic with a focused field, as the person does it. The take ends in ERROR at once when [route] throws. */
    private fun tapToStart() {
        val target = android.view.accessibility.AccessibilityNodeInfo.obtain().apply { isFocused = true; isEditable = true }
        DictationOverlayService::class.java.getDeclaredField("focusProvider").apply { isAccessible = true }.set(service, { target })
        DictationOverlayService::class.java.getDeclaredMethod("startRecording").apply { isAccessible = true }.invoke(service)
        idleFor(100)
    }

    // ---- no second signal ----------------------------------------------------------------------------------------------------------

    @Test fun `a take that fails to start shows its error on the pill once and never as a toast as well`() {
        route = { throw ModelUnavailable(Problems.MODEL_MISSING) }
        tapToStart()
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        assertEquals(0, ShadowToast.shownToastCount())
        val pill = service!!.pillSnapshot()
        assertEquals(PillKind.ERROR, pill.kind)
        assertTrue(pill.recoverable)
        assertEquals(pill.text, pillText())
    }

    @Test fun `the same failed start twice in a row shows the error on the pill both times`() {
        route = { throw ModelUnavailable(Problems.MODEL_MISSING) }
        tapToStart()
        assertEquals(PillKind.ERROR, service!!.pillSnapshot().kind)
        // Dismiss from the panel, as the person does, then tap the mic again with the same problem.
        overlay().performClick()
        labels(panel()).first { it.isClickable && it.text.toString() == app.getString(R.string.overlay_undo_dismiss) }.performClick()
        idleFor(100)
        assertEquals(PillKind.HIDDEN, service!!.pillSnapshot().kind)
        tapToStart()
        assertEquals(StudioPhase.ERROR, controller.state.value.phase)
        val pill = service!!.pillSnapshot()
        assertEquals("the second identical failure reaches the pill", PillKind.ERROR, pill.kind)
        assertTrue(pill.recoverable)
        assertEquals(pill.text, pillText())
        assertEquals(0, ShadowToast.shownToastCount())
    }

    /** A finished take of the floating mic with a result the controller would not make on its own (it sets the polishing outcome itself). */
    @Suppress("UNCHECKED_CAST")
    private fun finish(text: StudioText) {
        val flow = StudioController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<StudioState>
        flow.value = StudioState(phase = StudioPhase.READY, source = "overlay", sessionId = "take-${UUID.randomUUID()}", text = text)
        idleFor(100)
    }

    @Test fun `polishing that did not run shows one notice on the pill and no toast`() {
        finish(StudioText("hello there", warning = PolishNotices.BUSY, cleanupOutcome = "raw_fallback"))
        assertEquals("no toast beside the pill", 0, ShadowToast.shownToastCount())
        val pill = service!!.pillSnapshot()
        assertEquals(PillKind.NOTICE, pill.kind)
        // The stored key reads in the phone's language, and it is the only notice: nothing follows it.
        assertEquals(userText(app, PolishNotices.BUSY), pill.text)
        assertNull(pill.then)
        assertEquals(pill.text, pillText())
    }

    @Test fun `a raw fallback that left no warning still tells the person polishing did not run`() {
        finish(StudioText("hello there", warning = null, cleanupOutcome = "raw_fallback"))
        assertEquals(0, ShadowToast.shownToastCount())
        val pill = service!!.pillSnapshot()
        assertEquals(PillKind.NOTICE, pill.kind)
        assertEquals(app.getString(R.string.note_polish_unavailable), pill.text)
        assertNull(pill.then)
    }

    @Test fun `words that could not be typed say they are copied and where to paste`() {
        spoken = { StudioText("hello there") }
        take()
        waitFor(StudioPhase.READY)
        val pill = service!!.pillSnapshot()
        assertEquals(PillKind.NOTICE, pill.kind)
        assertEquals(app.getString(R.string.overlay_pill_copied_paste), pill.text)
        assertEquals(app.getString(R.string.overlay_pill_copied_paste), pillText())
        assertEquals(OverlayPill.NOTICE_MS, pill.holdMs)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    // ---- the panel: one sentence ---------------------------------------------------------------------------------------------------

    private fun failAndOpenPanel() {
        spoken = { throw SpeechFailed(FailureKind.KEY_REJECTED, Delivery.NOT_SENT, "The server rejected the pairing token") }
        take()
        waitFor(StudioPhase.ERROR)
        overlay().performClick()
        assertNotNull("tap opens the panel", panel())
    }

    @Test fun `the error panel says one sentence, then the one line about the audio, and nothing else but its actions`() {
        failAndOpenPanel()
        val shown = labels(panel())
        val lines = shown.filter { !it.isClickable }.map { it.text.toString() }
        assertEquals(overlayText(R.string.overlay_err_key_rejected), lines.first())
        assertTrue("one sentence, at most one more line: $lines", lines.size <= 2)
        // The controller's own message and the old reason line are gone.
        assertFalse(lines.joinToString(), lines.any { it.contains(controller.state.value.message) })
        assertFalse(lines.joinToString(), lines.any { it.contains("charged twice") })
        // Every action label is a resource of the phone's language.
        val actions = shown.filter { it.isClickable }.map { it.text.toString() }
        assertTrue(actions.toString(), app.getString(R.string.overlay_undo_dismiss) in actions)
    }

    private fun overlayText(id: Int) = app.getString(id)

    @Test fun `a passing failure in a field that changed says the field changed, as the one sentence`() {
        // No live field here: the panel says what decides the next step, once, and offers no Retry.
        take()
        waitFor(StudioPhase.ERROR)
        overlay().performClick()
        val lines = labels(panel()).filter { !it.isClickable }.map { it.text.toString() }
        assertEquals(overlayText(R.string.overlay_err_stale_field), lines.first())
        assertTrue(lines.toString(), lines.size <= 2)
        assertTrue(labels(panel()).none { it.isClickable && it.text.toString() == app.getString(R.string.overlay_error_retry) })
    }

    // ---- the phone's language ------------------------------------------------------------------------------------------------------

    @Test @Config(qualifiers = "es") fun `under Spanish the error panel reads in Spanish`() {
        failAndOpenPanel()
        val spanish = labels(panel()).map { it.text.toString() }
        assertTrue(spanish.toString(), "El servicio de voz rechazó tu clave." in spanish)
        // The labels of the actions: Dismiss is the Undo panel's own resource, Settings is the panel's.
        assertTrue(spanish.toString(), "Descartar" in spanish && "Ajustes" in spanish)
        assertFalse(spanish.toString(), spanish.any { it == "Dismiss" || it == "Settings" || it == "Retry" || it == "Copy text" })
        assertEquals("Error de dictado", panel()!!.accessibilityPaneTitle.toString())
    }

    @Test @Config(qualifiers = "es") fun `under Spanish a polishing notice reads in Spanish and not as the stored English key`() {
        finish(StudioText("hello there", warning = PolishNotices.BUSY, cleanupOutcome = "raw_fallback"))
        val notice = service!!.pillSnapshot().text
        assertNotEquals(PolishNotices.BUSY, notice)
        assertEquals(app.getString(R.string.tdy_polish_no_answer), notice)
        assertFalse(notice, notice.contains("Server busy"))
    }

    @Test @Config(qualifiers = "es") fun `under Spanish the progress pill, the stall hint and the confirm prompt read in Spanish`() {
        spoken = { kotlinx.coroutines.awaitCancellation() }
        take()
        waitFor(StudioPhase.PROCESSING)
        assertEquals("Transcribiendo…", pillText())
        idleFor(OverlayPill.STALL_MS + 100)
        assertEquals("Sigue en curso… toca para cancelar", pillText())
        overlay().performClick(); idleFor(50)
        assertEquals("Toca de nuevo para cancelar", pillText())
    }

    @Test @Config(qualifiers = "es") fun `under Spanish the words that could not be typed say to paste, in Spanish`() {
        spoken = { StudioText("hello there") }
        take()
        waitFor(StudioPhase.READY)
        assertEquals("Copiado · pega donde quieras", service!!.pillSnapshot().text)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test @Config(qualifiers = "es") fun `under Spanish a failed start shows the Spanish sentence and no toast`() {
        route = { throw ModelUnavailable(Problems.MODEL_MISSING) }
        tapToStart()
        assertEquals(0, ShadowToast.shownToastCount())
        overlay().performClick()
        val shown = labels(panel()).map { it.text.toString() }
        assertTrue(shown.toString(), "Falta el modelo de voz de este teléfono. Descárgalo de nuevo en Modelos." in shown)
        assertTrue(shown.toString(), "Modelos" in shown)
    }

    // ---- the stall hint -------------------------------------------------------------------------------------------------------------

    @Test fun `the stall hint appears after one minute on one step and not before`() {
        spoken = { kotlinx.coroutines.awaitCancellation() }
        take()
        waitFor(StudioPhase.PROCESSING)
        idleFor(59_000)
        assertNotEquals(app.getString(R.string.vk_stalled), pillText())
        idleFor(2_000)
        assertEquals(app.getString(R.string.vk_stalled), pillText())
    }
}
