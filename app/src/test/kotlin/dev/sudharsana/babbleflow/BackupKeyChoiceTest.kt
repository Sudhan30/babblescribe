package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import java.io.File
import java.time.Duration
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A stored recovery key changes only when the person chose it, and a key someone may have copied stays the same until it is confirmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackupKeyChoiceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    /** [locked]: a key is stored but cannot be read right now. */
    private class Keys(var value: String = "", var locked: Boolean = false) : BackupKeyStore {
        var writes = 0
        override fun read() = if (locked) "" else value
        override fun stored() = if (locked) null else value
        override fun write(key: String) { check(!locked); writes++; value = key }
    }
    private val keys = Keys()
    private val goodKey get() = BackupRecoveryKey.generate()

    private fun cipher(): AesHistoryCipher {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return AesHistoryCipher { key }
    }
    private fun model(): BackupViewModel {
        val history = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "kc-${UUID.randomUUID()}.db"), cipher()))
        return BackupViewModel(app, history, keys)
    }

    private lateinit var archiveStore: VoiceRecordingStore
    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        archiveStore = VoiceRecordingStore.createForTest(File(app.cacheDir, "kc-${UUID.randomUUID()}"), cipher())
    }
    @After fun done() { VoiceRecordingStore.resetForTest(); archiveStore.root.deleteRecursively() }

    // Viewing never writes

    @Test fun `Done on an open key dialog does not undo a key chosen since`() {
        val old = goodKey; val chosen = goodKey; keys.value = old
        val vm = model(); vm.showKey("file")
        keys.value = chosen // a finished voice restore, and the person said to use its key
        assertNull("the file is not made before the person sees the key", vm.confirmKey())
        assertEquals(chosen, keys.value); assertEquals(0, keys.writes)
        assertEquals(chosen, vm.state.value.shownKey); assertFalse(vm.state.value.newKey)
        assertEquals("file", vm.confirmKey())
        assertEquals(0, keys.writes)
    }

    // A new key stays the same until it is confirmed

    @Test fun `a new key that was closed without confirming is shown again, and dropped once confirmed`() {
        val vm = model()
        vm.showKey("file"); val first = vm.state.value.shownKey!!
        vm.dismissKey() // an outside tap, a rotation or leaving the screen
        vm.showKey("file")
        assertEquals(first, vm.state.value.shownKey); assertTrue(vm.state.value.newKey)
        assertEquals("", keys.value)
        vm.confirmKey(); assertEquals(first, keys.value)
        keys.value = ""; vm.showKey()
        assertNotEquals("a confirmed key is not kept in memory", first, vm.state.value.shownKey)
    }

    // A stored key that cannot be read

    @Test fun `no key is shown or written while the stored one cannot be read`() {
        val stored = goodKey; keys.value = stored; keys.locked = true
        val vm = model(); vm.showKey("file")
        assertNull(vm.state.value.shownKey)
        assertEquals(app.getString(R.string.l10n_bk_key_protect_failed), vm.state.value.message)
        assertTrue(vm.state.value.problem)
        assertEquals(stored, keys.value); assertEquals(0, keys.writes)
    }

    @Test fun `a key dialog open when the store stops reading writes nothing`() {
        val vm = model(); vm.showKey("file"); keys.locked = true
        assertNull(vm.confirmKey())
        assertEquals(0, keys.writes)
        assertEquals(app.getString(R.string.l10n_bk_key_protect_failed), vm.state.value.message)
    }

    private fun aes(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun sealed(text: String, key: SecretKey): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key)
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    @Test fun `a slot is unreadable unless its loss is certain`() {
        val key = aes(); val raw = sealed("the key", key)
        assertEquals("the key", SecureKeyStorage.openBackupSlot(raw) { key })
        assertEquals("nothing stored", "", SecureKeyStorage.openBackupSlot(null) { key })
        assertEquals("the Keystore entry is gone", "", SecureKeyStorage.openBackupSlot(raw) { null })
        assertEquals("another Keystore key: the tag does not match", "", SecureKeyStorage.openBackupSlot(raw) { aes() })
        assertEquals("not something this app wrote", "", SecureKeyStorage.openBackupSlot("%%%") { key })
        assertEquals("too short to hold anything", "", SecureKeyStorage.openBackupSlot("AAAA") { key })
        assertNull("the Keystore failed this time", SecureKeyStorage.openBackupSlot(raw) { throw java.security.KeyStoreException("busy") })
    }

    /** Robolectric has no Android Keystore, which is a Keystore that fails: the real store must neither throw on read nor write over the slot. */
    @Test fun `the phone's store keeps a slot it cannot read`() {
        val prefs = app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE)
        val raw = sealed("the key", aes())
        prefs.edit().putString("backup_recovery_key", raw).commit()
        val store = AndroidBackupKeyStore(app)
        assertEquals("", store.read())
        assertNull(store.stored())
        assertTrue(runCatching { store.write(goodKey) }.isFailure)
        assertEquals(raw, prefs.getString("backup_recovery_key", null))
    }

    @Test fun `a restore writes no key over one that cannot be read, and says so`() {
        val recovery = goodKey
        val file = File(app.cacheDir, "${UUID.randomUUID()}.babbleflow")
        file.writeBytes(BackupArchive.encrypt(BackupSnapshot(1, listOf(TranscriptEntry(text = "a note"))), recovery))
        keys.value = goodKey; keys.locked = true
        val vm = model()
        compose.runOnIdle { vm.selectFile(android.net.Uri.fromFile(file)); vm.unlock(recovery) }
        compose.waitUntilIdling { vm.state.value.preview != null && !vm.state.value.busy }
        compose.runOnIdle { vm.restore(false) }
        compose.waitUntilIdling { vm.state.value.preview == null && !vm.state.value.busy }
        assertEquals(0, keys.writes)
        assertTrue(vm.state.value.message.contains(app.getString(R.string.l10n_bk_key_not_protected)))
    }

    /** An "AndroidKeyStore" whose lookup answers with [entry]. Like the framework's, [KeyStore.containsAlias] says false also when the lookup fails. */
    private fun withKeystore(entry: () -> SecretKey?, test: () -> Unit) {
        val spi = object : java.security.KeyStoreSpi() {
            override fun engineGetKey(alias: String?, password: CharArray?): java.security.Key? = entry()
            override fun engineContainsAlias(alias: String?) = runCatching { entry() != null }.getOrDefault(false)
            override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
            override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
            override fun engineGetCertificateChain(alias: String?) = null
            override fun engineGetCertificate(alias: String?) = null
            override fun engineGetCreationDate(alias: String?) = null
            override fun engineSetKeyEntry(alias: String?, key: java.security.Key?, password: CharArray?, chain: Array<out java.security.cert.Certificate>?) {}
            override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out java.security.cert.Certificate>?) {}
            override fun engineSetCertificateEntry(alias: String?, cert: java.security.cert.Certificate?) {}
            override fun engineDeleteEntry(alias: String?) {}
            override fun engineAliases() = java.util.Collections.emptyEnumeration<String>()
            override fun engineSize() = 0
            override fun engineIsKeyEntry(alias: String?) = false
            override fun engineIsCertificateEntry(alias: String?) = false
            override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?) = null
        }
        val provider = object : java.security.Provider("AndroidKeyStore", 1.0, "test") {
            init {
                putService(object : java.security.Provider.Service(this, "KeyStore", "AndroidKeyStore", spi.javaClass.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = spi
                })
            }
        }
        java.security.Security.addProvider(provider)
        try { test() } finally { java.security.Security.removeProvider(provider.name) }
    }

    @Test fun `only a Keystore entry that is not found counts as gone`() {
        val prefs = app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE)
        val key = aes()
        prefs.edit().putString("backup_recovery_key", sealed("the key", key)).commit()
        val store = AndroidBackupKeyStore(app)
        withKeystore({ key }) { assertEquals("the key", store.stored()) }
        withKeystore({ null }) { assertEquals("not found: nothing left to lose", "", store.stored()) }
        withKeystore({ throw java.security.UnrecoverableKeyException("busy") }) { assertNull("the lookup failed this time", store.stored()) }
    }

    /** Only the read of the stored key fails: encrypting would work, so nothing but the guard stands in the way of writing over it. */
    @Test fun `saving never writes over a key the Keystore could not read just now`() {
        FakeAndroidKeyStore.install()
        try {
            val first = goodKey
            SecureKeyStorage.saveBackupRecoveryKey(app, first)
            val prefs = app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE)
            val raw = prefs.getString("backup_recovery_key", null)
            FakeAndroidKeyStore.failGetKey = { Throwable().stackTrace.any { it.methodName == "storedBackupKey" } }
            assertTrue(runCatching { SecureKeyStorage.saveBackupRecoveryKey(app, goodKey) }.isFailure)
            assertEquals(raw, prefs.getString("backup_recovery_key", null))
            FakeAndroidKeyStore.failGetKey = null
            assertEquals(first, SecureKeyStorage.backupRecoveryKey(app))
        } finally {
            app.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE).edit().clear().commit()
            FakeAndroidKeyStore.remove()
        }
    }

    // The two cards on the Backup screen, one key store

    private fun screen(vm: BackupViewModel) {
        compose.setContent { BabbleFlowTheme(false) { BackupScreen(app, vm, cloud = null) } }
        compose.waitForIdle()
    }
    private fun createOnVoiceCard() = compose.onNodeWithTag("archive-create-key").performScrollTo().performClick()

    @Test fun `a key made on the voice card is stored only after the person says it is saved`() {
        screen(model())
        createOnVoiceCard()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_key_title_new)).assertIsDisplayed()
        assertEquals("", keys.value)
        compose.onNodeWithText(app.getString(R.string.l10n_bk_continue)).assertIsNotEnabled()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_key_saved)).performClick()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_continue)).performClick()
        compose.waitForIdle()
        assertTrue(keys.value.isNotBlank()); assertEquals(1, keys.writes)
        compose.onNodeWithTag("archive-create-key").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.archive_export_button)).assertExists()
    }

    @Test fun `the voice card shows a key stored since it was drawn and does not replace it`() {
        screen(model())
        val saved = goodKey; keys.value = saved
        createOnVoiceCard()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_key_title_view)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.l10n_bk_done)).performClick()
        compose.waitForIdle()
        assertEquals(saved, keys.value); assertEquals(0, keys.writes)
        compose.onNodeWithTag("archive-create-key").assertDoesNotExist()
    }

    @Test fun `the voice card says it failed while the stored key cannot be read`() {
        keys.value = goodKey; keys.locked = true
        screen(model())
        createOnVoiceCard()
        compose.onNodeWithText(app.getString(R.string.recordings_action_failed)).assertExists()
        assertEquals(0, keys.writes)
    }

    // The voice archive run

    private fun picker(picked: () -> android.net.Uri?) = object : androidx.activity.result.ActivityResultRegistryOwner {
        override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                @Suppress("UNCHECKED_CAST") dispatchResult(requestCode, picked() as O)
            }
        }
    }
    private fun voiceCard(picked: () -> android.net.Uri?) {
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides picker(picked)) {
                BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier) { VoiceArchiveSection(app, keys) } }
            }
        }
        compose.waitForIdle()
    }
    private fun run() = androidx.lifecycle.ViewModelProvider(app)[VoiceArchiveViewModel::class.java]

    @Test fun `an export uses the key stored now, not the one the card was drawn with`() {
        keys.value = goodKey; val now = goodKey
        val file = File(app.cacheDir, "${UUID.randomUUID()}.babbleflowvoice")
        voiceCard { android.net.Uri.fromFile(file) }
        keys.value = now
        compose.onNodeWithText(app.getString(R.string.archive_export_button)).performClick()
        compose.waitUntilIdling { !run().busy && run().message != null }
        assertEquals(0, file.inputStream().use { VoiceArchive.restore(archiveStore, it, now) })
    }

    @Test fun `no restore can be started over a run, and a typed key does not outlast a run`() {
        keys.value = goodKey
        voiceCard { null }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        compose.onNodeWithText(app.getString(R.string.archive_key_and_restore)).performClick()
        compose.runOnIdle { run().perform { gate.await(); { _: Context -> "done" } } }
        compose.onNodeWithText(app.getString(R.string.archive_choose_restore)).assertIsNotEnabled()
        compose.runOnIdle { run().restoreKey = goodKey; gate.complete(Unit) }
        compose.waitUntilIdling { !run().busy }
        assertEquals("cleared when a run ends", "", run().restoreKey)
        val second = kotlinx.coroutines.CompletableDeferred<Unit>()
        compose.runOnIdle {
            run().perform { second.await(); { _: Context -> "done" } }
            run().restoreKey = goodKey
            run().perform { { _: Context -> "refused" } }
            assertEquals("cleared when a run is refused", "", run().restoreKey)
            second.complete(Unit)
        }
    }

    @Test fun `a rotation keeps the key question of a finished restore`() {
        keys.value = goodKey
        fun show() = compose.activityRule.scenario.onActivity { activity ->
            activity.setContent { BabbleFlowTheme(false) { VoiceArchiveSection(activity, keys) } }
        }
        show(); compose.waitForIdle()
        compose.runOnIdle { run().offerKey = goodKey }
        compose.activityRule.scenario.recreate()
        show(); compose.waitForIdle()
        compose.onNodeWithText(app.getString(R.string.archive_use_key_body)).assertIsDisplayed()
    }

    // The clipboard

    @Test fun `an older timer does not clear a newer copy`() {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        fun idle(ms: Long) = shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        SensitiveClip.copy(app, SecureClipFor.ARCHIVE_KEY_LABEL, "first")
        idle(40_000)
        SensitiveClip.copy(app, SecureClipFor.ARCHIVE_KEY_LABEL, "second")
        idle(30_000)
        assertEquals("second", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        idle(31_000)
        assertNull(clipboard.primaryClip)
    }
}
