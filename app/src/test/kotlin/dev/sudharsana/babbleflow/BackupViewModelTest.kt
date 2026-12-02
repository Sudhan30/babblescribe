package dev.sudharsana.babbleflow

import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class BackupViewModelTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val dispatcher=StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    class Keys(var value:String=""):BackupKeyStore {override fun read()=value;override fun write(key:String) {value=key}}
    private fun repo():TranscriptRepository {
        val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
        return TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"backup-vm-${UUID.randomUUID()}.db"),AesHistoryCipher {key}))
    }
    @Before fun setup() {app.appPrefs().edit().clear().commit()}
    private suspend fun TestScope.wait(vm:BackupViewModel) {runCurrent();while(vm.state.value.busy) {delay(10);yield()}}
    @Test fun `file backup can be unlocked reviewed and restored on another device`()=runTest(dispatcher) {
        val source=repo();val note=TranscriptEntry(text="வணக்கம் உலகம்",pinned=true)
        source.save(note,source.policy());val keys=Keys()
        val vm=BackupViewModel(app,source,keys)
        vm.showKey("file");assertTrue(keys.value.isBlank());val key=vm.state.value.shownKey!!
        assertEquals("file",vm.confirmKey());assertEquals(key,keys.value)
        val file=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow");val uri=Uri.fromFile(file)
        vm.exportFile(uri);wait(vm)
        assertTrue(vm.state.value.message.startsWith("Encrypted backup file written"))
        val destination=repo();val destinationKeys=Keys();val restore=BackupViewModel(app,destination,destinationKeys)
        restore.selectFile(uri);restore.unlock(key);wait(restore)
        assertEquals(1,restore.state.value.preview!!.notes);assertTrue(destination.entries().isEmpty())
        restore.restore(false);wait(restore);assertEquals(note,destination.entries().single());assertEquals(key,destinationKeys.value)
        restore.selectFile(uri);restore.unlock(key);wait(restore);restore.restore(false);wait(restore)
        assertEquals(1,destination.entries().size);assertTrue(restore.state.value.message.contains("skipped 1"))
        file.delete();Unit
    }
    @Test fun `wrong key cannot preview or change local notes`()=runTest(dispatcher) {
        val destination=repo();val existing=TranscriptEntry(text="Keep my local note");destination.save(existing,destination.policy())
        val file=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        file.writeBytes(BackupArchive.encrypt(BackupSnapshot(1,listOf(TranscriptEntry(text="Other note"))),BackupRecoveryKey.generate()))
        val vm=BackupViewModel(app,destination,Keys());vm.selectFile(Uri.fromFile(file));vm.unlock(BackupRecoveryKey.generate());wait(vm)
        assertNull(vm.state.value.preview);assertTrue(vm.state.value.unlock)
        assertEquals(listOf(existing),destination.entries());assertTrue(vm.state.value.message.startsWith("Could not unlock"))
        file.delete();Unit
    }
    @Test fun `a failed unlock is marked as a problem and a good one is not`()=runTest(dispatcher) {
        val destination=repo()
        val key=BackupRecoveryKey.generate()
        val file=File(app.cacheDir,"${UUID.randomUUID()}.babbleflow")
        file.writeBytes(BackupArchive.encrypt(BackupSnapshot(1,listOf(TranscriptEntry(text="Other note"))),key))
        val vm=BackupViewModel(app,destination,Keys());vm.selectFile(Uri.fromFile(file))
        vm.unlock(BackupRecoveryKey.generate());wait(vm)
        assertTrue("the failure is a problem",vm.state.value.problem)
        vm.unlock(key);wait(vm)
        assertFalse("a new operation starts clean",vm.state.value.problem)
        assertNotNull(vm.state.value.preview)
        file.delete();Unit
    }
    @Test fun `the restore box names the polishing style and prompt when the file carries them`() {
        val plain=restoreSettingsLabel(app, BackupPreview(1,0))
        assertFalse(plain.contains("polishing"))
        assertTrue(restoreSettingsLabel(app, BackupPreview(1,0,polishing=true)).contains("polishing style"))
        val prompt=restoreSettingsLabel(app, BackupPreview(1,0,polishing=true,customPrompt=true))
        assertTrue(prompt.contains("polishing style and prompt"))
    }
}
