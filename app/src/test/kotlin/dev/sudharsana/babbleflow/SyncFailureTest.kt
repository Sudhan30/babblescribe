package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import javax.crypto.KeyGenerator

/** One recording that cannot be uploaded does not hold back the rest; a failure every recording would meet ends the pass. */
@RunWith(RobolectricTestRunner::class)
class SyncFailureTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val root = File(RuntimeEnvironment.getApplication().cacheDir, "sync-fail-${UUID.randomUUID()}")
    private val threads = java.util.Collections.synchronizedList(mutableListOf<Thread>())
    private val inner = AesHistoryCipher { key }
    private val store = VoiceRecordingStore(root, object : HistoryCipher {
        override fun encrypt(value: ByteArray, aad: ByteArray) = inner.encrypt(value, aad)
        override fun decrypt(value: ByteArray, aad: ByteArray): ByteArray { threads += Thread.currentThread(); return inner.decrypt(value, aad) }
    })

    private fun library() = listOf("old" to 1L, "middle" to 2L, "new" to 3L).forEach { (id, at) ->
        store.create(id, 16000); store.append(id, ByteArray(320))
        store.modify(id) { it.copy(createdAt = at, status = "complete") }
    }
    /** The ids that were tried, and what the pass threw. */
    private fun pass(failing: String, failure: Exception): Pair<List<String>, Throwable?> {
        val tried = mutableListOf<String>()
        val thrown = runCatching {
            runBlocking { VoiceSyncWorker.syncRecords(store, { false }) { tried += it; if (it == failing) throw failure } }
        }.exceptionOrNull()
        return tried to thrown
    }

    @Test fun `a failure of one recording is told after the others have been tried`() {
        library()
        listOf(IllegalStateException("bad"), VoiceServerError(null, "bad", 500), VoiceServerError(null, "gone", 410), FileNotFoundException("part")).forEach { failure ->
            val (tried, thrown) = pass("new", failure)
            assertEquals("$failure", listOf("new", "middle", "old"), tried)
            assertEquals(failure.javaClass, thrown!!.javaClass)
        }
    }

    @Test fun `a failure every recording would meet ends the pass at once`() {
        library()
        listOf(IOException("no network"), VoiceServerError(null, "refused", 401), VoiceServerError(null, "busy", 503), NoRecordingLibrary(), PhoneOnlyRefused()).forEach { failure ->
            val (tried, thrown) = pass("new", failure)
            assertEquals("$failure", listOf("new"), tried)
            assertEquals(failure.javaClass, thrown!!.javaClass)
        }
    }

    @Test fun `a recording whose manifest cannot be read does not hold back the others`() {
        library()
        File(root, "middle/manifest").writeBytes(ByteArray(40))
        val (tried, thrown) = pass("none", IllegalStateException())
        assertEquals(listOf("new", "old"), tried)
        assertNotNull("the pass still says it failed", thrown)
    }

    @Test fun `the library is listed off the calling thread`() {
        library(); threads.clear()
        pass("none", IllegalStateException())
        assertTrue(threads.isNotEmpty())
        assertFalse(Thread.currentThread() in threads)
    }
}
