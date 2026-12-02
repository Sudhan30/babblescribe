package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the sealed index keeps for recordings: the choice, the upload plan with its chunk hashes, the blob records and the count left. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupLedgerRecordingsTest {
    private val keystore = FakeKeystore()
    private val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() })
    private val ledger = BackupLedger(index)

    @Before fun connect() {
        assertTrue(index.connect("me@example.com"))
        assertTrue(ledger.setUp(ByteArray(32) { 1 }, ByteArray(112) { 2 }, ByteArray(16) { 3 }, true, true))
    }

    @Test fun `recordings are off until chosen, the choice is kept and the other choices are not disturbed`() {
        assertFalse(ledger.includeRecordings())
        assertTrue(ledger.setComponents(false, true, true))
        assertTrue(ledger.includeRecordings()); assertFalse(ledger.includeVersions()); assertTrue(ledger.includeSettings())
        assertTrue("a call that does not name recordings leaves the choice alone", ledger.setComponents(true, false))
        assertTrue(ledger.includeRecordings()); assertFalse(ledger.includeSettings())
        assertTrue(ledger.setComponents(true, true, false)); assertFalse(ledger.includeRecordings())
        ledger.setComponents(true, true, true)
        assertTrue("setting up again keeps the choice", ledger.setUp(ByteArray(32) { 1 }, ByteArray(112) { 2 }, ByteArray(16) { 3 }, true, true))
        assertTrue(ledger.includeRecordings())
    }

    @Test fun `a session keeps the chunk hashes of its plan, and a small blob's session has none`() {
        val hashes = ByteArray(32 * 40) { (it * 7).toByte() }
        val session = SavedSession("B-a", GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "https://x", 5L, ByteArray(32) { 9 }, "ab".repeat(32), 40L * 1024 * 1024, hashes)
        assertTrue(ledger.saveSession(session))
        assertEquals(session, ledger.session())
        assertArrayEquals(hashes, ledger.session()!!.chunkHashes)
        assertTrue(ledger.saveSession(session.copy(uri = null, chunkHashes = ByteArray(0))))
        assertEquals(0, ledger.session()!!.chunkHashes.size)
        assertNull(ledger.session()!!.uri)
    }

    @Test fun `each blob has its own upload slot, the newest eight are kept, and one can be cleared alone`() {
        fun s(n: Int, uri: String? = "u$n") = SavedSession("B-$n", 3, uri, n.toLong(), ByteArray(32) { n.toByte() }, "ab".repeat(32), 5L, ByteArray(32))
        (1..10).forEach { assertTrue(ledger.saveSession(s(it))) }
        assertEquals((3..10).map { "B-$it" }, ledger.sessions().map { it.name })
        assertEquals("B-10", ledger.session()!!.name)
        assertEquals(s(5), ledger.session("B-5"))
        // Saving again replaces that blob's slot in place and keeps its place in the order.
        assertTrue(ledger.saveSession(s(5, uri = "again")))
        assertEquals("again", ledger.session("B-5")!!.uri); assertEquals((3..10).map { "B-$it" }, ledger.sessions().map { it.name })
        assertTrue(ledger.clearSession("B-5"))
        assertNull(ledger.session("B-5")); assertEquals(7, ledger.sessions().size)
        assertTrue(ledger.clearSession()); assertTrue(ledger.sessions().isEmpty()); assertNull(ledger.session())
    }

    @Test fun `all blob records come out in one read, matching the single reads`() {
        val records = (1..5).map { BlobRecord("B-$it", "id$it", "sha$it", it * 10L, it * 11L, "md5$it", it * 1000L) }
        records.forEach { assertTrue(ledger.putBlob(it)) }
        val all = ledger.blobs()
        assertEquals(records.associateBy { it.name }, all)
        records.forEach { assertEquals(it, ledger.blob(it.name)) }
        ledger.removeBlob("B-3")
        assertFalse(ledger.blobs().containsKey("B-3")); assertEquals(4, ledger.blobs().size)
        assertTrue(ledger.forgetBlobs()); assertTrue(ledger.blobs().isEmpty())
    }

    @Test fun `the number of recordings left is kept and a wiped index forgets it`() {
        assertEquals(0, ledger.recordingsLeft())
        assertTrue(ledger.setRecordingsLeft(7)); assertEquals(7, ledger.recordingsLeft())
        index.wipe()
        assertEquals(0, ledger.recordingsLeft()); assertFalse(ledger.setRecordingsLeft(3)); assertFalse(ledger.includeRecordings())
    }
}
