package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** Robolectric only for android.util.Base64. The Keystore key is replaced by an in-memory AES key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupIndexTest {
    internal class MemoryStore : IndexStore {
        var value: String? = null
        var clears = 0
        override fun get() = value
        override fun put(value: String): Boolean { this.value = value; return true }
        override fun clear(): Boolean { value = null; clears++; return true }
    }
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private val store = MemoryStore()
    private var time = 1_000L
    private var keyDeleted = 0
    private fun index(c: HistoryCipher = cipher) = BackupIndex(store, { c }, { keyDeleted++ }, { time++ })

    @Test fun `the email is stored sealed and read back`() {
        val index = index()
        assertNull(index.email())
        assertTrue(index.connect("someone@example.com"))
        assertEquals("someone@example.com", index.email())
        val raw = store.value!!
        assertFalse("the email is not in the clear", raw.contains("someone"))
        assertFalse(String(android.util.Base64.decode(raw, android.util.Base64.NO_WRAP), Charsets.ISO_8859_1).contains("someone"))
        assertEquals("a new instance reads the same file", "someone@example.com", index().email())
    }
    @Test fun `the index is bound to its associated data and a changed value reads as empty`() {
        val index = index()
        index.connect("someone@example.com")
        val sealed = android.util.Base64.decode(store.value!!, android.util.Base64.NO_WRAP)
        assertThrows(Exception::class.java) { cipher.decrypt(sealed, "other".toByteArray()) }
        assertNotNull(cipher.decrypt(sealed, GoogleBackupFormat.INDEX_AAD.toByteArray()))
        val flipped = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        store.value = android.util.Base64.encodeToString(flipped, android.util.Base64.NO_WRAP)
        assertNull(index.email()); assertTrue(index.runs().isEmpty())
        store.value = "not base64 at all !!"
        assertNull(index.email())
        // Another phone's or a lost Keystore key reads as empty too.
        index.connect("someone@example.com")
        assertNull(index(AesHistoryCipher { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }).email())
    }
    @Test fun `the run log keeps the last 20 runs and only result codes`() {
        val index = index()
        index.connect("a@b.example")
        repeat(25) { index.recordRun(if (it % 2 == 0) "OK" else "AUTH", bytes = it.toLong(), durationMs = 5) }
        val runs = index.runs()
        assertEquals(BackupIndex.MAX_RUNS, runs.size)
        assertEquals(5L, runs.first().bytes); assertEquals(24L, runs.last().bytes)
        assertEquals(runs.last(), index.lastRun())
        assertTrue(runs.zipWithNext().all { (a, b) -> a.atMillis < b.atMillis })
        for (bad in listOf("", "a", "ok", "has space", "NAME:/secret/path", "X".repeat(30))) assertThrows(IllegalArgumentException::class.java) { index.recordRun(bad) }
        assertEquals(BackupIndex.MAX_RUNS, index.runs().size)
    }
    @Test fun `a new connection starts a fresh record and drops the old run log`() {
        val index = index()
        index.connect("x@y.example")
        index.recordRun("AUTH")
        index.connect("a@b.example")
        assertTrue(index.runs().isEmpty())
        index.recordRun("OK")
        assertEquals("a@b.example", index.email()); assertEquals(listOf("OK"), index.runs().map { it.code })
        index.connect("c@d.example")
        assertTrue("reconnecting forgets the old account's runs", index.runs().isEmpty()); assertEquals("c@d.example", index.email())
        assertThrows(IllegalArgumentException::class.java) { index.connect("") }
        assertThrows(IllegalArgumentException::class.java) { index.connect("x".repeat(321)) }
        assertThrows(IllegalArgumentException::class.java) { index.connect("a@b.example", "") }
    }
    @Test fun `a run cannot be recorded without a record`() {
        val index = index()
        assertFalse(index.recordRun("OK")); assertNull(store.value)
        index.connect("a@b.example"); index.wipe()
        assertFalse(index.recordRun("AUTH")); assertNull(store.value)
    }
    @Test fun `the account name is kept apart from the email shown`() {
        val index = index()
        index.connect("john@gmail.com", "john@googlemail.com")
        assertEquals("john@gmail.com", index.email()); assertEquals("john@googlemail.com", index.account())
        index.connect("only@example.com")
        assertEquals("only@example.com", index.account())
        assertNull(index().also { it.wipe() }.account())
    }
    @Test fun `a cipher held across a wipe is the bug, a cipher asked for each time is the fix`() {
        val keystore = FakeKeystore()
        val stale = keystore.cipher()
        val held = BackupIndex(store, { stale }, { keystore.delete() })
        assertTrue(held.connect("a@b.example"))
        held.wipe()
        assertFalse("a held cipher fails after the key is deleted, and says so instead of throwing", held.connect("a@b.example"))
        assertNull(held.email())
        val fresh = BackupIndex(MemoryStore(), { keystore.cipher() }, { keystore.delete() })
        assertTrue(fresh.connect("a@b.example")); fresh.wipe(); assertEquals(1 + 1, keystore.deletes)
        assertTrue("the key is made again", fresh.connect("a@b.example")); assertEquals("a@b.example", fresh.email())
    }
    @Test fun `the real index asks for a new Keystore cipher every time`() {
        val factory = BackupIndex.KEYSTORE_CIPHER
        assertNotSame("a cipher kept across a wipe would go on using the deleted key", factory(), factory())
        val real = BackupIndex(org.robolectric.RuntimeEnvironment.getApplication())
        val field = BackupIndex::class.java.getDeclaredField("cipherFor").apply { isAccessible = true }
        assertSame("the public constructor uses that factory, not one cached cipher", factory, field.get(real))
    }
    @Test fun `a cipher that throws makes a write return false`() {
        val broken = BackupIndex(store, { object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("no key")
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray = throw java.security.GeneralSecurityException("no key")
        } })
        assertFalse(broken.connect("a@b.example")); assertFalse(broken.recordRun("OK")); assertNull(store.value); assertNull(broken.email())
    }
    @Test fun `wipe forgets everything and deletes the Keystore key`() {
        val index = index()
        index.connect("a@b.example"); index.recordRun("OK")
        assertTrue(index.wipe())
        assertNull(index.email()); assertTrue(index.runs().isEmpty()); assertNull(store.value)
        assertEquals(1, keyDeleted)
        val failing = BackupIndex(store, { cipher }, { throw IllegalStateException("no keystore") })
        assertTrue("a key that cannot be deleted does not stop the wipe", failing.wipe())
    }
}
