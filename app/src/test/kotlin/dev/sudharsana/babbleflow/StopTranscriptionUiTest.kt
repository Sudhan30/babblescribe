package dev.sudharsana.babbleflow

import android.Manifest
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** The Recorder's Stop transcription never drops words on screen, and asks before it drops the only copy of a recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StopTranscriptionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private val speech = CompletableDeferred<StudioText>()
    private val secondPolish = CompletableDeferred<DictationCleanupResult>()
    private var polishes = 0
    private var holdSpeech = true
    private lateinit var controller: StudioController
    /** Holds the next write of the history, inside the save and before its last check. */
    @Volatile private var hold = false
    private val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)

    private class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s(), temporary = true)) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        c.appPrefs().edit().putBoolean("save_history", false).commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val inner = AesHistoryCipher { key }
        val cipher = object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
                if (hold) { hold = false; reached.countDown(); check(release.await(20, TimeUnit.SECONDS)) }
                return inner.encrypt(bytes, aad)
            }
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad)
        }
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "st-${UUID.randomUUID()}.db"), cipher))
        val polish = ProviderProfile("cleanup", "Cleanup", "text", "chat", "https://cleanup.local/v1", "model", allowNoKey = true)
        c.saveConnection(polish, ""); PolishFlows.choose(c, true, polish.id, polish.model)
        val route = StudioRoute(false, "whisper-large-v3", "Fixture GPU", automaticCleanup = CleanupRouting.capture(c))
        controller = StudioController(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> if (holdSpeech) speech.await() else StudioText("um hello world") }, { route }, { true },
                DictationCleaner { doc, _, _, _, _ -> if (++polishes == 1) DictationCleanupResult(doc.preview(true), "raw_fallback", "Polishing unavailable") else secondPolish.await() })
        studio = StudioViewModel(controller, true)
    }

    private fun text(id: Int) = compose.activity.getString(id)
    private fun shown(words: String) = compose.onAllNodesWithText(words).fetchSemanticsNodes().isNotEmpty()
    private fun record() {
        compose.setContent { BabbleFlowTheme(false) { StudioScreen(compose.activity, compose.activity.appPrefs(), history, studio, true, {}, {}) } }
        compose.startRecordingOnScreen(compose.activity, studio)
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
    }
    private fun stopTranscription() {
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.PROCESSING && shown(text(R.string.l10n_st_stop_transcription)) }
        compose.onNodeWithText(text(R.string.l10n_st_stop_transcription)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test fun `stopping before there are words asks first, and keeping goes on`() {
        record(); stopTranscription()
        assertEquals(StudioPhase.PROCESSING, studio.state.value.phase)
        compose.onNodeWithTag("close-failed-keep").performClick(); compose.waitForIdle()
        assertEquals(StudioPhase.PROCESSING, studio.state.value.phase)
        compose.onNodeWithTag("close-failed-keep").assertDoesNotExist()
        stopTranscription()
        compose.onNodeWithTag("close-failed-confirm").performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.IDLE }
    }

    @Test fun `Retry of a take that is not in Notes does not say its audio stays there`() {
        record()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.PROCESSING }
        speech.completeExceptionally(SpeechFailed(FailureKind.OFFLINE, Delivery.NOT_SENT, "No connection"))
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.ERROR && shown(text(R.string.studio_retry_same)) }
        assertFalse(shown(text(R.string.studio_retry_reuses)))
    }

    @Test fun `Retry of a take that is kept says its audio stays in Notes`() {
        val failed = StudioState(StudioPhase.ERROR, retry = true)
        compose.setContent { BabbleFlowTheme(false) { RecorderControl(failed, true, {}, {}, {}, {}, {}, {}) } }
        assertTrue(shown(text(R.string.studio_retry_reuses)))
    }

    @Test fun `a take that finishes behind the question is not wiped`() {
        record(); stopTranscription()
        compose.onNodeWithTag("close-failed-confirm").assertExists()
        holdSpeech = false
        speech.complete(StudioText("um hello world"))
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        compose.waitForIdle()
        compose.onNodeWithTag("close-failed-confirm").assertDoesNotExist()
        assertEquals("um hello world", studio.state.value.text?.text)
    }

    @Test fun `a tap that lands after the take finished but before the screen redraws wipes nothing`() {
        record(); stopTranscription()
        val tap = compose.onNodeWithTag("close-failed-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        // No frame is drawn from here, so the question is still the one on screen when it is answered.
        compose.mainClock.autoAdvance = false
        holdSpeech = false
        speech.complete(StudioText("um hello world"))
        val end = System.nanoTime() + 20_000_000_000L
        while (studio.state.value.phase != StudioPhase.READY && System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertEquals(StudioPhase.READY, studio.state.value.phase)
        compose.runOnUiThread { tap() }
        assertEquals(StudioPhase.READY, studio.state.value.phase)
        assertEquals("um hello world", studio.state.value.text?.text)
        compose.mainClock.autoAdvance = true
    }

    @Test fun `stopping Retry polishing returns to the result that was there`() {
        holdSpeech = false
        record()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.cleanupRetry }
        val before = studio.state.value
        assertNull(before.entryId)
        compose.waitUntilIdling { shown(text(R.string.l10n_st_retry_polishing)) }
        compose.onNodeWithText(text(R.string.l10n_st_retry_polishing)).performScrollTo().performClick()
        stopTranscription()
        compose.onNodeWithTag("close-failed-confirm").assertDoesNotExist()
        val after = studio.state.value
        assertEquals(StudioPhase.READY, after.phase)
        assertEquals(before.text, after.text); assertEquals(before.message, after.message)
        assertTrue(after.cleanupRetry); assertEquals(before.sessionId, after.sessionId)
        secondPolish.complete(DictationCleanupResult("Too late.", "cleaned"))
        compose.waitForIdle()
        assertEquals("um hello world", studio.state.value.text?.text)
    }

    @Test fun `stopping Retry polishing while its note is being written leaves the note and the screen as they were`() {
        compose.activity.appPrefs().edit().putBoolean("save_history", true).commit()
        holdSpeech = false
        record()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.cleanupRetry }
        val id = studio.state.value.entryId!!
        secondPolish.complete(DictationCleanupResult("Hello world.", "cleaned"))
        compose.waitUntilIdling { shown(text(R.string.l10n_st_retry_polishing)) }
        hold = true
        compose.onNodeWithText(text(R.string.l10n_st_retry_polishing)).performScrollTo().performClick()
        compose.waitUntilIdling { reached.count == 0L }
        val run = controller.processingJobForTest()!!
        stopTranscription()
        release.countDown()
        compose.waitUntilIdling { run.isCompleted }
        compose.waitForIdle()
        assertEquals(StudioPhase.READY, studio.state.value.phase)
        assertEquals("um hello world", studio.state.value.text?.text)
        assertEquals("um hello world", runBlocking { history.entry(id)!!.text })
    }
}
