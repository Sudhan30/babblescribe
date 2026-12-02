package dev.sudharsana.babbleflow

import android.content.ContentValues
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var meetingDb: MeetingDatabase
    private lateinit var store: MeetingStore
    @Before fun setup() { meetingDb = MeetingDatabase(app, "m-${UUID.randomUUID()}.db"); store = MeetingStore(meetingDb, cipher) }

    private val NONE = emptySet<String>()
    private fun refused(r: MeetingWrite) = (r as? MeetingWrite.Refused)?.reason
    private fun record(note: String = "n1", status: String = MeetingStatus.READY) = MeetingRecord(
        note, status, updatedAt = 5, gaps = listOf(MeetingGap(60_000, 4_000)), speakerCount = 3, pending = MeetingPending("step-2", 1, "timeout"),
        names = mapOf("p1" to mapOf("A" to "Priya", "B" to "Sam")),
        summary = MeetingSummaryRecord("Decisions: ship.", "gpt", "PAIRED_SERVER", "meeting-summary-v1", "p1"),
    )
    private fun pass(id: String = "p1", at: Long = 1) = SpeakerPass(
        id, at, versionId = "v1", mode = PassMode.PHONE_WORDS, speakerStep = SpeakerStepInfo("ON_DEVICE", null, "This phone", "pyannote3-campplus-v1"),
        speechSteps = listOf(SpeechStepRow(0, 3, "Groq", "whisper-large-v3", SpeechStepRow.OK, null, null, 900, 90_000, false)),
        estimatedParts = listOf(2, 5), language = "en", audioMs = 120_000,
        speakers = listOf(SpeakerInfo("A", "speaker_0", 70_000), SpeakerInfo("B", "speaker_1", 50_000), SpeakerInfo("C", "speaker_2", 1_000)),
        segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello everyone."), SpeakerSegment("B", 5_500, 9_000, "Hi, thanks for joining.")),
        moves = listOf(SpeakerMove(1, "A")), merges = mapOf("C" to "B"),
    )
    private fun blob(table: String, note: String, id: String? = null) = meetingDb.readableDatabase.query(
        table, arrayOf("payload"), if (id == null) "note_id=?" else "note_id=? AND id=?", if (id == null) arrayOf(note) else arrayOf(note, id), null, null, null,
    ).use { it.moveToFirst(); it.getBlob(0) }
    private fun insertRaw(table: String, note: String, id: String?, epoch: Long, payload: ByteArray) = meetingDb.writableDatabase.insert(table, null, ContentValues().apply {
        put("note_id", note); if (id != null) put("id", id); put("epoch", epoch); put("created_at", 1); if (table == "meetings") remove("created_at")
        if (table == "meetings") put("updated_at", 1); put("payload", payload)
    })

    // ---- round trips ----
    @Test fun `a meeting record round trips`() {
        store.putMeeting(record(), 0)
        assertEquals(record(), store.getMeeting("n1", 0))
    }
    @Test fun `a minimal record round trips and a replace keeps one row`() {
        val bare = MeetingRecord("n1", MeetingStatus.RECORDED)
        store.putMeeting(bare, 0); assertEquals(bare, store.getMeeting("n1", 0))
        store.putMeeting(bare.copy(status = MeetingStatus.FINDING, updatedAt = 9), 0)
        assertEquals(MeetingStatus.FINDING, store.getMeeting("n1", 0)?.status)
        assertEquals(1L, android.database.DatabaseUtils.queryNumEntries(meetingDb.readableDatabase, "meetings"))
    }
    @Test fun `a pass round trips and passes list oldest first`() {
        store.putPass("n1", pass("p2", 2), 0, NONE); store.putPass("n1", pass("p1", 1), 0, NONE)
        assertEquals(listOf("p1", "p2"), store.listPasses("n1", 0).map { it.id })
        assertEquals(pass("p1", 1), store.getPass("n1", "p1", 0))
        assertNull(store.getPass("n1", "nope", 0)); assertNull(store.getPass("n2", "p1", 0))
    }
    @Test fun `a pass may hold 32 lettered speakers and OTHERS, but no more`() {
        val keys = (0 until 32).map { SpeakerSegments.key(it) } + SpeakerSegments.OTHERS
        val full = SpeakerPass("p1", 1, speakers = keys.map { SpeakerInfo(it, "src-$it", 1) }, segments = keys.mapIndexed { i, k -> SpeakerSegment(k, i * 10L, i * 10L + 5, "t$i") },
            merges = mapOf(SpeakerSegments.OTHERS to "A"))
        store.putPass("n1", full, 0, NONE); assertEquals(full, store.getPass("n1", "p1", 0))
        store.putMeeting(record().copy(names = mapOf("p1" to mapOf(SpeakerSegments.OTHERS to "Other speakers"))), 0)
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", full.copy(id = "p2", speakers = full.speakers + SpeakerInfo("ZZ", "x", 1)), 0, NONE)))
    }
    @Test fun `a pass with no optional parts round trips`() {
        val bare = SpeakerPass("p1", 3)
        store.putPass("n1", bare, 0, NONE); assertEquals(bare, store.getPass("n1", "p1", 0))
    }
    @Test fun `a record and its passes are separate rows, deleted together`() {
        store.putMeeting(record(), 0); store.putPass("n1", pass(), 0, NONE); store.putMeeting(record("n2"), 0); store.putPass("n2", pass(), 0, NONE)
        store.delete("n1")
        assertNull(store.getMeeting("n1", 0)); assertTrue(store.listPasses("n1", 0).isEmpty())
        assertNotNull(store.getMeeting("n2", 0)); assertEquals(1, store.listPasses("n2", 0).size)
    }
    @Test fun `a row of another epoch is invisible`() {
        store.putMeeting(record(), 0); store.putPass("n1", pass(), 0, NONE)
        assertNull(store.getMeeting("n1", 1)); assertTrue(store.listPasses("n1", 1).isEmpty())
    }
    @Test fun `plaintext is not stored`() {
        store.putMeeting(record(), 0); store.putPass("n1", pass(), 0, NONE)
        for (b in listOf(blob("meetings", "n1"), blob("passes", "n1", "p1"))) {
            val text = String(b, Charsets.ISO_8859_1)
            assertFalse(text.contains("Priya")); assertFalse(text.contains("Hello everyone"))
        }
        assertEquals("babblescribe-meetings.db", MeetingDatabase.NAME)
    }

    // ---- AAD separation ----
    @Test fun `a meeting blob opens only under its own note, table and epoch`() {
        store.putMeeting(record(), 3)
        val b = blob("meetings", "n1")
        assertNotNull(cipher.decrypt(b, MeetingStore.aadFor("meetings", "n1", "", 3)))
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("meetings", "n2", "", 3)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("meetings", "n1", "", 4)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("passes", "n1", "", 3)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("meetings", "n1", "p1", 3)) }
    }
    @Test fun `a pass blob opens only under its own note, id, table and epoch`() {
        store.putPass("n1", pass(), 3, NONE)
        val b = blob("passes", "n1", "p1")
        assertNotNull(cipher.decrypt(b, MeetingStore.aadFor("passes", "n1", "p1", 3)))
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("passes", "n2", "p1", 3)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("passes", "n1", "p2", 3)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("passes", "n1", "p1", 4)) }
        assertThrows(Exception::class.java) { cipher.decrypt(b, MeetingStore.aadFor("meetings", "n1", "p1", 3)) }
    }
    @Test fun `no other store's blob opens as a meeting row and the reverse`() {
        val others = listOf(
            "n1:1".toByteArray(), NoteLabels.aadFor("n1", 0), NoteVersions.aadFor("n1", "p1", 0),
        )
        store.putMeeting(record(), 0); store.putPass("n1", pass(), 0, NONE)
        for (b in listOf(blob("meetings", "n1"), blob("passes", "n1", "p1"))) others.forEach { assertThrows(Exception::class.java) { cipher.decrypt(b, it) } }
        val foreign = cipher.encrypt("x".toByteArray(), NoteVersions.aadFor("n1", "p1", 0))
        insertRaw("passes", "n1", "p9", 0, foreign); insertRaw("meetings", "n7", null, 0, foreign)
        assertNull(store.getPass("n1", "p9", 0)); assertNull(store.getMeeting("n7", 0))
    }
    @Test fun `a blob moved to another row does not load`() {
        store.putMeeting(record("n1"), 0); store.putPass("n1", pass("p1"), 0, NONE)
        insertRaw("meetings", "n2", null, 0, blob("meetings", "n1"))
        insertRaw("passes", "n1", "p2", 0, blob("passes", "n1", "p1"))
        assertNull(store.getMeeting("n2", 0)); assertEquals(listOf("p1"), store.listPasses("n1", 0).map { it.id })
    }
    @Test fun `the AAD has the domain tag, NUL separators and no colon`() {
        assertEquals("meetings-v1", MeetingStore.AAD_PREFIX)
        val aad = String(MeetingStore.aadFor("passes", "n1", "p1", 7))
        assertEquals("meetings-v1\u0000passes\u0000n1\u0000p1\u00007", aad); assertFalse(aad.contains(':'))
        assertFalse(MeetingStore.aadFor("passes", "a", "b", 0).contentEquals(MeetingStore.aadFor("passes", "a\u0000b", "", 0)))
    }

    // ---- bounds ----
    @Test fun `a record over 200000 bytes is refused and one under it is kept`() {
        // Three byte characters: the contract's own field limits allow more bytes than MAX_RECORD, so the byte bound is a real second line
        // and a rename or a summary can hit it. (Sizes here come from org.json 20240303 on the JVM, which escapes a few characters differently
        // from Android's org.json; these fixtures use none of them.)
        val names = (0 until 20).associate { "p$it" to (0 until 32).associate { k -> SpeakerSegments.key(k) to "\u0ba4".repeat(100) } }
        val namesOnly = record().copy(names = names, summary = null)
        val big = namesOnly.copy(summary = MeetingSummaryRecord("\u0ba4".repeat(30_000), "m", null, "p", "p1"))
        assertTrue(namesOnly.json().toString().toByteArray().size in 100_000 until MeetingStore.MAX_RECORD)
        assertTrue(big.json().toString().toByteArray().size > MeetingStore.MAX_RECORD)
        assertEquals(MeetingWrite.Saved, store.putMeeting(namesOnly, 0)); assertEquals(namesOnly, store.getMeeting("n1", 0))
        assertEquals(MeetingRefusal.TOO_LARGE, refused(store.putMeeting(big, 0)))
        assertEquals(namesOnly, store.getMeeting("n1", 0))   // the refused write changed nothing
    }
    @Test fun `a pass over 2000000 bytes is refused and one under it is kept`() {
        val speakers = listOf(SpeakerInfo("A", "s0", 1))
        fun withSegments(n: Int) = SpeakerPass("p1", 1, speakers = speakers, segments = List(n) { SpeakerSegment("A", it * 10L, it * 10L + 5, "x".repeat(1_000)) })
        val under = withSegments(1_900)
        assertTrue(under.json().toString().toByteArray().size < MeetingStore.MAX_PASS)
        store.putPass("n1", under, 0, NONE); assertEquals(1_900, store.getPass("n1", "p1", 0)?.segments?.size)
        val over = withSegments(2_100)
        assertTrue(over.json().toString().toByteArray().size > MeetingStore.MAX_PASS)
        assertEquals(MeetingRefusal.TOO_LARGE, refused(store.putPass("n1", over.copy(id = "p2"), 0, NONE)))
        assertEquals(listOf("p1"), store.listPasses("n1", 0).map { it.id })
    }
    @Test fun `a stored blob over 3000000 bytes is ignored`() {
        val pad = String(ByteArray(MeetingStore.MAX_BLOB) { 'a'.code.toByte() })
        val json = pass("fat").json().put("pad", pad).toString().toByteArray()
        val b = cipher.encrypt(json, MeetingStore.aadFor("passes", "n1", "fat", 0)); assertTrue(b.size > MeetingStore.MAX_BLOB)
        insertRaw("passes", "n1", "fat", 0, b)
        assertNotNull(cipher.decrypt(b, MeetingStore.aadFor("passes", "n1", "fat", 0)))
        assertTrue(store.listPasses("n1", 0).isEmpty())
        val rec = record().json().put("pad", pad).toString().toByteArray()
        insertRaw("meetings", "n1", null, 0, cipher.encrypt(rec, MeetingStore.aadFor("meetings", "n1", "", 0)))
        assertNull(store.getMeeting("n1", 0))
    }
    @Test fun `a pass keeps only 10 per note and never evicts a protected one`() {
        (1..10).forEach { store.putPass("n1", pass("p$it", it.toLong()), 0, NONE) }
        store.putPass("n2", pass("q1", 1), 0, NONE)
        store.putPass("n1", pass("p11", 11), 0, setOf("p1"))
        assertEquals(listOf("p1") + (3..11).map { "p$it" }, store.listPasses("n1", 0).map { it.id })
        assertEquals(1, store.listPasses("n2", 0).size)
        store.putPass("n1", pass("old", 0), 0, setOf("p1"))   // oldest by time, but the one just written is never evicted
        assertTrue("old" in store.listPasses("n1", 0).map { it.id }); assertEquals(10, store.listPasses("n1", 0).size)
    }

    // ---- contract ----
    @Test fun `ids are validated`() {
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putMeeting(record("a/b"), 0)))
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putMeeting(record("a\u0000b"), 0)))
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putMeeting(record("x".repeat(101)), 0)))
        listOf("", "has space", "a/b", "x".repeat(65), "dot.id").forEach { assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", pass(it), 0, NONE))) }
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("a/b", pass(), 0, NONE)))
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", pass().copy(versionId = "bad id"), 0, NONE)))
        assertNull(store.getMeeting("a/b", 0)); assertTrue(store.listPasses("a/b", 0).isEmpty())
    }
    @Test fun `put refuses a record that breaks the contract`() {
        val ok = record()
        listOf(
            ok.copy(status = "magic"), ok.copy(updatedAt = -1), ok.copy(speakerCount = 0), ok.copy(speakerCount = 33),
            ok.copy(gaps = listOf(MeetingGap(-1, 1))), ok.copy(gaps = List(1_001) { MeetingGap(1, 1) }),
            ok.copy(pending = MeetingPending("s".repeat(65))), ok.copy(pending = MeetingPending("s", -1)), ok.copy(pending = MeetingPending("s", 1, "f".repeat(1_001))),
            ok.copy(names = mapOf("bad id" to mapOf("A" to "x"))), ok.copy(names = mapOf("p1" to mapOf("a" to "x"))), ok.copy(names = mapOf("p1" to mapOf("A" to " "))),
            ok.copy(names = mapOf("p1" to mapOf("A" to "n".repeat(101)))), ok.copy(names = mapOf("p1" to mapOf("A" to "line\nbreak"))),
            ok.copy(summary = MeetingSummaryRecord(" ", "m", null, "p", "p1")), ok.copy(summary = MeetingSummaryRecord("x".repeat(30_001), "m", null, "p", "p1")),
            ok.copy(summary = MeetingSummaryRecord("x", "m", "PIGEON", "p", "p1")), ok.copy(summary = MeetingSummaryRecord("x", "m", null, "p", "bad id")),
        ).forEach { bad -> assertEquals(bad.toString(), MeetingRefusal.CONTRACT, refused(store.putMeeting(bad, 0))) }
        assertNull(store.getMeeting("n1", 0))
    }
    @Test fun `put refuses a pass that breaks the contract`() {
        val ok = pass()
        val step = SpeechStepRow(0, 0, "p", "m", SpeechStepRow.OK, null, null, 1, 1, false)
        listOf(
            ok.copy(mode = "magic"), ok.copy(createdAt = -1), ok.copy(audioMs = -1), ok.copy(audioMs = 9L * 3_600_000), ok.copy(language = "l".repeat(65)),
            ok.copy(speakerStep = SpeakerStepInfo(route = "PIGEON")), ok.copy(speakerStep = SpeakerStepInfo(provider = "p".repeat(1_001))),
            ok.copy(speechSteps = List(65) { step }), ok.copy(speechSteps = listOf(step.copy(ms = -1))),
            ok.copy(estimatedParts = listOf(-1)), ok.copy(estimatedParts = List(10_001) { 0 }),
            ok.copy(speakers = List(33) { SpeakerInfo("A", "s$it", 1) }), ok.copy(speakers = listOf(SpeakerInfo("a", "s", 1))),
            ok.copy(speakers = listOf(SpeakerInfo("A", "s", 1), SpeakerInfo("A", "t", 1))), ok.copy(speakers = listOf(SpeakerInfo("A", "s", -1))),
            ok.copy(moves = listOf(SpeakerMove(2, "A"))), ok.copy(moves = listOf(SpeakerMove(-1, "A"))), ok.copy(moves = listOf(SpeakerMove(0, "Z"))),
            ok.copy(merges = mapOf("Z" to "A")), ok.copy(merges = mapOf("A" to "A")), ok.copy(merges = mapOf("C" to "B", "B" to "A")),   // chain
            ok.copy(merges = mapOf("A" to "B", "B" to "A")),                                                                           // cycle
        ).forEach { bad -> assertEquals(bad.toString(), MeetingRefusal.CONTRACT, refused(store.putPass("n1", bad, 0, NONE))) }
        assertTrue(store.listPasses("n1", 0).isEmpty())
    }
    @Test fun `each segment rule refuses on its own`() {
        // Moves are cleared: the fixture's move points at segment 1, and a move check that fails first would hide a missing segment check.
        val ok = pass().copy(moves = emptyList(), merges = emptyMap())
        fun seg(k: String = "A", s: Long = 0, e: Long = 1, t: String = "x") = ok.copy(segments = listOf(SpeakerSegment(k, s, e, t)))
        assertEquals(MeetingWrite.Saved, store.putPass("n1", seg(), 0, NONE))
        mapOf(
            "unknown speaker" to seg(k = "Z"), "negative start" to seg(s = -1), "start past 8 h" to seg(s = MeetingValidator.MAX_MS + 1, e = MeetingValidator.MAX_MS + 2),   // the end check catches it too
            
            "ends before it starts" to seg(s = 5, e = 1), "end past 8 h" to seg(e = MeetingValidator.MAX_MS + 1), "blank text" to seg(t = " "),
            "text over 10000" to seg(t = "x".repeat(10_001)),
        ).forEach { (why, bad) -> assertEquals(why, MeetingRefusal.CONTRACT, refused(store.putPass("n1", bad.copy(id = "p2"), 0, NONE))) }
        assertEquals(MeetingWrite.Saved, store.putPass("n1", seg(t = "x".repeat(10_000)).copy(id = "p3"), 0, NONE))
        assertEquals(MeetingWrite.Saved, store.putPass("n1", seg(e = MeetingValidator.MAX_MS).copy(id = "p4"), 0, NONE))
    }
    @Test fun `each move rule refuses on its own`() {
        val ok = pass().copy(merges = emptyMap())
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", ok.copy(moves = listOf(SpeakerMove(2, "A"))), 0, NONE)))
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", ok.copy(moves = listOf(SpeakerMove(0, "Z"))), 0, NONE)))
        assertEquals(MeetingWrite.Saved, store.putPass("n1", ok.copy(moves = listOf(SpeakerMove(1, "C"))), 0, NONE))
    }
    @Test fun `times that were negative before clamping make a pass that stores`() {
        val words = SpeakerAligner.align(listOf(TimedWord("early", -40, 100), TimedWord("later", 200, 400)), listOf(SpeakerTurn("s0", -500, 1000)))
        val built = SpeakerSegments.build(words)
        assertEquals(0L, built.segments.single().startMs)
        val p = SpeakerPass("p1", 1, speakers = built.speakers, segments = built.segments)
        assertEquals(MeetingWrite.Saved, store.putPass("n1", p, 0, NONE)); assertEquals(p, store.getPass("n1", "p1", 0))
    }
    @Test fun `names reject unpaired surrogates, format characters and separators`() {
        fun named(n: String) = record().copy(names = mapOf("p1" to mapOf("A" to n)))
        listOf(
            "Pri\uD800ya", "Pri\uDC00ya", "x\uD800", "\uDC00\uD800",                                       // unpaired surrogates, wrong order
            "a\u202Eb", "a\u202Ab", "a\u202Cb", "a\u2066b", "a\u2069b", "a\u200Eb", "a\u200Bb", "a\uFEFFb",   // bidi controls, zero width, BOM
            "a\u2028b", "a\u2029b", "a\nb", "a\u0000b", "a\u0085b",                                       // separators and controls
            "a\uFFFEb", "\uFFFF", "a\uE000b", "\uF8FF", "a\u0378b", "\uD83F\uDFFE",                             // noncharacters, private use, unassigned
            "\u3164", "\u115F\u1160", "\uFFA0", " \u3164 ", "\u2800", "\u17B4\u17B5\u034F", "",                  // fillers and nothing: shows as blank
            "\uFE0F", "\uFE0E", "\u180B\u180C", "\uDB40\uDD00", " \uFE0F ", " \u20DD ", "\u0301", "\u20DD",                 // only marks: variation selectors, combining marks
            "\u0301abc", "\u20DDx", "\u0BBEx", "\uFE0Fjoe",                                                        // starts with a mark that has no base
            "\u00A0", "\u2007", "\u202F", " \u00A0 ", "\u00A0\u2007\u202F \u3164",                                      // only non-breaking spaces: shows as blank
            "\u3164\u200D\u3164", "\u2800\u200D\u2800", "\u115F\u200C\u1160", "\uFFA0\u200D\uFFA0", "\u3164\u200D".repeat(50) + "\u3164", "\u200D\u200C",   // fillers joined by joiners, joiners alone
            "a\u200D\u3164", "\u3164\u200Db", "a\u200D\u2800",                                                       // a joiner beside a filler joins nothing
            "\u200D", "\u200C", "\u200Dabc", "abc\u200D", "\u200Cabc", "abc\u200C", "a\u200D\u200Db", "a \u200Db", "a\u200D b", "1\u200D2",   // a joiner alone, at an end, after a space or another joiner
        ).forEach { assertEquals(it, MeetingRefusal.CONTRACT, refused(store.putMeeting(named(it), 0))) }
        listOf("Priya", "Sam O'Neil", "\u0baa\u0bbf\u0bb0\u0bbf\u0baf\u0bbe", "\u5c71\u7530 \u592a\u90ce", "Zo\u00eb", "\uD83D\uDE00 Kim", "Mary-Jane",
            "\u0b95\u0bcb\u0b9f\u0bbf", "\u0b95\u0bbe\u0bb5\u0bcd\u0baf\u0bbe", "\u0b9c\u0bc1\u0bb2\u0bc8", "\u0bb8\u0bcd\u0bb0\u0bc0",   // Tamil: base letter then vowel signs and pulli
            "\u0DC1\u0DCA\u200D\u0DBB\u0DD3", "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645", "\u0915\u094D\u200D\u0937",   // Sinhala with ZWJ, Persian with ZWNJ, Devanagari with ZWJ
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67", "\uD83D\uDC69\uD83C\uDFFD\u200D\uD83D\uDCBB", "\u2764\uFE0F\u200D\uD83D\uDD25",   // ZWJ emoji: family, skin tone, selector
            "\u0939\u093f\u0928\u094d\u0926\u0940", "Zoe\u0308", "e\u0301mile", "\uD83D\uDE00\uFE0F Kim",                            // Hindi, a base with a combining mark, an emoji with a selector
        ).forEach {
            assertEquals(it, MeetingWrite.Saved, store.putMeeting(named(it), 0)); assertEquals(it, store.getMeeting("n1", 0)?.names?.get("p1")?.get("A"))
        }
    }
    @Test fun `secure_delete is on, and onConfigure is what turns it on`() {
        assertEquals(1, meetingDb.readableDatabase.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst(); it.getInt(0) })
        // Robolectric's SQLite may default to ON, so also prove the helper sets it: switch it off on a scratch database, then configure.
        val scratch = android.database.sqlite.SQLiteDatabase.create(null)
        scratch.rawQuery("PRAGMA secure_delete=OFF", null).use { it.moveToFirst() }
        assertEquals(0, scratch.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst(); it.getInt(0) })
        meetingDb.onConfigure(scratch)
        assertEquals(1, scratch.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst(); it.getInt(0) })
        scratch.close()
    }
    @Test fun `getPass reads only the requested row`() {
        store.putPass("n1", pass("p1", 1), 0, NONE); store.putPass("n1", pass("p2", 2), 0, NONE)
        // A second row that would not decrypt cannot break a read of the first, because the other row is never opened.
        insertRaw("passes", "n1", "p3", 0, "garbage-that-is-long-enough-to-pass-a-length-check".toByteArray())
        assertEquals("p1", store.getPass("n1", "p1", 0)?.id); assertNull(store.getPass("n1", "p3", 0)); assertNull(store.getPass("n1", "bad id", 0))
        assertEquals(listOf("p1", "p2"), store.listPasses("n1", 0).map { it.id })
        var decrypts = 0
        val counting = MeetingStore(meetingDb, object : HistoryCipher {
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = cipher.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = cipher.decrypt(bytes, aad).also { decrypts++ }
        })
        assertEquals("p2", counting.getPass("n1", "p2", 0)?.id); assertEquals(1, decrypts)
    }
    @Test fun `a stored row that breaks the contract is left out on read`() {
        val bad = pass("bad").json().put("mode", "magic").toString().toByteArray()
        insertRaw("passes", "n1", "bad", 0, cipher.encrypt(bad, MeetingStore.aadFor("passes", "n1", "bad", 0)))
        store.putPass("n1", pass("good"), 0, NONE)
        assertEquals(listOf("good"), store.listPasses("n1", 0).map { it.id })
        val lenient = "{'v':1}".toByteArray()   // org.json accepts single quotes; the strict guard must not
        insertRaw("meetings", "n3", null, 0, cipher.encrypt(lenient, MeetingStore.aadFor("meetings", "n3", "", 0)))
        assertNull(store.getMeeting("n3", 0))
    }
    @Test fun `a record that is valid JSON of the wrong version is left out`() {
        val wrong = record().json().put("v", 2).toString().toByteArray()
        insertRaw("meetings", "n1", null, 0, cipher.encrypt(wrong, MeetingStore.aadFor("meetings", "n1", "", 0)))
        assertNull(store.getMeeting("n1", 0))
        assertNull(MeetingValidator.record("n1", JSONObject("{}")))
    }

    @Test fun `noteIds lists the meeting rows of one epoch from the plain column`() {
        store.putMeeting(record("a"), epoch = 1); store.putMeeting(record("b"), epoch = 1); store.putMeeting(record("c"), epoch = 2)
        assertEquals(setOf("a", "b"), store.noteIds(1).toSet())
        assertEquals(listOf("c"), store.noteIds(2))
        assertTrue(store.noteIds(3).isEmpty())
    }

    // ---- sweep ----
    @Test fun `sweep keeps a row whose note exists or whose recording exists, and drops the rest`() {
        listOf("withNote", "withRecording", "orphan").forEach { store.putMeeting(record(it), 0); store.putPass(it, pass(), 0, NONE) }
        val removed = store.sweep(existingNoteIds = setOf("withNote"), existingRecordingIds = setOf("withRecording"), epoch = 0)
        assertEquals(2, removed)
        assertNotNull(store.getMeeting("withNote", 0)); assertNotNull(store.getMeeting("withRecording", 0)); assertNull(store.getMeeting("orphan", 0))
        assertEquals(1, store.listPasses("withRecording", 0).size); assertTrue(store.listPasses("orphan", 0).isEmpty())
    }
    @Test fun `sweep keeps a record that has a recording but no note yet`() {
        store.putMeeting(record("rec1", MeetingStatus.RECORDING), 0)
        assertEquals(0, store.sweep(emptySet(), setOf("rec1"), 0)); assertNotNull(store.getMeeting("rec1", 0))
        assertEquals(1, store.sweep(emptySet(), emptySet(), 0)); assertNull(store.getMeeting("rec1", 0))
    }
    @Test fun `sweep drops rows of another epoch even when the note exists`() {
        store.putMeeting(record(), 0); store.putPass("n1", pass(), 0, NONE)
        assertEquals(2, store.sweep(setOf("n1"), emptySet(), 1))
        assertNull(store.getMeeting("n1", 0)); assertTrue(store.listPasses("n1", 0).isEmpty())
    }
    @Test fun `wipe starts a fresh empty store`() {
        store.putMeeting(record(), 0); store.wipe()
        assertNull(store.getMeeting("n1", 0)); store.putMeeting(record(), 0); assertNotNull(store.getMeeting("n1", 0))
    }

    // ---- what the speaker view builds must be storable ----
    @Test fun `overlapping words count once in talk time and never pass 8 hours`() {
        val word = { TimedWord("x", 1_000, 5_000, "a") }
        val built = SpeakerSegments.build(List(1_000) { word() })
        assertEquals(4_000L, built.speakers.single().talkMs)
        val huge = SpeakerSegments.build(List(1_000) { TimedWord("x", 0, Long.MAX_VALUE, "a") })
        assertEquals(MeetingValidator.MAX_MS, huge.speakers.single().talkMs)
        assertEquals(MeetingWrite.Saved, store.putPass("n1", SpeakerPass("p1", 1, speakers = huge.speakers, segments = huge.segments), 0, NONE))
        val two = SpeakerSegments.build(listOf(TimedWord("a", 0, 100, "s"), TimedWord("b", 50, 200, "s"), TimedWord("c", 500, 600, "s")))
        assertEquals(300L, two.speakers.single().talkMs)   // [0,200] and [500,600]
        // a span nested inside an earlier one must not shorten it
        val nested = SpeakerSegments.build(listOf(TimedWord("a", 0, 200, "s"), TimedWord("b", 50, 100, "s")))
        assertEquals(200L, nested.speakers.single().talkMs)
    }
    @Test fun `one item over 10000 characters is split at spaces, never inside a surrogate pair`() {
        val words = "lorem ".repeat(5_000).trim()   // 29,999 characters
        val built = SpeakerSegments.build(listOf(TimedWord(words, 0, 30_000, "a")))
        assertTrue(built.segments.size >= 3); assertTrue(built.segments.all { it.text.length <= MeetingValidator.MAX_SEGMENT_TEXT })
        assertTrue(built.segments.all { !it.text.startsWith(" ") && !it.text.endsWith(" ") && it.text.endsWith("lorem") })   // cut at spaces
        assertEquals(words.replace(" ", ""), built.segments.joinToString("") { it.text }.replace(" ", ""))
        assertTrue(built.segments.zipWithNext().all { (x, y) -> x.endMs <= y.startMs + 1 && y.startMs >= x.startMs })
        // emoji only: every cut would fall inside a pair if it were not moved
        val emoji = "x" + "\uD83D\uDE00".repeat(12_501)   // 25,003 characters, no spaces; the pairs start at odd indexes, so a cut at 10,000 would split one
        val pieces = SpeakerSegments.build(listOf(TimedWord(emoji, 0, 1_000, "a"))).segments
        assertTrue(pieces.size >= 3); assertEquals(emoji, pieces.joinToString("") { it.text })
        pieces.forEach { p ->
            assertTrue(p.text.length <= MeetingValidator.MAX_SEGMENT_TEXT)
            var i = 0; while (i < p.text.length) { val cp = p.text.codePointAt(i); assertFalse("lone surrogate", Character.isSurrogate(p.text[i]) && !Character.isSupplementaryCodePoint(cp)); i += Character.charCount(cp) }
        }
        assertEquals(MeetingWrite.Saved, store.putPass("n1", SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "a", 1)), segments = pieces), 0, NONE))
    }
    @Test fun `more than 20000 segments are cut off and flagged, and still store`() {
        val words = (0 until 20_005).map { TimedWord("w", it * 10L, it * 10L + 5, if (it % 2 == 0) "a" else "b") }
        val built = SpeakerSegments.build(words)
        assertEquals(MeetingValidator.MAX_SEGMENTS, built.segments.size); assertTrue(built.truncated)
        assertFalse(SpeakerSegments.build(words.take(100)).truncated)
        assertEquals(MeetingWrite.Saved, store.putPass("n1", SpeakerPass("p1", 1, speakers = built.speakers, segments = built.segments), 0, NONE))
    }
    @Test fun `a provider speaker id over 1000 characters becomes a short stable hash`() {
        val long = "x".repeat(5_000); val other = "x".repeat(4_999) + "y"
        val built = SpeakerSegments.build(listOf(TimedWord("a", 0, 10, long), TimedWord("b", 20, 30, other), TimedWord("c", 40, 50, "short"), TimedWord("d", 60, 70, "x".repeat(1_000))))
        val ids = built.speakers.map { it.sourceId }
        assertTrue(ids[0].startsWith("~") && ids[0].length == 17); assertTrue(ids[1].startsWith("~")); assertNotEquals(ids[0], ids[1])
        assertEquals("short", ids[2]); assertEquals("x".repeat(1_000), ids[3])   // 1,000 is the limit itself: kept
        assertEquals(ids[0], SpeakerSegments.build(listOf(TimedWord("a", 0, 10, long))).speakers.single().sourceId)   // stable
        val p = SpeakerPass("p1", 1, speakers = built.speakers, segments = built.segments)
        assertEquals(MeetingWrite.Saved, store.putPass("n1", p, 0, NONE))
        assertEquals(MeetingRefusal.CONTRACT, refused(store.putPass("n1", p.copy(id = "p2", speakers = built.speakers.map { it.copy(sourceId = "z".repeat(1_001)) }), 0, NONE)))
    }
    @Test fun `anything build makes from random words is accepted by putPass`() {
        val random = java.util.Random(5)
        val specials = listOf(Long.MIN_VALUE, -1L, 0L, 1L, MeetingValidator.MAX_MS, MeetingValidator.MAX_MS + 1, Long.MAX_VALUE)
        fun time() = if (random.nextInt(6) == 0) specials[random.nextInt(specials.size)] else random.nextInt(4_000_000).toLong()
        fun text() = when (random.nextInt(8)) {
            0 -> "\uD83D\uDE00".repeat(1 + random.nextInt(40)); 1 -> "x".repeat(1 + random.nextInt(3_000)); 2 -> "  "; 3 -> "\u4eca\u5929".repeat(1 + random.nextInt(5))
            4 -> "y ".repeat(1 + random.nextInt(8_000)); else -> "w${random.nextInt(1_000)}"
        }
        repeat(150) { round ->
            val pool = 1 + random.nextInt(60)
            fun id() = when (random.nextInt(10)) { 0 -> null; 1 -> "long${random.nextInt(pool)}-" + "i".repeat(1_001 + random.nextInt(5_000)); else -> "s${random.nextInt(pool)}" }
            val words = List(random.nextInt(300)) { TimedWord(text(), time(), time(), id()) }
            val built = SpeakerSegments.build(words)
            val result = store.putPass("n1", SpeakerPass("p$round", round.toLong(), speakers = built.speakers, segments = built.segments), 0, setOf())
            assertEquals("round $round", MeetingWrite.Saved, result)
            assertTrue(built.speakers.size <= MeetingValidator.MAX_KEYS)
        }
    }
}
