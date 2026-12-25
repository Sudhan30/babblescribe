package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** The Notes screen's own wiring lists a saved recording that the Recorder still holds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeldTakeInNotesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @After fun restore() { LiveWork.clearForTest(); VoiceRecordingStore.resetForTest() }

    @Test fun `a held take is listed and a running one is not`() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        LiveWork.clearForTest()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "held-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val store = VoiceRecordingStore.createForTest(java.io.File(c.cacheDir, "held-${UUID.randomUUID()}"), AesHistoryCipher { key })
        fun recording() = UUID.randomUUID().toString().also { id -> store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.modify(id) { it.copy(status = "saved") } }
        val held = recording(); val running = recording()
        LiveWork.register(held, LiveKind.TAKE)
        LiveWork.register(running, LiveKind.TAKE); LiveWork.register(running, LiveKind.TAKE_RUNNING)
        val studio = StudioViewModel(c, history, permission = { false })
        var listed: List<String>? = null
        compose.setContent {
            val rows by rememberNotesIndex(c, history, studio).rows.collectAsState()
            listed = rows?.mapNotNull { it.recordingId }
        }
        compose.waitUntilIdling { listed != null }
        assertEquals(listOf(held), listed)
    }
}
