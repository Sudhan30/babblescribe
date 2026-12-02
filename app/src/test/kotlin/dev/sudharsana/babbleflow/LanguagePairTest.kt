package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The pair setting (design language-toggle section 1): the one validity rule, and that every writer reaches [LanguagePair.state]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanguagePairTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val prefs get() = c.appPrefs()
    private val support by lazy { BilingualTestState(c) }

    @Before fun setUp() = support.setUp()
    @After fun tearDown() = support.tearDown()

    private fun write(on: Boolean = true, languages: Set<String> = setOf("en", "ta"), first: String? = null, last: String? = null) {
        prefs.edit().putBoolean(LanguagePair.ON_KEY, on).putStringSet(TranscriptionLanguages.PREF_KEY, languages).apply {
            first?.let { putString(LanguagePair.FIRST_KEY, it) }; last?.let { putString(LanguagePair.LAST_KEY, it) }
        }.commit()
    }

    @Test fun `a valid pair reads in order`() {
        write(first = "ta", last = "en")
        assertEquals(PairState("ta", "en", "en"), LanguagePair.current(c))
        assertEquals(PairState("ta", "en", "en"), LanguagePair.state.value)
    }

    @Test fun `state is null with the flag off even when everything else is set`() {
        write(first = "en")
        BilingualFlags.feature = false
        assertNull(LanguagePair.current(c))
        LanguagePair.refresh()
        assertNull(LanguagePair.state.value)
    }

    @Test fun `state is null with the switch off, one code, three codes or a code that is not known`() {
        write(on = false); assertNull(LanguagePair.current(c))
        write(languages = setOf("en")); assertNull(LanguagePair.current(c))
        write(languages = setOf("en", "ta", "es")); assertNull(LanguagePair.current(c))
        write(languages = setOf("en", "zz")); assertNull(LanguagePair.current(c))
        write(languages = emptySet()); assertNull(LanguagePair.current(c))
        assertNull(LanguagePair.state.value)
    }

    @Test fun `an order that names neither language falls back to the display name order`() {
        write(languages = setOf("ta", "en"), first = "fr")
        assertEquals("en", LanguagePair.current(c)!!.first)
        assertEquals("ta", LanguagePair.current(c)!!.second)
        write(languages = setOf("ta", "en"))
        assertEquals("en", LanguagePair.current(c)!!.first)
    }

    @Test fun `last falls back to Language 1 when it is missing or not one of the two`() {
        write(first = "ta"); assertEquals("ta", LanguagePair.current(c)!!.last)
        write(first = "ta", last = "fr"); assertEquals("ta", LanguagePair.current(c)!!.last)
        write(first = "ta", last = "en"); assertEquals("en", LanguagePair.current(c)!!.last)
    }

    @Test fun `a write by another writer updates state`() {
        assertNull(LanguagePair.state.value)
        write(first = "en")
        assertEquals("en", LanguagePair.state.value!!.first)
        // The Dictation languages dialog writes the set on its own: a third language ends the pair.
        prefs.edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("en", "ta", "es")).commit()
        assertNull(LanguagePair.state.value)
        // A restore writes the switch and the order.
        prefs.edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf("es", "fr")).putString(LanguagePair.FIRST_KEY, "fr").commit()
        assertEquals(PairState("fr", "es", "fr"), LanguagePair.state.value)
    }

    @Test fun `setPair writes the set, the order and the switch together and refuses the same code twice`() {
        prefs.edit().putBoolean(LanguagePair.ON_KEY, false).commit()
        assertFalse(LanguagePair.setPair(c, "en", "en"))
        assertFalse(LanguagePair.setPair(c, "en", "zz"))
        assertFalse(prefs.getBoolean(LanguagePair.ON_KEY, false))
        assertTrue(LanguagePair.setPair(c, "ta", "en"))
        assertEquals(setOf("ta", "en"), prefs.getStringSet(TranscriptionLanguages.PREF_KEY, null))
        assertEquals("ta", prefs.getString(LanguagePair.FIRST_KEY, null))
        assertEquals(PairState("ta", "en", "ta"), LanguagePair.state.value)
    }

    @Test fun `setOn, setFirst and remember change one value each`() {
        LanguagePair.setPair(c, "en", "ta")
        LanguagePair.setFirst(c, "ta"); assertEquals("ta", LanguagePair.state.value!!.first)
        LanguagePair.remember(c, "en"); assertEquals("en", LanguagePair.state.value!!.last)
        LanguagePair.remember(c, "xx"); assertEquals("en", LanguagePair.state.value!!.last)
        LanguagePair.setOn(c, false); assertNull(LanguagePair.state.value)
        // Switching off repairs nothing: the stored values stay for the next time.
        assertEquals("en", prefs.getString(LanguagePair.LAST_KEY, null))
        assertEquals(setOf("en", "ta"), prefs.getStringSet(TranscriptionLanguages.PREF_KEY, null))
    }
}
