package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** The inbox hands a selected key to the editor once and keeps nothing afterwards. */
class GuidedKeyInboxTest {
    @Before @After fun empty() = GuidedKeyInbox.clear()

    @Test fun `take returns the text once and then nothing`() {
        GuidedKeyInbox.put("abc")
        assertEquals("abc", GuidedKeyInbox.take())
        assertNull(GuidedKeyInbox.take())
        assertNull(GuidedKeyInbox.pending.value)
    }

    @Test fun `a newer selection replaces an older one`() {
        GuidedKeyInbox.put("one")
        GuidedKeyInbox.put("two")
        assertEquals("two", GuidedKeyInbox.take())
    }

    @Test fun `clear drops what waits`() {
        GuidedKeyInbox.put("abc")
        GuidedKeyInbox.clear()
        assertNull(GuidedKeyInbox.take())
    }
}
