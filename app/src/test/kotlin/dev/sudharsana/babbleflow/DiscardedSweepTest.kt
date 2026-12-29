package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** What happens to a take history no longer allows when it could not be deleted at once: [DiscardedTakes]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscardedSweepTest {
    private val app get() = RuntimeEnvironment.getApplication()
    /** Fails the chosen kind of access, to stand in for a disk or key problem. */
    private class Failing(private val inner: HistoryCipher) : HistoryCipher {
        @Volatile var failMark = false
        @Volatile var failRead = false
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            if (failMark && String(bytes).contains("\"status\":\"discarded\"")) throw java.io.IOException("disk full")
            return inner.encrypt(bytes, aad)
        }
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            if (failRead) throw java.io.IOException("unreadable")
            return inner.decrypt(bytes, aad)
        }
    }
    private lateinit var cipher: Failing
    private lateinit var store: VoiceRecordingStore
    private val queued = mutableListOf<String>()

    @Before fun setup() {
        awaitStartupStamp(app as BabbleFlowApplication)
        app.appPrefs().edit().clear().commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        cipher = Failing(AesHistoryCipher { key })
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "sweep-${UUID.randomUUID()}"), cipher)
    }
    @After fun reset() { VoiceRecordingStore.resetForTest(); LiveWork.clearForTest() }

    private fun take(id: String, server: String = "", status: String = "saved"): String {
        store.create(id, 16000); store.append(id, ByteArray(3200) { 1 })
        store.modify(id) { it.copy(status = status, serverUrl = server) }
        return id
    }
    private val queue: (VoiceRecording) -> Unit = { queued += it.serverUrl }
    private val unpaired: (VoiceRecording) -> Unit = { throw NotPairedException("unpaired") }
    private val locked: (VoiceRecordingStore, String) -> Unit = { _, _ -> throw java.io.IOException("locked") }
    private fun repo() = TranscriptRepository.get(app)
    private fun row() = runBlocking { NoteDeletion.leftovers(app, null, repo()) }

    @Test fun aTakeThatCouldNotBeDeletedIsInTheLeftoverRowUntilTheNextStartRemovesIt() {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        val id = take("a")
        assertFalse(DiscardedTakes.purge(store, id, queue, locked))
        assertEquals("listed even with history off", listOf(id), row())
        DiscardedTakes.sweep(store, queue) { false }
        assertFalse(store.exists(id)); assertEquals(emptyList<String>(), row())
    }
    @Test fun aServerDeleteThatCannotBeQueuedKeepsTheTakeAndTheSweepFinishesIt() {
        val id = take("a", server = "http://server")
        assertEquals(0, store.get(id).syncedChunks)
        assertFalse(DiscardedTakes.purge(store, id, unpaired))
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
        DiscardedTakes.sweep(store, unpaired) { false }
        assertTrue("still not queued, still kept", store.exists(id))
        DiscardedTakes.sweep(store, queue) { false }
        assertEquals(listOf("http://server"), queued); assertFalse(store.exists(id))
    }
    @Test fun theSweepLeavesLiveWorkAndOtherRecordingsAlone() {
        val live = take("live", status = VoiceRecording.DISCARDED); val kept = take("kept")
        DiscardedTakes.sweep(store, queue) { it == live }
        assertTrue(store.exists(live)); assertTrue(store.exists(kept))
    }
    @Test fun aMarkThatCannotBeWrittenStillReadsTheStoredRecord() {
        val id = take("a", server = "http://server"); cipher.failMark = true
        assertTrue(DiscardedTakes.purge(store, id, queue))
        assertEquals(listOf("http://server"), queued); assertFalse(store.exists(id))
    }
    @Test fun aRecordThatCannotBeReadIsKept() {
        val id = take("a", server = "http://server"); cipher.failRead = true
        assertFalse(DiscardedTakes.purge(store, id, queue))
        assertTrue(store.exists(id)); assertEquals(emptyList<String>(), queued)
    }
    @Test fun aTakeAlreadyGoneCountsAsDeleted() {
        assertTrue(DiscardedTakes.purge(store, "gone", queue))
    }
    @Test fun thePersonCanDeleteItFromTheRowWithHistoryOff() {
        val id = take("a", status = VoiceRecording.DISCARDED); val finished = take("b", status = "complete")
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(listOf(id), runBlocking { NoteDeletion.leftovers(app, null, repo()) })
        val result = runBlocking { NoteDeletion.deleteLeftovers(app, listOf(id, finished), null, repo()) }
        assertEquals(1, result.deleted)
        assertFalse(store.exists(id)); assertTrue("history off leaves finished takes alone", store.exists(finished))
    }
    /** Older versions wrote the selected speech service's address on every recording, paired or not. */
    @Test fun anOldRecordWithACloudAddressCanStillBeDeletedByHand() {
        val id = take("a", server = "https://api.example.com/v1", status = VoiceRecording.DISCARDED)
        assertEquals(DiscardedTakes.Removal.COPY_MAY_REMAIN, DiscardedTakes.remove(store, id, unpaired))
        assertFalse(store.exists(id))
    }
    @Test fun anOldRecordOfTheStillPairedServerQueuesItsDelete() {
        val id = take("a", server = "https://speech.example/v1", status = VoiceRecording.DISCARDED)
        assertEquals(DiscardedTakes.Removal.DELETED, DiscardedTakes.remove(store, id, queue))
        assertEquals(listOf("https://speech.example/v1"), queued)
    }
    @Test fun anOldRecordOfAServerNoLongerPairedIsKeptByTheSweepAndDeletedByHand() {
        val id = take("a", server = "http://192.168.1.5:8000/v1", status = VoiceRecording.DISCARDED)
        DiscardedTakes.sweep(store, unpaired) { false }
        assertTrue("it may have been a library server, so no silent delete", store.exists(id))
        assertEquals(DiscardedTakes.Removal.COPY_MAY_REMAIN, DiscardedTakes.remove(store, id, unpaired))
    }
    @Test fun theRowCountsItWithHistoryOnToo() {
        val id = take("a", status = VoiceRecording.DISCARDED)
        assertEquals(listOf(id), row())
    }
    @Test fun keepNeverRemembersATakeThatWasToBeDeleted() {
        val marked = take("a", status = VoiceRecording.DISCARDED); val old = take("b", status = "complete")
        NoteDeletion.keep(app, listOf(marked, old))
        assertEquals(setOf(old), NoteDeletion.kept(app))
    }
    @Test fun theMarkOnceStoredStays() {
        val id = take("a", status = VoiceRecording.DISCARDED)
        store.modify(id) { it.copy(status = "saved") }
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
        store.modifyIf(id) { it.copy(status = "complete") }
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
        store.restartPass(id)
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
    }
    /** A process killed between the note's save and the lifting of the mark leaves a marked recording that a note names. */
    @Test fun theStartSweepNeverDeletesAudioAStoredNoteNames() {
        val id = take("named", status = VoiceRecording.DISCARDED)
        val noteKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val notes = TranscriptRepository.createForTest(app, AesHistoryCipher { noteKey })
        runBlocking { assertTrue(notes.save(TranscriptEntry(id = "named-note", text = "words", recordingId = id), notes.policy())) }
        DiscardedTakes.sweep(app)
        assertTrue(store.exists(id))
    }
    @Test fun theStartSweepLiftsTheMarkWhenHistoryIsOnAndANoteNamesTheAudio() {
        val id = take("lifted", status = VoiceRecording.DISCARDED)
        val noteKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val notes = TranscriptRepository.createForTest(app, AesHistoryCipher { noteKey })
        runBlocking { assertTrue(notes.save(TranscriptEntry(id = "lifted-note", text = "words", recordingId = id), notes.policy())) }
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        DiscardedTakes.sweep(app)
        assertEquals("history off keeps the mark", VoiceRecording.DISCARDED, store.get(id).status)
        app.appPrefs().edit().putBoolean("save_history", true).commit()
        DiscardedTakes.sweep(app)
        assertEquals("complete", store.get(id).status)
    }
    @Test fun theStartSweepKeepsTheMarkOfAMeetingWhoseNoteIsStored() {
        val id = take("met", status = VoiceRecording.DISCARDED)
        val noteKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val notes = TranscriptRepository.createForTest(app, AesHistoryCipher { noteKey })
        runBlocking { assertTrue(notes.save(TranscriptEntry(id = "met-note", text = "words", recordingId = id), notes.policy())) }
        FakeAndroidKeyStore.install()
        try {
            MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.RECORDING, updatedAt = 5), 0)
            DiscardedTakes.sweep(app)
        } finally { FakeAndroidKeyStore.remove() }
        assertTrue(store.exists(id))
        assertEquals(VoiceRecording.DISCARDED, store.get(id).status)
    }
    @Test fun startingTheAppSweepsWhatIsLeft() {
        val id = take("a", status = VoiceRecording.DISCARDED)
        (app as BabbleFlowApplication).onCreate()
        awaitStartupStamp(app as BabbleFlowApplication)
        assertFalse(store.exists(id))
    }

    /** Takes being recorded while [change] runs, as the capture thread marks them. */
    private fun whileRecording(vararg ids: String, change: () -> Unit) {
        ids.forEach { LiveWork.register(it, LiveKind.TAKE_WRITE) }
        try { change() } finally { ids.forEach { LiveWork.unregister(it) } }
    }
    private fun saving(on: Boolean) = DiscardedTakes.setHistory(app.appPrefs(), on)
    private fun recording(id: String) = take(id, status = "recording")
    private fun notes(): TranscriptRepository {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return TranscriptRepository.createForTest(app, AesHistoryCipher { key })
    }

    @Test fun aTakeCutOffAfterSavingWasSwitchedOffIsDeletedAtTheNextStart() {
        notes()
        val stillRecording = recording("a"); val repaired = recording("b")
        whileRecording(stillRecording, repaired) { saving(false) }
        store.modify(repaired) { it.copy(status = "interrupted") }
        DiscardedTakes.sweep(app)
        assertFalse(store.exists(stillRecording)); assertFalse(store.exists(repaired))
    }
    @Test fun takesSwitchedOffOneAfterTheOtherAreAllNoted() {
        notes()
        val first = recording("a"); val second = recording("b")
        whileRecording(first) { saving(false) }
        whileRecording(second) { saving(false) }
        DiscardedTakes.sweep(app)
        assertFalse(store.exists(first)); assertFalse(store.exists(second))
    }
    @Test fun aTakeCutOffWhileSavingWasOnIsKept() {
        notes()
        val cut = recording("cut")
        saving(false)
        DiscardedTakes.sweep(app)
        assertEquals("recording", store.get(cut).status)
    }
    @Test fun savingSwitchedBackOnForgetsTheTake() {
        notes()
        val id = recording("a")
        whileRecording(id) { saving(false); saving(true) }
        saving(false)
        DiscardedTakes.sweep(app)
        assertEquals("recording", store.get(id).status)
    }
    @Test fun nothingNotedIsTouchedWhileSavingIsOn() {
        notes()
        val id = recording("a")
        whileRecording(id) { saving(false) }
        app.appPrefs().edit().putBoolean("save_history", true).commit()
        DiscardedTakes.sweep(app)
        assertEquals("recording", store.get(id).status)
    }
    @Test fun aNotedTakeThatIsLiveOrFinishedIsKept() {
        notes()
        val live = recording("live"); val done = recording("done")
        whileRecording(live, done) { saving(false) }
        store.modify(done) { it.copy(status = "complete") }
        whileRecording(live) { DiscardedTakes.sweep(app) }
        assertEquals("recording", store.get(live).status); assertEquals("complete", store.get(done).status)
        DiscardedTakes.sweep(app)
        assertFalse("noted until it could be dealt with", store.exists(live)); assertTrue(store.exists(done))
    }
    @Test fun aNotedMeetingIsKept() {
        notes()
        val id = recording("met")
        FakeAndroidKeyStore.install()
        try {
            MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.RECORDING, updatedAt = 5), 0)
            whileRecording(id) { saving(false) }
            DiscardedTakes.sweep(app)
        } finally { FakeAndroidKeyStore.remove() }
        assertEquals("recording", store.get(id).status)
    }
    @Test fun aNotedTakeThatANoteNamesIsNotDeleted() {
        val id = recording("named")
        runBlocking { notes().let { assertTrue(it.save(TranscriptEntry(id = "n", text = "words", recordingId = id), it.policy())) } }
        whileRecording(id) { saving(false) }
        DiscardedTakes.sweep(app)
        assertEquals("not even marked", "recording", store.get(id).status)
    }
    @Test fun aNotedTakeIsNotDeletedWhileANoteCannotBeRead() {
        val writer = notes()
        runBlocking { assertTrue(writer.save(TranscriptEntry(id = "a", text = "words"), writer.policy())) }
        notes()   // another key: the stored note no longer opens
        val id = recording("a")
        whileRecording(id) { saving(false) }
        DiscardedTakes.sweep(app)
        assertEquals("not even marked", "recording", store.get(id).status)
    }
    /** The sweep reads the notes before it takes a take: [during] runs at that read, once. */
    private fun sweepWith(id: String, during: () -> Unit) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val writer = TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        runBlocking { assertTrue(writer.save(TranscriptEntry(id = "other", text = "words"), writer.policy())) }
        whileRecording(id) { saving(false) }
        var ran = false
        // A cipher asks for its key once, at its first use: the sweep's read of the note.
        TranscriptRepository.createForTest(app, AesHistoryCipher { ran = true; during(); key })
        DiscardedTakes.sweep(app)
        assertTrue("the hook ran", ran)
    }
    @Test fun savingSwitchedBackOnDuringTheSweepKeepsTheTake() {
        val id = recording("a")
        sweepWith(id) { app.appPrefs().edit().putBoolean("save_history", true).commit() }
        assertEquals("recording", store.get(id).status)
    }
    @Test fun aNoteForgottenDuringTheSweepKeepsTheTake() {
        val id = recording("a")
        sweepWith(id) { saving(true); saving(false) }
        assertEquals("recording", store.get(id).status)
    }
    @Test fun historySettingGuardHasOneWriter() {
        val writers = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" && Regex("putBoolean\\(\\s*\"save_history\"").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals("write Save notes in history through DiscardedTakes.setHistory", listOf("DiscardedTakes.kt"), writers)
    }
}
