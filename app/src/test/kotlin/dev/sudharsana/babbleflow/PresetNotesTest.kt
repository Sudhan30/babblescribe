package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The note under each connection preset reads in the phone's language; the stored English note and the frozen title are untouched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PresetNotesTest {
    private val c get() = RuntimeEnvironment.getApplication()

    @Test fun `every preset that has a note has a resource for it`() {
        val missing = CONNECTION_PRESETS.filter { it.note.isNotBlank() && PresetNotes.resource(it.title) == null }.map { it.title }
        assertTrue("These presets show English only: $missing", missing.isEmpty())
        assertTrue(PresetNotes.titles.all { title -> CONNECTION_PRESETS.any { it.title == title } })
    }

    @Test fun `in English each note is exactly the stored note`() {
        CONNECTION_PRESETS.filter { it.note.isNotBlank() }.forEach { assertEquals(it.title, it.note, PresetNotes.text(c, it)) }
    }

    @Test @Config(qualifiers = "es") fun `in Spanish every note differs from the English one`() {
        CONNECTION_PRESETS.filter { it.note.isNotBlank() }.forEach { assertNotEquals(it.title, it.note, PresetNotes.text(c, it)) }
        assertTrue(PresetNotes.text(c, CONNECTION_PRESETS.first { it.title == "ElevenLabs" }).contains("20%"))
    }
}
