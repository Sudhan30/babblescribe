package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.IntentSender
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class CloudBackupSectionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class FakeCloud(initial: CloudBackupUi) : CloudBackup {
        val state = MutableStateFlow(initial)
        var connects = 0
        var disconnects = 0
        val status = MutableStateFlow(CloudBackupStatus())
        var setUps = mutableListOf<Triple<String, Boolean, Boolean>>()
        var backUps = 0
        var components = mutableListOf<Pair<Boolean, Boolean>>()
        val restoreState = MutableStateFlow(CloudRestoreUi())
        val finds = mutableListOf<String?>()
        val restores = mutableListOf<Triple<String, Boolean, Boolean>>()
        var dismissed = 0
        override val restore: StateFlow<CloudRestoreUi> get() = restoreState
        override fun findBackups(scope: CoroutineScope, password: CharArray?) { finds += password?.let { String(it) } }
        val restoreRecordings = mutableListOf<Boolean>()
        val allowMobile = mutableListOf<Boolean>()
        override fun restoreBackup(scope: CoroutineScope, id: String, notes: Boolean, settings: Boolean, recordings: Boolean, allowMobileData: Boolean, routing: Boolean) { restores += Triple(id, notes, settings); restoreRecordings += recordings; allowMobile += allowMobileData; restoreRouting += routing }
        override fun dismissRestore() { dismissed++ }
        override val backup: StateFlow<CloudBackupStatus> get() = status
        override val passwordRules: PasswordRules = object : PasswordRules {
            override fun strength(password: CharSequence, emailName: String?) = if (password.length >= 15) "OK" else "Too short"
            override fun problem(password: CharSequence, emailName: String?) = if (password.length >= 15) null else "Use at least 15 characters."
            override fun suggest() = "ABCD-EFGH-JKLM-NPQR-STUV".toCharArray()
        }
        override fun setUpBackup(scope: CoroutineScope, password: CharArray, includeVersions: Boolean, includeSettings: Boolean) {
            setUps += Triple(String(password), includeVersions, includeSettings)
        }
        val routingChoices = mutableListOf<Boolean>()
        override fun setIncludeRouting(on: Boolean) { routingChoices += on }
        val restoreRouting = mutableListOf<Boolean>()
        var metered = false
        override fun onMeteredNetwork() = metered
        val admin = mutableListOf<String>()
        override fun changePassword(scope: CoroutineScope, old: CharArray?, newPassword: CharArray) { admin += "change:${old?.let { String(it) }}:${String(newPassword)}" }
        override fun startOver(scope: CoroutineScope, newPassword: CharArray) { admin += "startOver:${String(newPassword)}" }
        override fun deleteBackups(scope: CoroutineScope) { admin += "delete" }
        override fun disconnect(scope: CoroutineScope, alsoDeleteBackups: Boolean) { admin += "disconnect:$alsoDeleteBackups" }
        val schedules = mutableListOf<Triple<String, Boolean, Boolean>>()
        override fun setSchedule(mode: String, wifiOnly: Boolean, chargingOnly: Boolean) { schedules += Triple(mode, wifiOnly, chargingOnly) }
        val componentRecordings = mutableListOf<Boolean>()
        override fun setComponents(includeVersions: Boolean, includeSettings: Boolean, includeRecordings: Boolean) { components += includeVersions to includeSettings; componentRecordings += includeRecordings }
        override fun backUpNow() { backUps++ }
        override val ui: StateFlow<CloudBackupUi> get() = state
        override fun refresh() {}
        override fun connect(scope: CoroutineScope, launchResolution: (IntentSender, Long) -> Unit) { connects++ }
        override fun resolutionResult(scope: CoroutineScope, data: Intent?, flow: Long) {}
        override fun disconnect(scope: CoroutineScope) { disconnects++ }
    }

    private fun show(cloud: CloudBackup) = compose.setContent {
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { CloudBackupSection(cloud, onConnect = { cloud.connect(kotlinx.coroutines.MainScope()) { _, _ -> } }, onDisconnect = { cloud.disconnect(kotlinx.coroutines.MainScope()) }) }
    }

    @Test fun `off offers the Connect Google account button and the plain explanation`() {
        val cloud = FakeCloud(CloudBackupUi(CloudBackupMode.OFF)); show(cloud)
        compose.onNodeWithText("GOOGLE ACCOUNT BACKUP").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Back up to your Google account. Your notes are locked on this phone with a password only you know. Google keeps them in a hidden app folder and cannot read them.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connect Google account").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, cloud.connects)
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.onNodeWithText("Sign in with Google").assertDoesNotExist()
    }
    @Test fun `connecting disables the button`() {
        show(FakeCloud(CloudBackupUi(CloudBackupMode.CONNECTING)))
        compose.onNodeWithText("Connect Google account").assertIsNotEnabled()
    }
    @Test fun `disconnecting shows progress and no buttons`() {
        show(FakeCloud(CloudBackupUi(CloudBackupMode.DISCONNECTING)))
        compose.onNodeWithText("Disconnecting…").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.onNodeWithText("Connect Google account").assertDoesNotExist()
    }
    @Test fun `a phone without Play services shows the one line and no button`() {
        val cloud = FakeCloud(CloudBackupUi(CloudBackupMode.NEEDS_PLAY_SERVICES)); show(cloud)
        compose.onNodeWithText("Needs Google Play services on this phone. Use Backup file instead.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connect Google account").assertDoesNotExist()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        assertEquals("Needs Google Play services on this phone. Use Backup file instead.", CloudBackup.NEEDS_PLAY_SERVICES_LINE)
    }
    @Test fun `connected shows the email and a confirmed Disconnect`() {
        val cloud = FakeCloud(CloudBackupUi(CloudBackupMode.ON, "me@example.com")); show(cloud)
        compose.onNodeWithText("Connected as me@example.com").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connect Google account").assertDoesNotExist()
        compose.onNodeWithText("Disconnect").performScrollTo().performClick()
        compose.onNodeWithText("Disconnect Google account?").assertIsDisplayed()
        compose.onNodeWithText("Stop backing up and disconnect me@example.com? Backups already in your Google account stay until you delete them.").assertIsDisplayed()
        assertEquals("nothing happens before the confirmation", 0, cloud.disconnects)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Disconnect Google account?").assertDoesNotExist()
        assertEquals(0, cloud.disconnects)
        compose.onNodeWithText("Disconnect").performScrollTo().performClick()
        compose.onAllNodesWithTextCompat("Disconnect").onLast().performClick()
        assertEquals(1, cloud.disconnects)
    }
    @Test fun `a message is shown under the section`() {
        show(FakeCloud(CloudBackupUi(CloudBackupMode.OFF, message = "Google account not connected.")))
        compose.onNodeWithText("Google account not connected.").performScrollTo().assertIsDisplayed()
    }

    @Test fun `the backup screen shows the section above the backup file section`() {
        val cloud = FakeCloud(CloudBackupUi(CloudBackupMode.OFF))
        val history = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity, "cloud-section-${java.util.UUID.randomUUID()}.db"),
            AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }))
        val controller = BackupViewModel(compose.activity, history, object : BackupKeyStore { override fun read() = "KEY"; override fun write(key: String) {} })
        compose.setContent { BackupScreen(compose.activity, controller, cloud) }
        compose.onNodeWithText("GOOGLE ACCOUNT BACKUP").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("BACKUP FILE").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connect Google account").performScrollTo().performClick()
        assertEquals(1, cloud.connects)
    }
    @Test fun `on a phone without Play services the real wiring shows the one line and never crashes`() {
        val history = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity, "cloud-real-${java.util.UUID.randomUUID()}.db"),
            AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }))
        val controller = BackupViewModel(compose.activity, history, object : BackupKeyStore { override fun read() = "KEY"; override fun write(key: String) {} })
        compose.setContent { BackupScreen(compose.activity, controller) }
        compose.onNodeWithText("GOOGLE ACCOUNT BACKUP").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Needs Google Play services on this phone. Use Backup file instead.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connect Google account").assertDoesNotExist()
        compose.onNodeWithText("BACKUP FILE").performScrollTo().assertIsDisplayed()
    }
    @Test fun `the consent flow number survives the screen being recreated`() {
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var holder: androidx.compose.runtime.MutableState<Long>? = null
        tester.setContent { holder = rememberConsentFlow() }
        compose.runOnIdle { assertEquals(0L, holder!!.value); holder!!.value = 1_700_000_000_000_123L }
        tester.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(1_700_000_000_000_123L, holder!!.value) }
    }

    // --- Backup controls (debug switch) ---

    private val connected = CloudBackupUi(CloudBackupMode.ON, "me@example.com")

    @Test fun `without the switch there are no backup controls`() {
        val cloud = FakeCloud(connected); show(cloud)
        compose.onNodeWithText("Connected as me@example.com").performScrollTo().assertIsDisplayed()
        for (text in listOf("What to back up", "Turn on backup", "Back up now", "Include earlier versions")) compose.onNodeWithText(text).assertDoesNotExist()
    }
    @Test fun `with the switch and no password yet the pickers and Turn on backup show`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true) }; show(cloud)
        compose.onNodeWithText("Debug build only: backing up is not in releases until restore is.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("What to back up").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Include earlier versions").performScrollTo().performClick()
        compose.onNodeWithText("Settings").performScrollTo().performClick()
        assertEquals(listOf(false to true, true to false), cloud.components)
        compose.onNodeWithText("Back up now").assertDoesNotExist()
        compose.onNodeWithText("Turn on backup").performScrollTo().assertIsDisplayed()
    }
    @Test fun `recordings are a choice of their own, off by default, with their count and size and a plain warning when on`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, recordingCount = 56, recordingBytes = 2_469_606_195L) }; show(cloud)
        compose.onNodeWithText("Recordings (56 · 2.3 GB)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Large. Uses your Google storage.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Recordings (56 · 2.3 GB)").performClick()
        assertEquals(listOf(true), cloud.componentRecordings)
        assertEquals(listOf(true to true), cloud.components)
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, includeRecordings = true, recordingCount = 56, recordingBytes = 2_469_606_195L, recordingsLeft = 3)
        compose.onNodeWithText("Large. Uses your Google storage. A first backup may take several nights on Wi-Fi.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("3 recordings still to go. They continue on Wi-Fi.").performScrollTo().assertIsDisplayed()
        // The other two toggles keep the recordings choice.
        compose.onNodeWithText("Settings").performScrollTo().performClick()
        assertEquals(listOf(true, true), cloud.componentRecordings)
    }
    @Test fun `a backup that stopped for time is not shown as a problem`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, lastResult = "CONTINUE", lastBackupAt = 1_700_000_000_000) }; show(cloud)
        compose.onNodeWithText("Part of the backup is done. The rest continues on Wi-Fi.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("The last backup did not finish.").assertDoesNotExist()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, lastResult = "TOO_LARGE")
        compose.onNodeWithText("The backup is too large. Turn off Include earlier versions or Recordings.").performScrollTo().assertIsDisplayed()
    }
    @Test fun `automatic backups are chosen after the password, off by default, and the two conditions appear only when on`() {
        val noKeys = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true) }; show(noKeys)
        compose.onNodeWithText("Back up automatically").assertDoesNotExist()
    }
    @Test fun `choosing daily or weekly sends the mode with the current conditions`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }; show(cloud)
        compose.onNodeWithText("Back up automatically").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Only on Wi-Fi").assertDoesNotExist(); compose.onNodeWithText("Only while charging").assertDoesNotExist()
        compose.onNodeWithText("Every day").performScrollTo().performClick()
        compose.onNodeWithText("Every week").performScrollTo().performClick()
        assertEquals(listOf(Triple("daily", true, true), Triple("weekly", true, true)), cloud.schedules)
    }
    @Test fun `with a schedule on, Wi-Fi only and charging only can be turned off, and the time is explained`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, schedule = "weekly") }; show(cloud)
        compose.onNodeWithText("Runs at night, about 02:00, when the phone allows it. Back up now ignores the charging choice.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Only on Wi-Fi").performScrollTo().performClick()
        compose.onNodeWithText("Only while charging").performScrollTo().performClick()
        assertEquals(listOf(Triple("weekly", false, true), Triple("weekly", true, false)), cloud.schedules)
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, schedule = "daily", wifiOnly = false, chargingOnly = false)
        compose.onNodeWithText("Only on Wi-Fi").performScrollTo().performClick()
        assertEquals(Triple("daily", true, false), cloud.schedules.last())
        compose.onNodeWithText("Off").performScrollTo().performClick()
        assertEquals(Triple("off", false, false), cloud.schedules.last())
    }
    @Test fun `the last run is shown with its time and a plain result`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, lastResult = "OK", lastRunAt = 1_700_000_000_000) }; show(cloud)
        compose.onNodeWithText("Last run", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("backed up", substring = true).assertIsDisplayed()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, lastResult = "AUTH", lastRunAt = 1_700_000_000_000)
        compose.onNodeWithText("Last run", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("backed up", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Connect your Google account again to keep backing up.").assertIsDisplayed()
    }
    @Test fun `a Settings backup that is not today's is said in plain words`() {
        assertNull(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), null)); assertNull(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "other")); assertNull(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "frozen:abc"))
        assertTrue(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "left_out")!!.startsWith("Your latest backup has no Settings"))
        val frozen = settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "frozen:1700000000000")!!
        assertTrue(frozen, frozen.startsWith("Settings in your latest backup are from ") && frozen.endsWith("Notes are up to date."))
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, settingsNote = "left_out") }; show(cloud)
        compose.onNodeWithText(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "left_out")!!).performScrollTo().assertIsDisplayed()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true)
        compose.onNodeWithText(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "left_out")!!).assertDoesNotExist()
    }
    @Test fun `snippets that fail the export rules are not said to be unreadable`() {
        val unfit = settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "left_out/unfit")!!
        assertTrue(unfit, unfit.contains("more snippets than a backup can hold, or they are too large")); assertFalse(unfit.contains("could not be read"))
        val frozen = settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "frozen:1700000000000/unfit")!!
        assertTrue(frozen, frozen.contains("too large") && frozen.endsWith("Notes are up to date.")); assertFalse(frozen.contains("could not be read"))
        assertTrue(settingsNoteText(org.robolectric.RuntimeEnvironment.getApplication(), "left_out")!!.contains("could not be read"))
    }
    @Test fun `the three account actions are absent before the keys exist`() {
        val none = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true) }; show(none)
        for (t in listOf("Change backup password", "Start over with a new password", "Delete backups from Google")) compose.onNodeWithText(t).assertDoesNotExist()
    }
    @Test fun `the three account actions appear once the keys exist, and are off while working`() {
        val keys = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }
        compose.setContent { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { CloudBackupSection(keys, {}, {}) } }
        for (t in listOf("Change backup password", "Start over with a new password", "Delete backups from Google")) compose.onNodeWithText(t).performScrollTo().assertIsEnabled()
        keys.status.value = CloudBackupStatus(available = true, setUp = true, adminBusy = true)
        for (t in listOf("Change backup password", "Start over with a new password", "Delete backups from Google")) compose.onNodeWithText(t).performScrollTo().assertIsNotEnabled()
    }
    @Test fun `delete backups asks first, names the account, and Disconnect can delete too`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }; show(cloud)
        compose.onNodeWithText("Delete backups from Google").performScrollTo().performClick()
        compose.onNodeWithText("Delete every BabbleScribe backup in me@example.com? Notes on this phone stay. Backing up turns off here, and no phone can restore these backups afterwards. Other phones that back up to this account will start backing up again on their own: turn them off, or use Start over to make them stop.").assertIsDisplayed()
        assertTrue("nothing yet", cloud.admin.isEmpty())
        compose.onNodeWithText("Delete backups").performClick()
        assertEquals(listOf("delete"), cloud.admin)
    }
    @Test fun `Disconnect with the box ticked deletes the backups as well, and without it does not`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }
        var plain = 0
        compose.setContent { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { CloudBackupSection(cloud, {}, { plain++ }) } }
        compose.onNodeWithText("Disconnect").performScrollTo().performClick()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Disconnect")).onLast().performClick()
        assertEquals(1, plain); assertTrue(cloud.admin.isEmpty())
        compose.onNodeWithText("Disconnect").performScrollTo().performClick()
        compose.onNodeWithText("Also delete my backups from Google").performClick()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Disconnect")).onLast().performClick()
        assertEquals("the plain disconnect was not used again", 1, plain); assertEquals(listOf("disconnect:true"), cloud.admin)
    }
    @Test fun `without keys the Disconnect dialog has no deletion box`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true) }; show(cloud)
        compose.onNodeWithText("Disconnect").performScrollTo().performClick()
        compose.onNodeWithText("Also delete my backups from Google").assertDoesNotExist()
    }
    @Test fun `the old password or the screen lock is needed before a password can be changed`() {
        val proof = OldProofState()
        assertFalse(proof.ready)
        proof.old = "x"; assertTrue(proof.ready)
        proof.wipe(); assertFalse(proof.ready); assertEquals("", proof.old)
        proof.screenLockOk = true; assertTrue(proof.ready)
        proof.wipe(); assertFalse(proof.screenLockOk)
    }
    @Test fun `the old password field accepts typing and is limited, outside the dialog`() {
        val proof = OldProofState()
        compose.setContent { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { OldProofFields(proof, busy = false) } }
        compose.onNodeWithText("Enter your current backup password. If you forgot it, you can use this phone's screen lock instead.").assertIsDisplayed()
        compose.onNodeWithText("Current password").performTextReplacement("old secret")
        assertEquals("old secret", proof.old)
        proof.screenLockOk = true
        compose.waitForIdle()
        compose.onNodeWithText("Screen lock confirmed.").assertIsDisplayed()
    }
    @Test fun `a paused backup says why and Back up now is off until the Start over or deletion is finished`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, paused = "start_over") }; show(cloud)
        compose.onNodeWithText("Start over did not finish. Backing up is paused until you try again.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Back up now").performScrollTo().assertIsNotEnabled()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, paused = "delete")
        compose.onNodeWithText("Deleting your backups did not finish. Backing up is paused until you delete again.").performScrollTo().assertIsDisplayed()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true)
        compose.onNodeWithText("Back up now").performScrollTo().assertIsEnabled()
    }
    @Test fun `connections and flows are a choice of their own, off by default, with a plain promise about keys`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }; show(cloud)
        compose.onNodeWithText("Connections and flows (no keys)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Saves where your speech and text go", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Connections and flows (no keys)").performClick()
        assertEquals(listOf(true), cloud.routingChoices)
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, includeRouting = true)
        compose.onNodeWithText("Saves where your speech and text go, never your API keys or pairing token. Restored connections need their key typed again, and their steps wait for your OK.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Connections and flows (no keys)").performClick()
        assertEquals(listOf(true, false), cloud.routingChoices)
    }
    @Test fun `a connection the backup leaves out is named on the screen with the way to fix it`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Connections.all(app)
        app.appPrefs().edit().putString("connections", Connection.encode(listOf(
            Connection("c-k", "My bot", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.com/sk-abcdefghijklmnop1234/v1"),
            Connection("c-f", "Fine", ConnectionKind.OPENAI_COMPATIBLE, "https://fine.example.org/v1"),
        ))).commit()
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, includeRouting = true) }; show(cloud)
        compose.onNodeWithText("Left out of the backup because its address looks like it contains a key: My bot. Put the key in the key field instead.").performScrollTo().assertIsDisplayed()
        cloud.status.value = CloudBackupStatus(available = true, setUp = true, includeRouting = false)
        compose.onNodeWithText("Left out of the backup", substring = true).assertDoesNotExist()
    }
    @Test fun `the restore list offers connections only when the backup has them and sends the choice`() {
        val cloud = FakeCloud(connected).also {
            it.status.value = CloudBackupStatus(available = true)
            it.restoreState.value = CloudRestoreUi(RestoreStage.LISTED, listOf(
                RestoreChoiceUi("M-1", "Pixel 8", 1_700_000_000_000, 12, true, hasRouting = true), RestoreChoiceUi("M-2", "Tablet", 1_690_000_000_000, null, false, hasRouting = true),
            ))
        }
        show(cloud)
        compose.onNodeWithText("· 12 notes · settings · connections and flows", substring = true).performScrollTo().assertIsDisplayed()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onFirst().performScrollTo().performClick()
        assertEquals("off until chosen", false, cloud.restoreRouting.last())
        // The tablet has only connections and flows: nothing to restore from it until they are chosen.
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().assertIsNotEnabled()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Connections and flows (no keys)")).onLast().performScrollTo().performClick()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().assertIsEnabled().performScrollTo().performClick()
        assertEquals(true, cloud.restoreRouting.last())
    }
    @Test fun `the choices cannot be changed while a backup runs`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, running = true) }; show(cloud)
        compose.onNodeWithText("Recordings").performScrollTo().assertIsNotEnabled()
    }
    @Test fun `the restore list offers recordings with their count and size, and restores them only when chosen`() {
        val cloud = FakeCloud(connected).also {
            it.status.value = CloudBackupStatus(available = true)
            it.restoreState.value = CloudRestoreUi(RestoreStage.LISTED, listOf(
                RestoreChoiceUi("M-1", "Pixel 8", 1_700_000_000_000, 12, true, recordings = 5, recordingBytes = 3_221_225_472L),
                RestoreChoiceUi("M-2", "Tablet", 1_690_000_000_000, null, false, recordings = 2, recordingBytes = 10_485_760L),
            ))
        }
        show(cloud)
        compose.onNodeWithText("· 12 notes · settings · 5 recordings (3.0 GB)", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Tablet ·", substring = true).performScrollTo().assertIsDisplayed()
        // Recordings are off in the list until chosen, like everywhere else.
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onFirst().performScrollTo().performClick()
        assertEquals(Triple("M-1", true, true), cloud.restores.last()); assertEquals(false, cloud.restoreRecordings.last())
        // The tablet has only recordings: nothing can be restored from it until they are chosen.
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().assertIsNotEnabled()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Recordings")).onLast().performScrollTo().performClick()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().assertIsEnabled().performScrollTo().performClick()
        assertEquals(Triple("M-2", false, false), cloud.restores.last()); assertEquals(true, cloud.restoreRecordings.last())
    }
    @Test fun `on mobile data restoring recordings asks first, once, and Cancel is there while it works`() {
        val cloud = FakeCloud(connected).also {
            it.metered = true
            it.status.value = CloudBackupStatus(available = true)
            it.restoreState.value = CloudRestoreUi(RestoreStage.LISTED, listOf(RestoreChoiceUi("M-1", "Pixel 8", 1_700_000_000_000, 12, true, recordings = 5, recordingBytes = 3_221_225_472L)))
        }
        show(cloud)
        // Without recordings nothing is asked.
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onFirst().performScrollTo().performClick()
        assertEquals(1, cloud.restores.size)
        compose.onAllNodes(androidx.compose.ui.test.hasText("Recordings")).onLast().performScrollTo().performClick()
        compose.onNodeWithText("This restores 3.0 GB of recordings and you are not on Wi-Fi. It uses your mobile data.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Restore on mobile data").performScrollTo().performClick()
        assertEquals("the first tap only agrees", 1, cloud.restores.size)
        compose.onNodeWithText("Restore this backup").performScrollTo().performClick()
        assertEquals(2, cloud.restores.size); assertEquals(true, cloud.restoreRecordings.last())
        assertEquals("mobile data was agreed for the second restore only", listOf(false, true), cloud.allowMobile)
        // On Wi-Fi it never asks.
        cloud.metered = false
        compose.onNodeWithText("Restore on mobile data").assertDoesNotExist()
        // Cancel while it works ends the restore.
        cloud.restoreState.value = CloudRestoreUi(RestoreStage.WORKING)
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(1, cloud.dismissed)
    }
    @Test fun `size labels round to megabytes and one decimal of gigabytes`() {
        assertEquals("0 MB", backupSize(0)); assertEquals("5 MB", backupSize(5L * 1024 * 1024 + 1000)); assertEquals("1.0 GB", backupSize(1024L * 1024 * 1024))
        assertEquals("1023 MB", backupSize(1023L * 1024 * 1024 + 5))
    }
    /** The fields without the dialog window: a text field inside a dialog never goes idle under Robolectric. */
    private fun showFields(form: PasswordFormState, cloud: FakeCloud, settingUp: Boolean = false, message: String? = null) = compose.setContent {
        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            BackupPasswordFields(form, cloud.passwordRules!!, "me", settingUp, message)
            Text(if (form.ready(cloud.passwordRules!!, "me", settingUp)) "READY" else "NOT READY")
        }
    }
    private val ack = "I understand: if I forget this password and lose this phone, my Google backup cannot be restored. BabbleScribe and Google cannot reset it."

    @Test fun `Turn on backup needs a good matching password and the acknowledgement`() {
        val form = PasswordFormState(); showFields(form, FakeCloud(connected))
        compose.onNodeWithText(ack).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("NOT READY").assertIsDisplayed()
        compose.onNodeWithText("Password").performTextReplacement("short")
        compose.onNodeWithText("Strength: Too short").performScrollTo().assertIsDisplayed(); compose.onNodeWithText("Use at least 15 characters.").assertIsDisplayed()
        compose.onNodeWithText(ack).performClick()
        compose.onNodeWithText("NOT READY").assertIsDisplayed()
        compose.onNodeWithText("Password").performTextReplacement("a long enough password")
        compose.onNodeWithText("Strength: OK").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("NOT READY").assertIsDisplayed() // not confirmed yet
        compose.onNodeWithText("Confirm password").performTextReplacement("a long enough passwore")
        compose.onNodeWithText("The passwords do not match.").performScrollTo().assertIsDisplayed(); compose.onNodeWithText("NOT READY").assertIsDisplayed()
        compose.onNodeWithText("Confirm password").performTextReplacement("a long enough password")
        compose.onNodeWithText("READY").assertIsDisplayed()
        assertEquals("a long enough password", form.password)
        compose.onNodeWithText(ack).performClick() // un-tick
        compose.onNodeWithText("NOT READY").assertIsDisplayed()
    }
    @Test fun `the acknowledgement is required`() {
        val form = PasswordFormState(); showFields(form, FakeCloud(connected))
        compose.onNodeWithText("Password").performTextReplacement("a long enough password")
        compose.onNodeWithText("Confirm password").performTextReplacement("a long enough password")
        compose.onNodeWithText("NOT READY").assertIsDisplayed()
        assertFalse(form.ready(FakeCloud(connected).passwordRules!!, "me", false))
        form.understood = true
        compose.waitForIdle()
        compose.onNodeWithText("READY").assertIsDisplayed()
    }
    @Test fun `the Off, Every day and Every week choices are radio buttons, not checkboxes`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, schedule = "daily") }; show(cloud)
        compose.onNodeWithText("Back up automatically").performScrollTo()
        val radio = androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.RadioButton)
        assertEquals(3, compose.onAllNodes(radio).fetchSemanticsNodes().size)
        assertTrue(compose.onAllNodes(radio).fetchSemanticsNodes().any { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Selected) == true })
    }
    @Test fun `a strong suggestion fills both fields and can be copied`() {
        val form = PasswordFormState(); showFields(form, FakeCloud(connected))
        compose.onNodeWithText("Copy password").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Suggest a strong password").performScrollTo().performClick()
        compose.onNodeWithText("Strength: OK").performScrollTo().assertIsDisplayed()
        assertEquals(form.password, form.confirm)
        compose.onNodeWithText("Copy password").assertIsEnabled().performClick()
        val clip = (compose.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!
        assertEquals("ABCD-EFGH-JKLM-NPQR-STUV", clip.getItemAt(0).text.toString())
        assertTrue("the clip is marked sensitive", clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals("Password copied", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        compose.onNodeWithText("The passwords do not match.").assertDoesNotExist()
    }
    @Test fun `while the keys are being made the fields are off and a message is shown`() {
        val form = PasswordFormState().also { it.password = "a long enough password"; it.confirm = it.password; it.understood = true }
        showFields(form, FakeCloud(connected), settingUp = true, message = "That password does not open the backup in this Google account.")
        compose.onNodeWithText("That password does not open the backup in this Google account.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Suggest a strong password").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("NOT READY").assertIsDisplayed() // never ready while working
    }
    @Test fun `the form wipes what was typed`() {
        val form = PasswordFormState().also { it.password = "secret"; it.confirm = "secret"; it.understood = true }
        form.wipe()
        assertEquals("", form.password); assertEquals("", form.confirm); assertFalse(form.understood)
    }
    @Test fun `the form is ready only for an accepted matching acknowledged password`() {
        val rules = FakeCloud(connected).passwordRules!!
        val form = PasswordFormState()
        assertFalse(form.ready(rules, "me", false))
        form.password = "a long enough password"; form.confirm = "a long enough password"; form.understood = true
        assertTrue(form.ready(rules, "me", false)); assertFalse(form.ready(rules, "me", true))
        form.confirm = "different"; assertFalse(form.ready(rules, "me", false))
        form.confirm = form.password; form.password = "short"; form.confirm = "short"; assertFalse(form.ready(rules, "me", false))
    }
    @Test fun `once set up Back up now and the last backup show`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true, lastBackupAt = 1_700_000_000_000, lastNotes = 12, lastResult = "OK") }; show(cloud)
        compose.onNodeWithText("Turn on backup").assertDoesNotExist()
        compose.onNodeWithText("Back up now").performScrollTo().performClick()
        assertEquals(1, cloud.backUps)
        compose.onNodeWithText("· 12 notes", substring = true).performScrollTo().assertIsDisplayed()
        cloud.status.value = cloud.status.value.copy(running = true)
        compose.onNodeWithText("Backing up…").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Disconnect").assertIsNotEnabled()
    }
    @Test fun `a failed last run is explained and no backup yet is said`() {
        val cloud = FakeCloud(connected).also { it.status.value = CloudBackupStatus(available = true, setUp = true) }; show(cloud)
        compose.onNodeWithText("No backup yet").performScrollTo().assertIsDisplayed()
        for ((code, text) in mapOf("AUTH" to "Connect your Google account again to keep backing up.", "QUOTA" to "Your Google storage is full.", "KEY_CHANGED" to "Your Google backup was reset on another phone.")) {
            cloud.status.value = CloudBackupStatus(available = true, setUp = true, lastResult = code)
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
    }
    // --- Restore ---

    private val available = CloudBackupStatus(available = true, setUp = true)
    private fun choice(id: String, device: String, at: Long, notes: Int? = 3, settings: Boolean = true) = RestoreChoiceUi(id, device, at, notes, settings)

    @Test fun `Restore from Google account asks for the backups`() {
        val cloud = FakeCloud(connected).also { it.status.value = available }; show(cloud)
        compose.onNodeWithText("Restore from Google account").performScrollTo().performClick()
        assertEquals(listOf<String?>(null), cloud.finds)
    }
    @Test fun `no restore controls without the switch`() {
        val off = FakeCloud(connected); show(off)
        compose.onNodeWithText("Restore from Google account").assertDoesNotExist()
    }
    @Test fun `a backup that is running keeps Restore off`() {
        val cloud = FakeCloud(connected).also { it.status.value = available.copy(running = true) }; show(cloud)
        compose.onNodeWithText("Restore from Google account").performScrollTo().assertIsNotEnabled()
    }
    @Test fun `while working there is progress and a message from a failed try is shown`() {
        val cloud = FakeCloud(connected).also { it.status.value = available; it.restoreState.value = CloudRestoreUi(RestoreStage.WORKING) }; show(cloud)
        compose.onNodeWithText("Working…").performScrollTo().assertIsDisplayed()
        cloud.restoreState.value = CloudRestoreUi(message = "No BabbleScribe backup in this Google account.")
        compose.onNodeWithText("No BabbleScribe backup in this Google account.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Restore from Google account").assertIsDisplayed()
    }
    @Test fun `the listing shows each backup, the warning and the choices, and restores the one tapped`() {
        val cloud = FakeCloud(connected).also {
            it.status.value = available
            it.restoreState.value = CloudRestoreUi(RestoreStage.LISTED, listOf(choice("M-1", "Pixel 8", 1_700_000_000_000, 12), choice("M-2", "Tablet", 1_690_000_000_000, null, true)), warning = true, skipped = 2)
        }
        show(cloud)
        compose.onNodeWithText("Choose a backup to restore").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Some backups are missing from your Google account.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2 backups in the account could not be opened and are not listed.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Pixel 8 ·", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("· 12 notes · settings", substring = true).performScrollTo().assertIsDisplayed()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onFirst().performScrollTo().performClick()
        assertEquals(listOf(Triple("M-1", true, true)), cloud.restores)
        // The tablet has no notes in it: only settings can be restored from it.
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().performScrollTo().performClick()
        assertEquals(Triple("M-2", false, true), cloud.restores.last())
        compose.onAllNodes(androidx.compose.ui.test.hasText("Settings")).onLast().performScrollTo().performClick() // the toggle of the restore list
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onLast().assertIsNotEnabled()
        compose.onAllNodes(androidx.compose.ui.test.hasText("Restore this backup")).onFirst().performScrollTo().performClick()
        assertEquals(Triple("M-1", true, false), cloud.restores.last())
        compose.onNodeWithText("Close").performScrollTo().performClick()
        assertEquals(1, cloud.dismissed)
    }
    @Test fun `the result is shown and Done closes the restore`() {
        val cloud = FakeCloud(connected).also { it.status.value = available; it.restoreState.value = CloudRestoreUi(RestoreStage.DONE, result = "Restored 2 notes; skipped 0 that were already here.") }; show(cloud)
        compose.onNodeWithText("Restored 2 notes; skipped 0 that were already here.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Done").performScrollTo().performClick()
        assertEquals(1, cloud.dismissed)
    }
    @Test fun `the restore password field takes the password and is ready only when it is not empty`() {
        val form = RestorePasswordState()
        compose.setContent {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                RestorePasswordFields(form, "That password does not open this backup.")
                Text(if (form.ready(false)) "READY" else "NOT READY")
            }
        }
        compose.onNodeWithText("NOT READY").assertIsDisplayed()
        compose.onNodeWithText("That password does not open this backup.").assertIsDisplayed()
        compose.onNodeWithText("Backup password").performTextReplacement("a long enough password")
        compose.onNodeWithText("READY").assertIsDisplayed()
        assertEquals("a long enough password", form.password)
        assertFalse(form.ready(true))
        form.wipe(); assertEquals("", form.password)
    }

}

private fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>.onAllNodesWithTextCompat(text: String) = onAllNodes(androidx.compose.ui.test.hasText(text))
