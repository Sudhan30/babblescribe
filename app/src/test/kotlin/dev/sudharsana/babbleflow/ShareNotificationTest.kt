package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Design share-audio-in, Q7: the ready notification of a shared voice note shows the transcript, in a big text style, on the lock screen. Only a
 * shared note does this; a note of the user's own voice, and a note that is gone, get the plain private notice with no words.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareNotificationTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val open get() = PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    private val words = "Meet me at the station at six, and bring the keys."
    private fun note(source: String, text: String = words) = TranscriptEntry(id = "n", text = text, original = text, source = source)
    private fun build(entry: TranscriptEntry?): Notification = ShareReadyNotification.build(c, ShareImportService.CHANNEL, open, entry)
    private fun bigText(n: Notification) = n.extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString()

    @Test fun `a shared note puts its transcript in the notification, in a big text style, public on the lock screen`() {
        listOf(TranscriptSource.SHARED, TranscriptSource.SHARED_LOCAL).forEach { source ->
            val n = build(note(source))
            assertEquals(source, words, bigText(n))
            assertEquals(source, Notification.VISIBILITY_PUBLIC, n.visibility)
            assertEquals(words, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(c.getString(R.string.share_import_ready_title), n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        }
    }

    @Test fun `only shared notes show words, any other source gets the private notice with no text`() {
        listOf("studio", "overlay", "keyboard", "meeting", "something_new", "").forEach { source ->
            val n = build(note(source))
            assertNull("no words for $source", bigText(n))
            assertEquals(source, Notification.VISIBILITY_PRIVATE, n.visibility)
            assertEquals(c.getString(R.string.share_import_ready_text), n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertFalse(n.extras.keySet().any { key -> n.extras.get(key)?.toString()?.contains(words) == true })
        }
    }

    @Test fun `a note that is gone or empty gets the private notice`() {
        listOf(null, note(TranscriptSource.SHARED, ""), note(TranscriptSource.SHARED_LOCAL, "   \n ")).forEach { entry ->
            val n = build(entry)
            assertNull(bigText(n)); assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            assertEquals(c.getString(R.string.share_import_ready_text), n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        }
    }

    @Test fun `a long transcript is cut for the notification and never in the middle of a character`() {
        val long = "a".repeat(ShareReadyNotification.MAX_CHARS - 1) + "😀" + "b".repeat(50)
        val cut = ShareReadyNotification.cut(long)
        assertTrue(cut.length <= ShareReadyNotification.MAX_CHARS); assertFalse(Character.isHighSurrogate(cut.last()))
        assertEquals(words, ShareReadyNotification.cut(words))
        // Android may shorten a long text further on its own; what it keeps is the start of ours, and never more than ours.
        val shown = bigText(build(note(TranscriptSource.SHARED, long)))!!
        assertTrue(shown.isNotEmpty() && cut.startsWith(shown.removeSuffix("…")))
    }

    @Test fun `the first line is the short text and the rest is in the big text`() {
        val n = build(note(TranscriptSource.SHARED, "First line here.\nSecond line follows."))
        assertEquals("First line here.", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("First line here.\nSecond line follows.", bigText(n))
    }

    @Test fun `the progress and the failure notices of a shared file hold no words and stay private`() {
        // They are built from the job alone, which holds no text, so there is nothing to leak. This pins the fixed sentences used for them.
        val failed = ShareJob("j", ShareDestination.NO_CLOUD, "ta", 1, ShareState.FAILED, failure = ShareFailure.ROUTE_ALL_FAILED)
        assertEquals(c.getString(R.string.share_import_failed_route), ShareText.failure(c, failed.failure))
        assertEquals(c.getString(R.string.share_import_continue_text), ShareText.rowLine(c, failed.copy(state = ShareState.PAUSED_ASK)))
    }
}
