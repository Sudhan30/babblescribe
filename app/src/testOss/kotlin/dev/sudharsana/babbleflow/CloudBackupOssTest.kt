package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** The GitHub build has no Google account backup: no section, no code. Runs only under `testOssDebugUnitTest`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class CloudBackupOssTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `the oss build has no cloud backup`() {
        assertNull(cloudBackup(compose.activity))
    }
    @Test fun `the backup screen shows no Google account section`() {
        val history = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity, "cloud-oss-${java.util.UUID.randomUUID()}.db"),
            AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }))
        val controller = BackupViewModel(compose.activity, history, object : BackupKeyStore { override fun read() = "KEY"; override fun write(key: String) {} })
        compose.setContent { BackupScreen(compose.activity, controller) }
        compose.onNodeWithText("BACKUP FILE").performScrollTo().assertIsDisplayed()
        for (text in listOf("GOOGLE ACCOUNT BACKUP", "Google account backup", "Connect Google account", "Disconnect", CloudBackup.NEEDS_PLAY_SERVICES_LINE)) {
            compose.onNodeWithText(text).assertDoesNotExist()
        }
    }
    @Test fun `no Google or Play services class is on the oss test classpath`() {
        for (name in listOf("com.google.android.gms.auth.api.identity.Identity", "dev.sudharsana.babbleflow.GoogleAccountLink", "dev.sudharsana.babbleflow.DriveAppData", "dev.sudharsana.babbleflow.GoogleCloudBackup")) {
            assertThrows(name, ClassNotFoundException::class.java) { Class.forName(name) }
        }
    }
}
