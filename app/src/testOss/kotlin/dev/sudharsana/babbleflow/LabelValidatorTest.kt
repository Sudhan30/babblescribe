package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LabelValidatorTest {
    @Test fun `good topics pass and are cleaned`() {
        assertEquals("sprint planning",LabelValidator.topic("  sprint   planning "))
        assertEquals("BabbleScribe app",LabelValidator.topic("BabbleScribe app"))
        assertEquals("R&D budget",LabelValidator.topic("R&D budget"))
        assertEquals("kid's school",LabelValidator.topic("kid's school"))
        assertEquals("பள்ளி கட்டணம்",LabelValidator.topic("பள்ளி கட்டணம்"))
        assertNotNull(LabelValidator.topic("e\u0301e\u0302"));assertNotNull(LabelValidator.topic("\u0B95\u0BCD\u0BB7 \u0B95\u0BCA"))
        assertEquals("fi",LabelValidator.topic("ﬁ"))               // NFKC folds the ligature
    }
    @Test fun `bad topics are dropped not repaired`() {
        listOf(
            null,"","a","x".repeat(41),"one two three four five","see https://evil.example","www site","visit ftp now","mail me@x","a.b",
            "bidi‮evil","zero​width","tab\tbed","line\nbreak","control\u0007","emoji 🙂","slash/path","<b>bold</b>","drop;table",
            "ab\u034Fc","ab\uFE0Fc","ab\uFE00","a\u0301\u0302\u0303\u0304b","\u0301ab","7\u0301a","ab\u180Bc","ab\u3164c","\u0B95\u0BCD\u0301\u0301\u0301",
            "the","my our","note","Привет world",   // Cyrillic is outside Latin and Tamil
        ).forEach {assertNull("should reject '${it}'",LabelValidator.topic(it))}
    }
    @Test fun `fixed sets for area tone and register`() {
        assertEquals("work",LabelValidator.area("work"));assertEquals("other",LabelValidator.area("crime"));assertEquals("other",LabelValidator.area(null))
        LabelSets.TONES.forEach {assertEquals(it,LabelValidator.tone(it))}
        assertEquals(listOf("neutral","calm","upbeat","urgent","frustrated"),LabelSets.TONES)
        assertEquals(listOf("casual","neutral","formal"),LabelSets.REGISTERS)
        assertNull(LabelValidator.tone("angry"));assertNull(LabelValidator.tone("sad"));assertNull(LabelValidator.register("rude"))
        assertEquals(16,LabelSets.AREAS.size)
    }
    @Test fun `themes keep at most three valid ones`() {
        val out=LabelValidator.themes(listOf("work" to "x","nonsense" to "budget plan","home" to "http://x","money" to "tax","family" to "birthday","food" to "dinner"))
        assertEquals(listOf(LabelTheme("other","budget plan"),LabelTheme("money","tax"),LabelTheme("family","birthday")),out)
    }
    private fun payload(edit:JSONObject.()->Unit={}):JSONObject {
        val l=NoteLabel("n1",NoteLabels.hash("text"),model="m",host="h",themes=listOf(LabelTheme("work","sprint planning")),tone="calm",register="formal",labelledAt=5)
        return l.json().apply(edit)
    }
    @Test fun `stored payload is rebuilt or rejected`() {
        assertNotNull(LabelValidator.payload("n1",payload()))
        assertNull(LabelValidator.payload("n1",payload {put("v",2)}))
        assertNull(LabelValidator.payload("n1",payload {put("text_sha256","abc")}))
        assertNull(LabelValidator.payload("n1",payload {put("route","carrier pigeon")}))
        assertNull(LabelValidator.payload("n1",payload {put("tone","furious")}))
        assertNull(LabelValidator.payload("n1",payload {put("register","rude")}))
        assertNull(LabelValidator.payload("n1",payload {put("status","maybe")}))
        assertNull(LabelValidator.payload("n1",payload {put("themes",org.json.JSONArray().put(JSONObject().put("area","work").put("topic","see http://x")))}))
        assertNull(LabelValidator.payload("n1",payload {put("themes",org.json.JSONArray().put(JSONObject().put("area","spy").put("topic","fine topic")))}))
        assertNull(LabelValidator.payload("n1",payload {put("themes",org.json.JSONArray().apply {repeat(4) {put(JSONObject().put("area","work").put("topic","fine topic"))}})}))
        assertEquals(null,LabelValidator.payload("n1",payload {put("tone",JSONObject.NULL)})!!.tone)
    }
}
