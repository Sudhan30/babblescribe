package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

/** ADR-010 BW-006: the encrypted snippets file. Written atomically, never mixed up with notes, labels or versions, and never overwritten when unreadable. */
class SnippetStoreTest {
    private lateinit var dir: File
    private lateinit var file: File
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var store: SnippetStore
    private fun s(id: String, trigger: String, expansion: String) = Snippet(id, trigger, expansion, 100, 200)

    @Before fun setup() {
        dir = Files.createTempDirectory("snippets").toFile(); file = File(dir, SnippetStore.FILE_NAME); store = SnippetStore(file, cipher)
    }
    @After fun cleanup() { dir.deleteRecursively() }

    private val sample = SnippetSet("snippet", listOf(
        s("a", "my meeting link", "https://meet.example/abc"), s("b", "வணக்கம்", "நான் வருவேன் 😀\nline two\ttab"), s("c", "home address", "12 Rosewood Lane"),
    ))

    @Test fun `a missing file is an empty set and not an error`() {
        val r = store.load()
        assertFalse(r.unreadable); assertTrue(r.set.items.isEmpty()); assertEquals(SnippetPrefs.DEFAULT_CUE, r.set.cue); assertFalse(file.exists())
    }
    @Test fun `a saved set loads back exactly, in order, with Unicode and line breaks`() {
        store.save(sample)
        val r = store.load()
        assertFalse(r.unreadable); assertEquals(sample, r.set)
    }
    @Test fun `text is kept NFC and otherwise exactly as typed`() {
        store.save(SnippetSet("snippet", listOf(s("a", "café link", "ﬁle ① ＠home é"))))
        val got = store.load().set.items.single()
        assertEquals("café link", got.trigger); assertEquals("ﬁle ① ＠home é", got.expansion)
    }
    @Test fun `the file holds no plain text`() {
        store.save(sample)
        val bytes = file.readBytes()
        listOf("https://meet.example/abc", "my meeting link", "Rosewood", "snippet", "\"items\"").forEach { assertFalse(it, String(bytes, Charsets.ISO_8859_1).contains(it)) }
        assertEquals("a second save produces a different ciphertext", false, bytes.contentEquals(run { store.save(sample); file.readBytes() }))
    }
    @Test fun `saving is atomic and leaves no half written file`() {
        store.save(sample); store.save(SnippetSet("snippet", sample.items.take(1)))
        assertEquals(listOf(SnippetStore.FILE_NAME), dir.list()!!.toList())
        assertEquals(1, store.load().set.items.size)
    }

    // never mixed up with other encrypted blobs

    @Test fun `a snippet blob cannot be opened as a note, a label or a version`() {
        store.save(sample)
        val blob = file.readBytes()
        listOf("id1:1700000000000", "${NoteLabels.AAD_PREFIX}\u0000n1\u00000", NoteVersions.aadFor("n1", "v1", 0).toString(Charsets.UTF_8)).forEach { aad ->
            assertThrows(Exception::class.java) { cipher.decrypt(blob, aad.toByteArray()) }
        }
        assertEquals("the real AAD opens it", true, cipher.decrypt(blob, SnippetStore.AAD).isNotEmpty())
    }
    @Test fun `a note, label or version blob placed as the snippets file loads as unreadable`() {
        val json = String(SnippetStore.encode(sample), Charsets.UTF_8)
        for (aad in listOf("id1:1700000000000".toByteArray(), NoteLabels.aadFor("n1", 0), NoteVersions.aadFor("n1", "v1", 0))) {
            file.writeBytes(cipher.encrypt(json.toByteArray(), aad))
            val r = store.load()
            assertTrue(r.unreadable); assertTrue(r.set.items.isEmpty())
        }
    }
    @Test fun `the AAD is a domain tag followed by a NUL, so it can never equal a note's`() {
        assertEquals("snippets-v1\u0000", String(SnippetStore.AAD)); assertFalse(String(SnippetStore.AAD).contains(":"))
    }

    // a damaged file

    @Test fun `a corrupt file loads empty, says so, and is not overwritten by loading`() {
        store.save(sample)
        val good = file.readBytes()
        val corrupt = good.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        file.writeBytes(corrupt)
        val r = store.load()
        assertTrue(r.unreadable); assertTrue(r.set.items.isEmpty())
        assertArrayEquals("loading never writes", corrupt, file.readBytes())
        store.load(); assertArrayEquals(corrupt, file.readBytes())
        store.save(sample)           // only the user's save replaces it
        assertFalse(store.load().unreadable); assertEquals(sample, store.load().set)
    }
    @Test fun `truncated, empty, garbage and oversized files are unreadable`() {
        store.save(sample)
        val good = file.readBytes()
        for (bytes in listOf(good.copyOf(10), ByteArray(0), ByteArray(400) { 7 }, ByteArray(SnippetRules.FILE_MAX_BYTES + 1000) { 1 })) {
            file.writeBytes(bytes)
            val r = store.load(); assertTrue(r.unreadable); assertTrue(r.set.items.isEmpty()); assertArrayEquals(bytes, file.readBytes())
        }
    }
    @Test fun `a well formed file that breaks a rule is unreadable, not repaired`() {
        fun write(edit: (JSONObject) -> Unit) {
            val j = JSONObject(String(SnippetStore.encode(sample), Charsets.UTF_8)); edit(j)
            file.writeBytes(cipher.encrypt(j.toString().toByteArray(), SnippetStore.AAD))
        }
        val edits = listOf<Pair<String, (JSONObject) -> Unit>>(
            "version 2" to { it.put("v", 2) },
            "duplicate trigger" to { it.getJSONArray("items").getJSONObject(1).put("trigger", "my meeting link") },
            "hidden character" to { it.getJSONArray("items").getJSONObject(0).put("expansion", "a‮b") },
            "bad id" to { it.getJSONArray("items").getJSONObject(0).put("id", "bad id!") },
            "trigger holds the cue" to { it.getJSONArray("items").getJSONObject(0).put("trigger", "send snippet now") },
            "not NFC" to { it.getJSONArray("items").getJSONObject(0).put("trigger", "café link") },
            "negative time" to { it.getJSONArray("items").getJSONObject(0).put("created_at", -1) },
            "missing items" to { it.remove("items") },
            "empty cue" to { it.put("cue", " ") },
        )
        for ((name, edit) in edits) { write(edit); assertTrue(name, store.load().unreadable) }
        write { }; assertFalse(store.load().unreadable)
        write { it.put("items", org.json.JSONArray().apply { repeat(201) { i -> put(JSONObject().put("id", "i$i").put("trigger", "trigger number $i").put("expansion", "x").put("created_at", 1).put("updated_at", 1)) } }) }
        assertTrue("201 items", store.load().unreadable)
    }

    // saving rules

    @Test fun `a save that breaks a rule is refused and leaves the file as it was`() {
        store.save(sample)
        val before = file.readBytes()
        val bad = listOf(
            SnippetSet("snippet", sample.items + s("d", "my meeting link", "dup")),
            SnippetSet("snippet", sample.items + s("d", "send snippet now", "x")),
            SnippetSet("snippet", sample.items + s("d", "fine trigger", "a‮b")),
            SnippetSet("a", sample.items),
            SnippetSet("snippet", (1..201).map { s("i$it", "trigger number $it", "x") }),
        )
        bad.forEach { assertThrows(IllegalArgumentException::class.java) { store.save(it) } }
        assertArrayEquals(before, file.readBytes()); assertEquals(sample, store.load().set)
    }
    @Test fun `the voice command phrase is enforced at save when voice commands are on`() {
        assertThrows(IllegalArgumentException::class.java) { store.save(SnippetSet("snippet", listOf(s("a", "my link", "do babblescribe command now"))), "BabbleScribe Command") }
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "do babblescribe command now"))), null)
    }
    @Test fun `a set over one megabyte is refused with a plain message`() {
        val items = (1..200).map { s("i$it", "trigger number $it", "😀".repeat(1_500)) }
        assertTrue(SnippetRules.encodedSize(SnippetSet("snippet", items)) > SnippetRules.FILE_MAX_BYTES)
        val e = assertThrows(IllegalArgumentException::class.java) { store.save(SnippetSet("snippet", items)) }
        assertEquals("Your snippets are too large", e.message); assertFalse(file.exists())
    }
    @Test fun `two hundred ordinary snippets fit`() {
        val items = (1..200).map { s("i$it", "trigger number $it", "x".repeat(2_000)) }
        store.save(SnippetSet("snippet", items)); assertEquals(200, store.load().set.items.size)
    }

    // settings, not history

    @Test fun `wipe removes the file and a half written one`() {
        store.save(sample); File(dir, SnippetStore.FILE_NAME + ".part").writeBytes(byteArrayOf(1))
        store.wipe(); assertEquals(emptyList<String>(), dir.list()!!.toList()); assertFalse(store.load().unreadable)
    }
    @Test fun `the store is not tied to the history epoch and logs nothing`() {
        val dirSrc = File("src/main/kotlin/dev/sudharsana/babbleflow")
        for (name in listOf("SnippetStore.kt", "SnippetMatcher.kt", "SnippetRules.kt", "Snippet.kt")) {
            val text = File(dirSrc, name).readText()
            assertFalse("$name touches the history epoch", text.contains("history_epoch") || text.contains("TranscriptRepository") || text.contains("clearListeners"))
            assertFalse("$name logs", Regex("android\\.util\\.Log|\\bLog\\.[a-z]\\(|println\\(|Timber").containsMatchIn(text))
            assertFalse("$name uses the clipboard", text.contains("ClipboardManager") || text.contains("setPrimaryClip"))
        }
    }
    @Test fun `the file name is brand neutral`() {
        assertEquals("user-snippets.bin", SnippetStore.FILE_NAME)
    }

    @Test fun `a validly encrypted file past the size limit is unreadable and is not touched`() {
        val big = SnippetSet("snippet", (1..200).map { s("i$it", "trigger number $it", "வ".repeat(4_000)) })
        val plain = SnippetStore.encode(big)
        assertTrue(plain.size > SnippetRules.FILE_MAX_BYTES)
        val blob = cipher.encrypt(plain, SnippetStore.AAD)
        assertTrue(blob.size > SnippetRules.FILE_MAX_BYTES + 28)
        file.writeBytes(blob)
        val r = store.load()
        assertTrue(r.unreadable); assertTrue(r.set.items.isEmpty()); assertArrayEquals(blob, file.readBytes())
        assertThrows(IllegalArgumentException::class.java) { store.save(big) }
    }
    @Test fun `the prepared index is rebuilt only when the file changes, and drops snippets that carry the command phrase`() {
        store.save(sample)
        val first = store.index(null)
        assertSame(first, store.index(null))
        assertNotSame(first, store.index("BabbleScribe Command"))
        store.save(SnippetSet("snippet", sample.items.take(1)))
        assertFalse(first === store.index(null))
        assertTrue(store.index(null).entries.size == 1)
        assertTrue(SnippetStore(File(dir, "missing.bin"), cipher).index(null).isEmpty)
        file.writeBytes(ByteArray(100) { 3 }); store.wipe(); file.writeBytes(ByteArray(100) { 3 })
        assertTrue("an unreadable file is an empty index", store.index(null).isEmpty)
    }
    @Test fun `index returns the same prepared object across takes while the file is unchanged`() {
        store.save(sample)
        val first = store.index(null)
        assertSame(first, store.index(null)); assertSame(first, store.index(null))
        assertNotSame("another command phrase is another index", first, store.index("BabbleScribe Command"))
    }
    @Test fun `a second set of the same byte length is seen by index`() {
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "https://aaa.example/1"))))
        val first = store.index(null)
        val size = file.length()
        store.save(SnippetSet("snippet", listOf(s("a", "my link", "https://bbb.example/2"))))
        assertEquals("same byte length", size, file.length())
        val second = store.index(null)
        assertNotSame(first, second)
        assertEquals("https://bbb.example/2", SnippetMatcher.expand("snippet my link", second).text)
    }
}
