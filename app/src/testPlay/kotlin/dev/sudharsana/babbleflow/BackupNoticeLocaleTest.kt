package dev.sudharsana.babbleflow

import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The backup notice (channel name, title, text) comes from resources in the phone's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "pt-rBR")
class BackupNoticeLocaleTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    private fun posted(code: String): Notification {
        assertTrue(BackupNotifier.post(app, code))
        return shadowOf(manager).allNotifications.single()
    }

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun `in Portuguese the title and the text are Portuguese and the product name stays`() {
        val notice = posted("QUOTA")
        assertEquals("Backup do BabbleScribe", notice.title())
        assertEquals("Seu armazenamento do Google está cheio, então o BabbleScribe não pode fazer backup.", notice.text())
        assertEquals(app.getString(R.string.l10n_fin_c_bk_notice_title), notice.title())
        assertEquals(app.getString(R.string.l10n_fin_c_bk_notice_quota), notice.text())
        assertNotEquals("BabbleScribe backup", notice.title())
        assertEquals("Backup", manager.getNotificationChannel(BackupNotifier.CHANNEL).name.toString())
    }

    @Test fun `every code gives its own Portuguese text, and the reset text is the one the screens use`() {
        val texts = listOf("AUTH", "QUOTA", "KEY_FILES", "KEY_CHANGED").map { BackupAlert.message(app, it) }
        assertEquals(4, texts.toSet().size)
        assertEquals("Seu backup do Google foi redefinido em outro telefone.", texts.last())
        assertEquals(app.getString(R.string.l10n_fin_c_bk_reset_elsewhere), texts.last())
        assertEquals("Conecte sua conta do Google de novo para continuar fazendo backup.", texts.first())
        assertEquals(app.getString(R.string.l10n_bk_result_auth), texts.first())
        for (t in texts) assertTrue(t, t.length > 20 && !t.startsWith("Your ") && !t.startsWith("Connect your") && !t.startsWith("Far too"))
    }

    @Test @Config(qualifiers = "es") fun `in Spanish the channel name is Spanish`() {
        posted("AUTH")
        assertEquals("Copia de seguridad", manager.getNotificationChannel(BackupNotifier.CHANNEL).name.toString())
    }

    @Test @Config(qualifiers = "en") fun `in English the notice reads exactly as before`() {
        val notice = posted("AUTH")
        assertEquals("BabbleScribe backup", notice.title())
        assertEquals("Connect your Google account again to keep backing up.", notice.text())
        assertEquals("Backup", manager.getNotificationChannel(BackupNotifier.CHANNEL).name.toString())
    }
}
