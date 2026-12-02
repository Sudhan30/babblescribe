package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class LabelPackingTest {
    private fun entry(text:String,at:Long)=TranscriptEntry(id="e$at",createdAt=at,text=text)
    private fun item(text:String,at:Long)=LabelPacking.item(entry(text,at))
    private fun words(n:Int)=(1..n).joinToString(" ") {"w$it"}

    @Test fun `notes under fifteen words are not eligible`() {
        assertFalse(LabelPacking.eligible(entry(words(14),1)));assertTrue(LabelPacking.eligible(entry(words(15),1)))
        assertFalse(LabelPacking.eligible(entry("… ! 🪷",1)))
    }
    @Test fun `short notes pack eight to a request in creation order`() {
        val items=(10 downTo 1).map {item(words(20),it.toLong())}
        val packs=LabelPacking.pack(items)
        assertEquals(listOf(8,2),packs.map {it.size})
        assertEquals((1L..10L).toList(),packs.flatten().map {it.entry.createdAt})
    }
    @Test fun `a request stops at four thousand characters`() {
        val text=(1..30).joinToString(" ") {"x".repeat(40)}      // about 1,230 characters
        val packs=LabelPacking.pack((1..9).map {item(text,it.toLong())})
        assertTrue(packs.all {p->p.sumOf {it.text.length}<=LabelPacking.PACK_CHARS});assertEquals(9,packs.sumOf {it.size});assertTrue(packs.size>=3)
    }
    @Test fun `a long note goes alone and keeps its place in order`() {
        val long="a ".repeat(900)       // 1,800 characters
        val packs=LabelPacking.pack(listOf(item(words(20),1),item(words(20),2),item(long,3),item(words(20),4)))
        assertEquals(listOf(2,1,1),packs.map {it.size});assertEquals(3L,packs[1].single().entry.createdAt)
    }
    @Test fun `a very long note is cut at a word boundary and flagged`() {
        val text=(1..2000).joinToString(" ") {"word$it"}
        val i=LabelPacking.item(entry(text,1))
        assertTrue(i.truncated);assertTrue(i.text.length<=LabelPacking.CUT_CHARS);assertTrue(i.text.length>LabelPacking.CUT_CHARS-12)
        assertTrue(text.startsWith(i.text));assertEquals(' ',text[i.text.length])
        assertFalse(LabelPacking.item(entry(words(20),1)).truncated)
    }
    @Test fun `a cut never splits a surrogate pair`() {
        val text="😀".repeat(4000)
        val i=LabelPacking.item(entry(text,1));assertTrue(i.truncated);assertFalse(Character.isHighSurrogate(i.text.last()))
    }
    @Test fun `format characters are stripped except the joiners Tamil needs`() {
        assertEquals("abc\u200Cd\u200De",LabelPacking.sendable("a\u200Bb\u202Ec\u200Cd\u200De\uFEFF"))
        assertEquals("plain text",LabelPacking.sendable("plain text"))
        val i=LabelPacking.item(entry("x\u200B ${words(20)}",1));assertFalse(i.text.contains('\u200B'));assertEquals("x\u200B ${words(20)}",i.entry.text)
    }
    @Test fun `line endings are normalised to newlines`() {
        assertEquals("a\nb\nc\n\nd",LabelPacking.sendable("a\r\nb\rc\n\r\nd"))
    }
    @Test fun `language hint comes from the note`() {
        assertEquals("ta",LabelPacking.language(TranscriptEntry(text="x",languages=setOf("ta","en"))))
        assertEquals("en",LabelPacking.language(TranscriptEntry(text="x",languages=setOf("en"))))
        assertEquals("auto",LabelPacking.language(TranscriptEntry(text="x",languages=setOf("latin"))))
    }
    @Test fun `pending skips current labels and takes the newest within the bounds`() {
        val notes=(1..5).map {entry(words(20),it.toLong())}
        val done=NoteLabel(notes[0].id,NoteLabels.hash(notes[0].text))
        val stale=NoteLabel(notes[1].id,NoteLabels.hash("older words"))
        val oldPrompt=NoteLabel(notes[2].id,NoteLabels.hash(notes[2].text),promptVersion="themes-tone-v0")
        val pending=LabelPacking.pending(notes,listOf(done,stale,oldPrompt).associateBy {it.noteId})
        assertEquals(listOf(5L,4L,3L,2L),pending.map {it.createdAt})
        assertEquals(400,LabelPacking.pending((1..450).map {entry(words(15),it.toLong())},emptyMap()).size)
    }
    @Test fun `provenance line names the route and counts`() {
        val l=(1..3).map {NoteLabel("n$it","0".repeat(64),route="server",labelledAt=1_761_600_000_000L)}
        val text=labelProvenance(l,5,java.time.ZoneId.of("UTC"))
        assertTrue(text,text.startsWith("Read 3 of 5 notes · 3 on your server · "));assertEquals("",labelProvenance(emptyList(),5))
    }
}
