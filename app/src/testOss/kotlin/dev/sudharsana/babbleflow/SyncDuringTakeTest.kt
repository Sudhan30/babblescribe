package dev.sudharsana.babbleflow

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import javax.crypto.KeyGenerator

/** Audio an older version left without a note stays on the phone while a take is running too. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncDuringTakeTest : PolishStylesFixture() {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    @After fun clear() { RecordingRuntime.installForTest(null); VoiceRecordingStore.resetForTest(); FakeAndroidKeyStore.remove() }

    @Test fun `a leftover stays and a newer recording is offered during a take`() {
        FakeAndroidKeyStore.install()
        awaitStartupStamp(c)
        c.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1_000L).putLong(NoteDeletion.NEWEST_PREF, 1_000L).commit()
        VoiceRecordingStore.resetForTest()
        val store = VoiceRecordingStore.get(c)
        store.entries().forEach { store.delete(it.id) }
        listOf("leftover" to 500L, "fresh" to 5_000L).forEach { (id, at) ->
            store.create(id, 16000); store.append(id, ByteArray(320))
            store.modify(id) { it.copy(createdAt = at, status = "complete") }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "take-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val route = StudioRoute(false, "whisper-large-v3", "Fixture GPU", ServerConfig("https://speech.example", "whisper-large-v3", "auto", true, allowNoKey = true))
        val controller = main.own(StudioController(c, repo, { StudioViewModelTest.FakeMic() }, StudioSpeechProcessor { _, _ -> error("not asked") }, { route }, { true }))
        RecordingRuntime.installForTest(controller)
        controller.start()
        dispatcher.scheduler.runCurrent()
        assertEquals(StudioPhase.RECORDING, controller.state.value.phase)

        val tried = mutableListOf<String>()
        runBlocking { VoiceSyncWorker.syncRecords(store, { false }, NoteDeletion.stayingFromSync(c)!!) { tried += it } }
        assertEquals(listOf("fresh"), tried)
    }
}
