package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The undo of a guided confirm: it puts the old key slot back as stored, and never leaves an old key beside a new address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionDiscardTest {
    private val c: Context = ApplicationProvider.getApplicationContext()
    private val old = Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://old.example.org/v1", allowNoKey = false)
    private val new = Connection(PAIRED_SERVER_ID, "My GPU server", ConnectionKind.PAIRED, "https://new.example.org/v1", allowNoKey = false)

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        Connections.save(c, old, "tok-old")
    }

    @After fun tearDown() { FakeAndroidKeyStore.remove() }

    @Test fun `an old key the Keystore cannot read is put back as stored, not mistaken for an empty slot`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        FakeAndroidKeyStore.failGetKey = { true }
        // The tap writes the new record (the old key is cleared first because the address moved), then its key write fails.
        assertThrows(Exception::class.java) { Connections.save(c, new, "tok-new") }
        assertEquals(true, Connections.discard(c, new, "tok-new", before = old, beforeSlot = slot))
        FakeAndroidKeyStore.failGetKey = null
        assertEquals("https://old.example.org/v1", Connections.get(c, PAIRED_SERVER_ID)?.baseUrl)
        assertEquals("tok-old", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
    }

    @Test fun `a refused record commit leaves no old key beside the new address`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        Connections.save(c, new, "tok-new")
        val flaky = FlakyPrefsContext(c) { it == Prefs.FILE }
        assertThrows(IllegalStateException::class.java) { Connections.discard(flaky, new, "tok-new", before = old, beforeSlot = slot) }
        // The record may still read as the new address, so the slot must be empty: no old key beside it.
        assertNull(SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID).raw)
    }

    @Test fun `a slot that still holds the old text is left alone`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        val sameOrigin = old.copy(name = "Renamed")
        Connections.rename(c, PAIRED_SERVER_ID, "Renamed")
        assertEquals(true, Connections.discard(c, sameOrigin, "tok-new", before = old, beforeSlot = slot))
        assertEquals(slot.raw, SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID).raw)
        assertEquals("My GPU server", Connections.get(c, PAIRED_SERVER_ID)?.name)
    }

    // The first key clear of an address change was refused: the old record is still stored, the running app lost the old key.
    private fun loseKeyKeepOldRecord() { SecureKeyStorage.restoreProfileSlot(c, PAIRED_SERVER_ID, SecureKeyStorage.KeySlot(null)) }

    @Test fun `an old record stored with a lost key gets the old key back`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        loseKeyKeepOldRecord()
        assertEquals(true, Connections.discard(c, new, "tok-new", before = old, beforeSlot = slot))
        assertEquals("https://old.example.org/v1", Connections.get(c, PAIRED_SERVER_ID)?.baseUrl)
        assertEquals("tok-old", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
    }

    @Test fun `a key somebody else wrote is left alone`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        loseKeyKeepOldRecord()
        SecureKeyStorage.saveProfileApiKey(c, PAIRED_SERVER_ID, "tok-foreign")
        assertEquals(false, Connections.discard(c, new, "tok-new", before = old, beforeSlot = slot))
        assertEquals("tok-foreign", SecureKeyStorage.profileApiKey(c, PAIRED_SERVER_ID))
    }

    @Test fun `the repair never puts the old key beside a record that is not the old one`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        Connections.save(c, new, "tok-new") // the record moved on
        loseKeyKeepOldRecord()
        val other = new.copy(baseUrl = "https://third.example.org/v1")
        assertEquals(false, Connections.discard(c, other, "tok-x", before = old, beforeSlot = slot))
        assertNull(SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID).raw)
    }

    @Test fun `a refused key restore during the repair throws`() {
        val slot = SecureKeyStorage.profileSlot(c, PAIRED_SERVER_ID)
        loseKeyKeepOldRecord()
        val flaky = FlakyPrefsContext(c) { it != Prefs.FILE }
        assertThrows(IllegalStateException::class.java) { Connections.discard(flaky, new, "tok-new", before = old, beforeSlot = slot) }
    }
}

class KeySlotTextTest {
    @org.junit.Test fun `a key slot never shows the stored text`() {
        val slot = SecureKeyStorage.KeySlot("ENCRYPTED-SECRET-TEXT")
        org.junit.Assert.assertFalse(slot.toString().contains("SECRET"))
        org.junit.Assert.assertFalse("$slot".contains("ENCRYPTED"))
    }
}
