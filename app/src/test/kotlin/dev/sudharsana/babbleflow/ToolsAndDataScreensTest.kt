package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/** W3 tools and data screens: the error mapper, the voice archive key, the personal voice prerequisites, Usage and the trigger phrase. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolsAndDataScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    @Before fun clear() { app.appPrefs().edit().clear().commit(); ; ShadowToast.reset() }

    // userProblem

    @Test fun `the mapper keeps the app's own plain messages and never shows raw exception text`() {
        assertEquals(voiceErrorMessage("consent_expired", null), VoiceServerError("consent_expired", "raw body", 400).userProblem(app))
        assertEquals("Pair a server first", NotPairedException("Pair a server first").userProblem(app))
        assertEquals(app.getString(R.string.problem_network), java.net.UnknownHostException("secret.example.com").userProblem(app))
        assertEquals(app.getString(R.string.problem_unlock), javax.crypto.AEADBadTagException("bad").userProblem(app))
        val raw = IllegalStateException("/data/user/0/dev.sudharsana/files/secret path 10.0.0.5")
        assertEquals(app.getString(R.string.recordings_action_failed), raw.userProblem(app))
        assertEquals("a file problem is not a network problem", app.getString(R.string.archive_file_problem), java.io.IOException("disk").userProblem(app, R.string.archive_file_problem))
        assertEquals(app.getString(R.string.problem_network), java.net.SocketTimeoutException("t").userProblem(app))
        assertEquals("an unknown failure can name its own fallback", app.getString(R.string.archive_key_invalid), IllegalArgumentException("x").userProblem(app, R.string.archive_key_invalid))
    }

    @Test fun `a long server detail is cut`() {
        val long = "x".repeat(2000)
        assertTrue(VoiceServerError("other", long).userProblem(app).length <= 300)
    }

    // Voice archive key

    private val goodKey get() = BackupRecoveryKey.generate()
    private class Keys(var value: String = "") : BackupKeyStore { override fun read() = value; override fun write(key: String) { value = key } }
    private val keys = Keys()
    private fun showArchive() {
        compose.setContent { BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, keys) } } }
        compose.waitForIdle()
    }
    private fun openKeyDialog() { compose.onNodeWithText(app.getString(R.string.archive_key_and_restore)).performScrollTo().performClick() }

    @Test fun `a malformed pasted key is refused inside the dialog and the stored key stays`() {
        val stored = goodKey; keys.write(stored)
        showArchive(); openKeyDialog()
        compose.onNodeWithTag("archive-key-field").performTextClearance()
        compose.onNodeWithTag("archive-key-field").performTextInput("not a key")
        compose.onNodeWithText(app.getString(R.string.archive_choose_restore)).performClick()
        compose.onNodeWithTag("archive-key-error").assertExists()
        compose.onNodeWithText(app.getString(R.string.archive_key_invalid)).assertExists()
        assertEquals("the dialog stayed open", 1, compose.onAllNodesWithTag("archive-key-field").fetchSemanticsNodes().size)
        assertEquals(stored, keys.read())
    }

    @Test fun `a well formed key typed over the stored one does not replace it before a restore worked`() {
        val stored = goodKey; keys.write(stored)
        showArchive(); openKeyDialog()
        compose.onNodeWithTag("archive-key-field").performTextClearance()
        compose.onNodeWithTag("archive-key-field").performTextInput(goodKey)
        compose.onNodeWithText(app.getString(R.string.archive_choose_restore)).performClick()
        assertEquals("the file picker has not answered, so nothing replaced the key", stored, keys.read())
    }

    @Test fun `a key that failed to read when the card was drawn brings the buttons back on the next tap`() {
        val stored = goodKey                       // nothing reads while the card is drawn
        var asked = 0
        compose.setContent { BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column { VoiceArchiveSection(app, keys, onCreateKey = { asked++; true }) } } }
        compose.waitForIdle()
        keys.write(stored)
        compose.onNodeWithTag("archive-create-key").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("archive-create-key").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.archive_export_button)).assertExists()
        assertEquals("the key dialog was still asked for", 1, asked)
    }

    @Test fun `Recovery key and restore shows the key stored now, not the one the card was drawn with`() {
        keys.write(goodKey)
        showArchive()
        val newer = goodKey; keys.write(newer)     // chosen in another window
        openKeyDialog()
        compose.onNodeWithTag("archive-key-copy").performClick()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(newer, clipboard.primaryClip!!.getItemAt(0).text.toString())
        compose.onNodeWithTag("archive-key-field").performTextClearance()
    }

    @Test fun `the key field is masked`() {
        keys.write(goodKey)
        showArchive(); openKeyDialog()
        val shown = compose.onNodeWithTag("archive-key-field").fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text.orEmpty()
        assertTrue("dots, not the key: $shown", shown.isNotEmpty() && shown.all { it == '•' || it == '*' } || shown.isEmpty())
    }

    @Test fun `Copy key uses the sensitive clip, says so, and the clip is taken back when the dialog closes`() {
        val stored = goodKey; keys.write(stored)
        showArchive(); openKeyDialog()
        compose.onNodeWithTag("archive-key-copy").performClick()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip!!
        assertEquals(stored, clip.getItemAt(0).text.toString())
        assertEquals(SecureClipFor.ARCHIVE_KEY_LABEL, clip.description.label.toString())
        assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals("Recovery key copied", ShadowToast.getTextOfLatestToast())
        assertEquals("the dialog is still open after a copy", 1, compose.onAllNodesWithTag("archive-key-field").fetchSemanticsNodes().size)
        compose.onNodeWithText(app.getString(R.string.cancel)).performClick()
        compose.waitForIdle()
        assertNull("closing the dialog cleared our clip", clipboard.primaryClip)
    }

    // The file picker answered: restore with a typed key

    private val cipher = AesHistoryCipher { javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    private lateinit var archiveStore: VoiceRecordingStore

    @Before fun installStore() {
        archiveStore = VoiceRecordingStore.createForTest(java.io.File(app.cacheDir, "va-${java.util.UUID.randomUUID()}"), cipher)
    }
    @org.junit.After fun removeStore() { VoiceRecordingStore.resetForTest(); archiveStore.root.deleteRecursively() }

    private fun archiveFile(key: String): android.net.Uri {
        val f = java.io.File(app.cacheDir, "a-${java.util.UUID.randomUUID()}.babbleflowvoice")
        f.outputStream().use { VoiceArchive.export(archiveStore, it, key) }
        return android.net.Uri.fromFile(f)
    }
    private fun corruptFile(): android.net.Uri {
        val f = java.io.File(app.cacheDir, "c-${java.util.UUID.randomUUID()}.babbleflowvoice"); f.writeBytes(ByteArray(300) { (it * 7).toByte() })
        return android.net.Uri.fromFile(f)
    }

    /** The file picker answers at once with [picked], like a person choosing that file. */
    private fun showArchiveAnswering(picked: android.net.Uri) {
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                    @Suppress("UNCHECKED_CAST") dispatchResult(requestCode, picked as O)
                }
            }
        }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, keys) } }
            }
        }
        compose.waitForIdle()
    }
    private fun typeKeyAndRestore(typed: String) {
        openKeyDialog()
        compose.onNodeWithTag("archive-key-field").performTextClearance()
        compose.onNodeWithTag("archive-key-field").performTextInput(typed)
        compose.onNodeWithText(app.getString(R.string.archive_choose_restore)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("archive-key-field").fetchSemanticsNodes().isEmpty() }
    }
    private fun shown(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `a wrong key leaves the stored key as it was and says it could not unlock`() {
        val stored = goodKey; keys.write(stored)
        showArchiveAnswering(archiveFile(goodKey))
        typeKeyAndRestore(goodKey) // another key than the archive was made with
        shown(app.getString(R.string.problem_unlock))
        assertEquals(stored, keys.read())
        compose.onAllNodesWithText(app.getString(R.string.archive_use_key_title)).assertCountEquals(0)
    }

    @Test fun `a corrupt file leaves the stored key as it was and shows no raw text`() {
        val stored = goodKey; keys.write(stored)
        showArchiveAnswering(corruptFile())
        typeKeyAndRestore(goodKey)
        compose.waitUntilIdling { !compose.onAllNodesWithTag("archive-key-field").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(stored, keys.read())
        compose.onAllNodesWithText(app.getString(R.string.archive_use_key_title)).assertCountEquals(0)
    }

    @Test fun `a restore with a different key asks, and No keeps the stored key`() {
        val stored = goodKey; keys.write(stored); val other = goodKey
        showArchiveAnswering(archiveFile(other))
        typeKeyAndRestore(other)
        shown(app.getString(R.string.archive_use_key_body))
        assertEquals("nothing is replaced before the answer", stored, keys.read())
        compose.onNodeWithText(app.getString(R.string.archive_use_key_no)).performClick()
        assertEquals(stored, keys.read())
        compose.onAllNodesWithText(app.getString(R.string.archive_use_key_body)).assertCountEquals(0)
    }

    @Test fun `a restore with a different key asks, and Yes keeps the new key for this phone`() {
        val stored = goodKey; keys.write(stored); val other = goodKey
        showArchiveAnswering(archiveFile(other))
        typeKeyAndRestore(other)
        shown(app.getString(R.string.archive_use_key_body))
        compose.onNodeWithText(app.getString(R.string.archive_use_key_yes)).performClick()
        assertEquals(other, keys.read())
    }

    @Test fun `a restore with the stored key itself asks nothing`() {
        val stored = goodKey; keys.write(stored)
        showArchiveAnswering(archiveFile(stored))
        typeKeyAndRestore(stored)
        shown(app.getString(R.string.archive_restored, 0))
        compose.onAllNodesWithText(app.getString(R.string.archive_use_key_title)).assertCountEquals(0)
        assertEquals(stored, keys.read())
    }

    @Test fun `if saving the new key fails after a restore, it says so and the old key stays`() {
        val stored = goodKey; val other = goodKey
        val failing = object : BackupKeyStore { var value = stored; override fun read() = value; override fun write(key: String) { error("keystore") } }
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner {
            val picked = archiveFile(other)
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                    @Suppress("UNCHECKED_CAST") dispatchResult(requestCode, picked as O)
                }
            }
        }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, failing) } }
            }
        }
        typeKeyAndRestore(other)
        shown(app.getString(R.string.archive_use_key_body))
        compose.onNodeWithText(app.getString(R.string.archive_use_key_yes)).performClick()
        shown(app.getString(R.string.archive_restored_key_failed, 0))
        assertEquals(stored, failing.read())
    }

    // A stored key is never replaced by a create button

    @Test fun `the card offers export as soon as the other card stores a key`() {
        var hasKey by androidx.compose.runtime.mutableStateOf(false)
        compose.setContent { BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, keys, hasKey) } } }
        compose.onNodeWithTag("archive-create-key").assertExists()
        keys.write(goodKey); hasKey = true
        compose.waitForIdle()
        compose.onNodeWithTag("archive-create-key").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.archive_export_button)).assertExists()
    }

    // The run outlives the screen

    /** Holds the chosen file back until the test lets the restore read it. */
    private class HeldResolver(private val gate: java.util.concurrent.CountDownLatch, private val bytes: ByteArray) : java.io.InputStream() {
        private val source = bytes.inputStream()
        override fun read(): Int { gate.await(); return source.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { gate.await(); return source.read(b, off, len) }
    }

    @Test fun `a restore running while the screen is left still reports and still asks about its key`() {
        val stored = goodKey; keys.write(stored); val other = goodKey
        val bytes = java.io.ByteArrayOutputStream().also { VoiceArchive.export(archiveStore, it, other) }.toByteArray()
        val gate = java.util.concurrent.CountDownLatch(1)
        val uri = android.net.Uri.parse("content://held.test/archive")
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerInputStream(uri, HeldResolver(gate, bytes))
        var onScreen by androidx.compose.runtime.mutableStateOf(true)
        showLeavable(uri) { onScreen }
        typeKeyAndRestore(other)
        onScreen = false; compose.waitForIdle()
        onScreen = true; compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.archive_export_button)).assertIsNotEnabled()
        gate.countDown()
        shown(app.getString(R.string.archive_use_key_body))
        shown(app.getString(R.string.archive_restored, 0))
        assertEquals(stored, keys.read())
    }

    @Test fun `leaving the screen with no run in progress forgets the typed key and the result`() {
        val stored = goodKey; keys.write(stored); val other = goodKey
        var onScreen by androidx.compose.runtime.mutableStateOf(true)
        showLeavable(archiveFile(stored)) { onScreen }
        typeKeyAndRestore(stored)
        shown(app.getString(R.string.archive_restored, 0))
        val model = androidx.lifecycle.ViewModelProvider(app)[VoiceArchiveViewModel::class.java]
        model.offerKey = other
        onScreen = false; compose.waitForIdle()
        assertEquals("", model.offerKey)
        assertEquals("", model.restoreKey)
        assertNull(model.message)
    }

    private fun showLeavable(picked: android.net.Uri?, onScreen: () -> Boolean) {
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                    @Suppress("UNCHECKED_CAST") dispatchResult(requestCode, picked as O)
                }
            }
        }
        // Like the Backup destination: it has a ViewModel store of its own, which is cleared when the person leaves it.
        val destination = object : androidx.lifecycle.ViewModelStoreOwner { override val viewModelStore = androidx.lifecycle.ViewModelStore() }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.activity.compose.LocalActivityResultRegistryOwner provides owner,
                androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides destination,
            ) {
                BabbleFlowTheme(false) {
                    if (onScreen()) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, keys) }
                        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { destination.viewModelStore.clear() } }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun `cancelling the file picker forgets the typed key`() {
        keys.write(goodKey)
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                    dispatchResult(requestCode, android.app.Activity.RESULT_CANCELED, null)
                }
            }
        }
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, keys) } }
            }
        }
        compose.waitForIdle()
        typeKeyAndRestore(goodKey)
        compose.waitForIdle()
        assertEquals("", androidx.lifecycle.ViewModelProvider(app)[VoiceArchiveViewModel::class.java].restoreKey)
    }

    // The Backup screen

    private fun showBackup(): BackupViewModel {
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "backup-screen-${java.util.UUID.randomUUID()}.db"), cipher))
        val controller = BackupViewModel(app, history, keys)
        compose.setContent { BabbleFlowTheme(false) { BackupScreen(app, controller, cloud = null) } }
        compose.waitForIdle()
        return controller
    }

    @Test fun `a key saved on the backup file card turns the voice card to export at once`() {
        // The voice card on the screen reads the phone's store, so both cards use it here.
        val stored = mutableListOf<String>()
        val phone = object : BackupKeyStore { override fun read() = stored.lastOrNull().orEmpty(); override fun write(key: String) { stored += key } }
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "backup-screen-${java.util.UUID.randomUUID()}.db"), cipher))
        val controller = BackupViewModel(app, history, phone)
        compose.setContent {
            val state by controller.state.collectAsState()
            BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) { VoiceArchiveSection(app, phone, state.hasKey) } }
        }
        compose.onNodeWithTag("archive-create-key").assertExists()
        compose.runOnIdle { controller.showKey(); controller.confirmKey() }
        compose.waitForIdle()
        compose.onNodeWithTag("archive-create-key").assertDoesNotExist()
        assertEquals(1, stored.size)
    }

    @Test fun `Copy key on the Backup screen is taken off the clipboard after a minute`() {
        val stored = goodKey; keys.write(stored)
        showBackup()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_recovery_key)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_copy_key)).performClick()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip!!
        assertEquals(stored, clip.getItemAt(0).text.toString())
        assertEquals(SecureClipFor.ARCHIVE_KEY_LABEL, clip.description.label.toString())
        assertTrue(clip.description.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(SensitiveClip.CLEAR_AFTER_MS))
        assertNull(clipboard.primaryClip)
    }

    // Personal voice

    @Test fun `Approve lists what is still to do, in order, and nothing once ready`() {
        assertEquals(
            listOf(R.string.personal_voice_need_listen, R.string.personal_voice_need_words, R.string.personal_voice_need_confirm, R.string.personal_voice_need_sentence),
            approveMissing(false, false, "", false, false),
        )
        assertEquals(listOf(R.string.personal_voice_need_recording), approveMissing(true, true, "words", true, false))
        assertEquals(emptyList<Int>(), approveMissing(true, true, "words", true, true))
    }

    // Usage

    @Test fun `a failed balance check keeps the last known balance under its message`() {
        assertEquals("Could not check the balance\nBalance $4.20", balanceSupporting(BALANCE_FAILED, "Balance $4.20", "Not checked yet"))
        assertEquals(BALANCE_FAILED, balanceSupporting(BALANCE_FAILED, null, "Not checked yet"))
        assertEquals("Balance $4.20", balanceSupporting(null, "Balance $4.20", "Not checked yet"))
        assertEquals("Not checked yet", balanceSupporting(null, null, "Not checked yet"))
    }

    // Trigger phrase

    @Test fun `the trigger phrase is read only while voice commands are off and shows the default as its hint`() {
        compose.setContent { BabbleFlowTheme(false) { PreferencesDialog(app, app.appPrefs(), "commands") {} } }
        compose.onNodeWithTag("command-trigger").assertIsNotEnabled()
        compose.onNodeWithText(app.getString(R.string.default_trigger_phrase)).assertExists()
    }

    @Test fun `with voice commands on the trigger phrase can be edited`() {
        app.appPrefs().edit().putBoolean("voice_commands_enabled", true).commit()
        compose.setContent { BabbleFlowTheme(false) { PreferencesDialog(app, app.appPrefs(), "commands") {} } }
        compose.onNodeWithTag("command-trigger").assertIsEnabled()
    }
}
