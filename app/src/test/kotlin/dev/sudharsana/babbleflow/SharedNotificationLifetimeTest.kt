package dev.sudharsana.babbleflow

import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The ready notice shows a note's words, so it opens that note, is its own PendingIntent, and goes away with the note (review fixes L4, L5). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedNotificationLifetimeTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val manager get() = c.getSystemService(NotificationManager::class.java)
    private fun post(id: String) {
        manager.createNotificationChannel(android.app.NotificationChannel(ShareImportService.CHANNEL, "x", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(id, ShareImportService.READY_ID, NotificationCompat.Builder(c, ShareImportService.CHANNEL).setSmallIcon(R.drawable.ic_mic).setContentText("words of $id").build())
    }
    private fun tags() = manager.activeNotifications.filter { it.id == ShareImportService.READY_ID }.map { it.tag }.toSet()

    @Test fun `cancelReady takes one note's notice, or every ready notice but not the Tap to continue one`() {
        post("a"); post("b"); manager.notify("continue", ShareImportService.READY_ID, NotificationCompat.Builder(c, ShareImportService.CHANNEL).setSmallIcon(R.drawable.ic_mic).build())
        ShareImportService.cancelReady(c, "a")
        assertEquals(setOf("b", "continue"), tags())
        ShareImportService.cancelReady(c, null)
        assertEquals(setOf("continue"), tags())
    }

    @Test fun `the tap opens the note, with a request code of its own and an immutable explicit intent`() {
        val a = ShareImportService.openNote(c, "note-a"); val b = ShareImportService.openNote(c, "note-b")
        val ia = shadowOf(a).savedIntent; val ib = shadowOf(b).savedIntent
        assertEquals("note-a", ia.getStringExtra("note")); assertEquals("note-b", ib.getStringExtra("note"))
        assertEquals(OpenNoteActivity::class.java.name, ia.component!!.className)
        assertNotEquals(shadowOf(a).requestCode, shadowOf(b).requestCode)
        assertTrue(shadowOf(a).flags and android.app.PendingIntent.FLAG_IMMUTABLE != 0)
    }

    @Test fun `the opener is not exported, hands a well formed note id to the app and opens Notes, and a bad id opens Notes only`() {
        assertFalse(c.packageManager.getActivityInfo(android.content.ComponentName(c, OpenNoteActivity::class.java), 0).exported)
        OpenNote.take()
        org.robolectric.Robolectric.buildActivity(OpenNoteActivity::class.java, android.content.Intent().putExtra("note", "abc-123_X")).create()
        assertEquals("abc-123_X", OpenNote.take())
        val bad = org.robolectric.Robolectric.buildActivity(OpenNoteActivity::class.java, android.content.Intent().putExtra("note", "../../etc/passwd")).create()
        assertNull(OpenNote.take())
        val next = shadowOf(bad.get()).nextStartedActivity
        assertEquals(MainActivity::class.java.name, next.component!!.className); assertEquals(Routes.HISTORY, next.getStringExtra("screen"))
    }

    @Test fun `deleting a note and clearing history take the notice away`() = kotlinx.coroutines.runBlocking {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "snl-${java.util.UUID.randomUUID()}.db"), cipher), null, null)
        repo.save(TranscriptEntry(id = "x", text = "t", source = TranscriptSource.SHARED), repo.policy()); repo.save(TranscriptEntry(id = "y", text = "t", source = TranscriptSource.SHARED), repo.policy())
        post("x"); post("y")
        repo.delete("x"); assertEquals(setOf("y"), tags())
        repo.clear(); assertEquals(emptySet<String>(), tags())
    }
}
