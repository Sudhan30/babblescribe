package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class KeyCleanerTest {
    private fun preset(title: String) = CONNECTION_PRESETS.first { it.title == title }

    @Test fun `clean removes spaces, line breaks, quotes and a leading Bearer`() {
        assertEquals("gsk_abc123", KeyCleaner.clean("  gsk_abc123\n"))
        assertEquals("gsk_abc123", KeyCleaner.clean("gsk_abc\n123"))
        assertEquals("gsk_abc123", KeyCleaner.clean("\"gsk_abc123\""))
        assertEquals("gsk_abc123", KeyCleaner.clean("'gsk_abc123'"))
        assertEquals("gsk_abc123", KeyCleaner.clean("“gsk_abc123”"))
        assertEquals("gsk_abc123", KeyCleaner.clean("Bearer gsk_abc123"))
        assertEquals("gsk_abc123", KeyCleaner.clean("bearer\tgsk_abc123"))
        assertEquals("gsk_abc123", KeyCleaner.clean("\"Bearer gsk_abc123\"\n"))
        assertEquals("gsk_abc", KeyCleaner.clean("gsk_ab c"))
        assertEquals("gsk_abc", KeyCleaner.clean("gsk_ab​c"))
    }

    @Test fun `clean leaves a key that merely starts with the letters bearer`() {
        assertEquals("bearerkey123", KeyCleaner.clean("bearerkey123"))
        assertEquals("Bearer", KeyCleaner.clean("Bearer"))
    }

    @Test fun `clean of blank text is empty`() {
        assertEquals("", KeyCleaner.clean(""))
        assertEquals("", KeyCleaner.clean(" \n\t "))
    }

    @Test fun `the masked preview shows the first 6 and last 4 and never the middle`() {
        val key = "sk-or-v1-MIDDLEPARTSECRET0123456789a1f3"
        val preview = KeyCleaner.maskedPreview(key)
        assertEquals("sk-or-…a1f3", preview)
        assertFalse(preview.contains("MIDDLE"))
        assertFalse(preview.contains("SECRET"))
    }

    @Test fun `the masked preview never shows more than 10 characters of the key`() {
        for (length in 1..80) {
            val key = (0 until length).map { ('a' + it % 26) }.joinToString("")
            val shown = KeyCleaner.maskedPreview(key).replace("…", "")
            assertTrue("length $length shows ${shown.length}", shown.length <= KeyCleaner.PREVIEW_MAX)
        }
    }

    @Test fun `a short key shows almost nothing and blank shows nothing`() {
        assertEquals("ab…", KeyCleaner.maskedPreview("abcdef"))
        assertEquals("", KeyCleaner.maskedPreview("   "))
        assertEquals("", KeyCleaner.maskedPreview(""))
    }

    @Test fun `a key that fits the preset matches`() {
        assertEquals(ShapeVerdict.Matches, KeyCleaner.shapeVerdict(preset("Groq"), "gsk_abc123"))
        assertEquals(ShapeVerdict.Matches, KeyCleaner.shapeVerdict(preset("OpenRouter"), "sk-or-v1-abc"))
        assertEquals(ShapeVerdict.Matches, KeyCleaner.shapeVerdict(preset("Anthropic / Claude"), "sk-ant-api03-abc"))
        assertEquals(ShapeVerdict.Matches, KeyCleaner.shapeVerdict(preset("Google Gemini"), "AIzaSyABC"))
    }

    @Test fun `an OpenRouter key in the Groq editor looks like an OpenRouter key`() {
        val verdict = KeyCleaner.shapeVerdict(preset("Groq"), "sk-or-v1-abc")
        assertTrue(verdict is ShapeVerdict.LooksLike)
        assertEquals("OpenRouter", (verdict as ShapeVerdict.LooksLike).other.title)
    }

    @Test fun `a key of no known shape in a preset with a shape does not match`() {
        assertEquals(ShapeVerdict.DoesNotMatch, KeyCleaner.shapeVerdict(preset("Groq"), "my password is hunter2"))
    }

    @Test fun `a preset with no shape never warns`() {
        assertEquals(ShapeVerdict.Unknown, KeyCleaner.shapeVerdict(preset("Deepgram"), "anything"))
        assertEquals(ShapeVerdict.Unknown, KeyCleaner.shapeVerdict(null, "gsk_abc"))
    }
}
