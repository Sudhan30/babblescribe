package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The This week card counts words from notes only: a recording that never became a note adds nothing (notes-list design, Part 6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeWeekCardTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun voices(): VoiceRecordingStore {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return VoiceRecordingStore(File(app.cacheDir, "week-card-voices-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }

    private fun home(entries: List<TranscriptEntry>) =
        homeState(app, app.appPrefs(), WeeklyScorecard.calculate(entries), StudioState(), "", entries, microphone = true)

    private fun audioOnlyTake(store: VoiceRecordingStore) {
        store.create("audio-only-take", 16000)
        store.append("audio-only-take", ByteArray(16000 * 2 * 30))
        assertTrue("the take exists with audio and no note", store.exists("audio-only-take"))
    }

    @Test fun `audio only recordings alone show no This week card`() {
        audioOnlyTake(voices())
        assertNull(home(emptyList()).week)
    }

    @Test fun `audio only recordings add no words or notes beside a real note`() {
        audioOnlyTake(voices())
        val note = TranscriptEntry(id = "n1", createdAt = System.currentTimeMillis() - 1000, text = "one two three four five", original = "one two three four five", languages = setOf("en"))
        val week = home(listOf(note)).week
        assertNotNull(week)
        assertEquals(5, week!!.words)
        assertEquals(1, week.notes)
    }

    @Test fun `the card reads the goal saved by Insights`() {
        app.appPrefs().edit().putInt("weekly_word_goal", 750).commit()
        val note = TranscriptEntry(id = "n2", createdAt = System.currentTimeMillis() - 1000, text = "a b", original = "a b", languages = setOf("en"))
        assertEquals(750, home(listOf(note)).week!!.goal)
    }
}
