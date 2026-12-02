package dev.sudharsana.babbleflow

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneWordTimesTest {
    private val M = "▁"
    private fun group(tokens: List<String>, starts: FloatArray, text: String, durations: FloatArray = FloatArray(0), chunkMs: Long = 30_000) =
        TokenWords.group(tokens, starts, durations, text, chunkMs)

    // ---- tokens to words ----
    @Test fun `tokens with durations give words that last as long as their tokens`() {
        val words = group(listOf("${M}Hello", "${M}world"), floatArrayOf(0.1f, 0.6f), "Hello world", floatArrayOf(0.4f, 0.3f))
        assertEquals(listOf(TimedWord("Hello", 100, 500), TimedWord("world", 600, 900)), words)
    }
    @Test fun `without durations a word lasts until the next, never past a second, and the last one 400 ms`() {
        val words = group(listOf("${M}one", "${M}two", "${M}three"), floatArrayOf(0f, 0.5f, 3.0f), "one two three")!!
        assertEquals(listOf(TimedWord("one", 0, 500), TimedWord("two", 500, 1500), TimedWord("three", 3000, 3400)), words)
    }
    @Test fun `word pieces join and punctuation attaches to the word before it`() {
        val words = group(listOf("${M}trans", "cribe", "${M}this", ","), floatArrayOf(0f, 0.2f, 0.5f, 0.7f), "transcribe this,", FloatArray(4) { 0.1f })!!
        assertEquals(listOf("transcribe", "this,"), words.map { it.text })
        assertEquals(TimedWord("this,", 500, 800), words[1])    // from the first token's start to the last token's end
    }
    @Test fun `a bare marker only opens the word after it`() {
        val words = group(listOf("${M}a", M, "b", "${M}c"), floatArrayOf(0f, 0.1f, 0.2f, 0.3f), "abc")
        assertEquals(listOf("a", "b", "c"), words!!.map { it.text })
    }
    @Test fun `other scripts work, a script with no spaces gives one coarse word`() {
        assertEquals(listOf("வணக்கம்", "hello"), group(listOf("${M}வண", "க்கம்", "${M}hello"), floatArrayOf(0f, 0.2f, 0.6f), "வணக்கம் hello")!!.map { it.text })
        assertEquals(1, group(listOf("你", "好"), floatArrayOf(0f, 0.2f), "你好")!!.size)
    }
    @Test fun `the tokens must spell the text, ignoring spaces, or there are no times`() {
        assertNotNull(group(listOf("${M}Hello", "${M}world"), floatArrayOf(0f, 0.5f), "  Hello   world "))
        assertNull(group(listOf("${M}Hello", "${M}world"), floatArrayOf(0f, 0.5f), "Hello there"))
        assertNull(group(listOf("${M}Hello"), floatArrayOf(0f), "hello"))
    }
    @Test fun `unusable tokens or times give no words`() {
        assertNull(group(emptyList(), FloatArray(0), "x"))
        assertNull("counts differ", group(listOf("${M}a", "${M}b"), floatArrayOf(0f), "ab"))
        assertNull(group(listOf("${M}a"), floatArrayOf(Float.NaN), "a")); assertNull(group(listOf("${M}a"), floatArrayOf(-1f), "a"))
        assertNull("backwards", group(listOf("${M}a", "${M}b"), floatArrayOf(1f, 0.5f), "ab"))
        assertNull(group(listOf("${M}a"), floatArrayOf(0f), "a", floatArrayOf(-1f)))
        assertNull(group(listOf("${M}a"), floatArrayOf(0f), "a", chunkMs = 0))
        val many = List(TokenWords.MAX_TOKENS + 1) { "${M}a" }
        assertNull(group(many, FloatArray(many.size), "a".repeat(many.size)))
    }
    @Test fun `a duration list of the wrong length is ignored`() {
        val words = group(listOf("${M}a", "${M}b"), floatArrayOf(0f, 0.5f), "ab", floatArrayOf(9f))!!
        assertEquals(TimedWord("a", 0, 500), words[0])
    }
    @Test fun `ends are held inside the chunk and before the next word`() {
        val words = group(listOf("${M}a", "${M}b"), floatArrayOf(1f, 1.9f), "ab", floatArrayOf(9f, 9f), chunkMs = 2_000)!!
        assertEquals(listOf(TimedWord("a", 1000, 1900), TimedWord("b", 1900, 2000)), words)
    }
    @Test fun `a token past the end of its chunk means no times at all, never half of them`() {
        assertNull(group(listOf("${M}a", "${M}b", "${M}c"), floatArrayOf(1f, 1.9f, 5f), "abc", floatArrayOf(9f, 9f, 9f), chunkMs = 2_000))
        assertNotNull(group(listOf("${M}a", "${M}b"), floatArrayOf(1f, 2f), "ab", chunkMs = 2_000))   // starting exactly at the end is still inside
    }
    @Test fun `a word longer than a saved part allows means no times`() {
        val long = "x".repeat(TimedSpeechParser.MAX_WORD_CHARS + 1)
        assertNull(group(listOf("${M}$long"), floatArrayOf(0f), long))
        assertNotNull(group(listOf("${M}" + "x".repeat(TimedSpeechParser.MAX_WORD_CHARS)), floatArrayOf(0f), "x".repeat(TimedSpeechParser.MAX_WORD_CHARS)))
        assertNull("a script with no spaces", group(listOf("你好".repeat(60)), floatArrayOf(0f), "你好".repeat(60)))
    }
    @Test fun `more words than a saved part allows means no times`() {
        val n = TimedSpeechParser.MAX_WORDS + 1
        val tokens = List(n) { "${M}a" }
        assertNull(group(tokens, FloatArray(n) { it * 0.001f }, "a".repeat(n)))
        val ok = TimedSpeechParser.MAX_WORDS
        assertNotNull(group(List(ok) { "${M}a" }, FloatArray(ok) { it * 0.001f }, "a".repeat(ok)))
    }
    @Test fun `whatever group returns can be saved and read back the same`() {
        val words = group(listOf("${M}trans", "cribe", "${M}this"), floatArrayOf(0f, 0.2f, 0.5f), "transcribe this", FloatArray(3) { 0.1f })!!
        val json = org.json.JSONObject(); assertTrue(PartTimes.put(json, words, null)); assertEquals(words, PartTimes.readWords(json))
    }

    // ---- the engine outcome ----
    private fun recognition(text: String = "Hello world", tokens: List<String> = listOf("${M}Hello", "${M}world")) =
        LocalTranscriber.Recognition(text, "en", tokens, floatArrayOf(0.1f, 0.6f), floatArrayOf(0.4f, 0.3f))
    @Test fun `dictation gets the text and language only, whatever tokens the model reported`() {
        val out = PhoneEngine.outcome(recognition(), wantTimes = false, chunkMs = 30_000) as SpeechOutcome.Text
        assertEquals(SpeechOutcome.Text("Hello world", "en"), out); assertNull(out.words); assertNull(out.segments)
    }
    @Test fun `a meeting asking for times gets words`() {
        val out = PhoneEngine.outcome(recognition(), wantTimes = true, chunkMs = 30_000) as SpeechOutcome.Text
        assertEquals(listOf(TimedWord("Hello", 100, 500), TimedWord("world", 600, 900)), out.words); assertEquals("Hello world", out.text)
    }
    @Test fun `a model with no token times gives the text without words even when asked`() {
        val none = LocalTranscriber.Recognition("Hello world", "en")   // Whisper and Moonshine
        val out = PhoneEngine.outcome(none, wantTimes = true, chunkMs = 30_000) as SpeechOutcome.Text
        assertEquals("Hello world", out.text); assertNull(out.words)
    }
    @Test fun `tokens that do not spell the text give the text without words`() {
        val out = PhoneEngine.outcome(recognition(text = "Hello world, again"), wantTimes = true, chunkMs = 30_000) as SpeechOutcome.Text
        assertNull(out.words); assertEquals("Hello world, again", out.text)
    }
    @Test fun `blank text is EMPTY with or without times`() {
        for (times in listOf(false, true)) assertEquals(FailureKind.EMPTY, (PhoneEngine.outcome(recognition(text = "  "), times, 30_000) as SpeechOutcome.Failed).kind)
    }
    // ---- reading the recognizer's result ----
    private fun nativeResult(tokens: Array<String>? = arrayOf("${M}Hello", "${M}world"), starts: FloatArray? = floatArrayOf(0.1f, 0.6f), durations: FloatArray? = floatArrayOf(0.4f, 0.3f)): com.k2fsa.sherpa.onnx.OfflineRecognizerResult {
        val r = com.k2fsa.sherpa.onnx.OfflineRecognizerResult(" Hello world ", arrayOf(), floatArrayOf(), "<|en|>", "", "", floatArrayOf())
        // The result comes from native code, where an array can be null; Kotlin cannot build such an object, so set the fields the way JNI does.
        fun set(name: String, value: Any?) = com.k2fsa.sherpa.onnx.OfflineRecognizerResult::class.java.getDeclaredField(name).apply { isAccessible = true }.set(r, value)
        set("tokens", tokens); set("timestamps", starts); set("durations", durations)
        return r
    }
    @Test fun `dictation never touches the token arrays, so a null array cannot crash it`() {
        val r = LocalTranscriber.recognition(nativeResult(tokens = null, starts = null, durations = null), wantTimes = false)
        assertEquals("Hello world", r.text); assertEquals("en", r.language); assertTrue(r.tokens.isEmpty()); assertEquals(0, r.startsSec.size)
    }
    @Test fun `with times asked for, null arrays mean no times and not an error`() {
        for (r in listOf(nativeResult(tokens = null), nativeResult(starts = null), nativeResult(durations = null)).map { LocalTranscriber.recognition(it, true) }) assertEquals("Hello world", r.text)
        assertTrue(LocalTranscriber.recognition(nativeResult(tokens = null), true).tokens.isEmpty())
        assertTrue(LocalTranscriber.recognition(nativeResult(starts = null), true).tokens.isEmpty())
        val noDurations = LocalTranscriber.recognition(nativeResult(durations = null), true)
        assertEquals(listOf("${M}Hello", "${M}world"), noDurations.tokens); assertEquals(0, noDurations.durationsSec.size)
        assertEquals("a null token is no times", 0, LocalTranscriber.recognition(nativeResult(tokens = arrayOf("${M}a", null) as Array<String>), true).tokens.size)
    }
    @Test fun `with times asked for the arrays are copied`() {
        val starts = floatArrayOf(0.1f, 0.6f)
        val r = LocalTranscriber.recognition(nativeResult(starts = starts), true)
        assertEquals(listOf("${M}Hello", "${M}world"), r.tokens); assertArrayEquals(floatArrayOf(0.1f, 0.6f), r.startsSec, 0f); assertNotSame(starts, r.startsSec)
        assertEquals(listOf(TimedWord("Hello", 100, 500), TimedWord("world", 600, 900)), PhoneEngine.outcome(r, true, 30_000).let { (it as SpeechOutcome.Text).words })
    }
    @Test fun `the phone engine says it can give times`() {
        assertTrue(PhoneEngine(RuntimeEnvironment.getApplication(), "any").caps.wordTimes)
    }

    // ---- placing a part on the meeting clock ----
    @Test fun `part 0 keeps its times and a later part moves to index times 30 s minus 1 s`() {
        val w = listOf(TimedWord("a", 100, 400))
        assertEquals(w, MeetingTimeline.words(0, w))
        assertEquals(TimedWord("a", 60_100, 60_400), MeetingTimeline.words(2, listOf(TimedWord("a", 1_100, 1_400))).single())
    }
    @Test fun `words of the repeated second belong to the previous part`() {
        // part 1 starts at 29 s: a word at part time 0.2 to 0.6 s is at 29.2 to 29.6 s, midpoint before 30 s, so part 0 owns it
        val words = listOf(TimedWord("dup", 200, 600), TimedWord("edge", 900, 1_100), TimedWord("own", 1_500, 1_900))
        assertEquals(listOf("edge", "own"), MeetingTimeline.words(1, words).map { it.text })   // edge: 29.9 to 30.1 s, midpoint exactly 30 s, kept
        assertEquals(3, MeetingTimeline.words(0, words).size)
    }
    @Test fun `segments are placed and de-duplicated the same way`() {
        val segs = listOf(TimedSegment("dup", 100, 700), TimedSegment("own", 1_500, 4_000))
        assertEquals(listOf(TimedSegment("own", 30_500, 33_000)), MeetingTimeline.segments(1, segs))
        assertEquals(segs, MeetingTimeline.segments(0, segs))
    }
    @Test fun `place carries nulls through and moves what a part gave`() {
        val none = MeetingTimeline.place(3, StudioText("x")); assertNull(none.words); assertNull(none.segments)
        val both = MeetingTimeline.place(1, StudioText("x", words = listOf(TimedWord("w", 2_000, 2_400)), segments = listOf(TimedSegment("s", 2_000, 3_000))))
        assertEquals(listOf(TimedWord("w", 31_000, 31_400)), both.words); assertEquals(listOf(TimedSegment("s", 31_000, 32_000)), both.segments)
    }

    // ---- the per-part cache ----
    private fun store(): VoiceRecordingStore {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val dir = java.io.File.createTempFile("part-times", "").apply { delete(); mkdirs(); deleteOnExit() }
        return VoiceRecordingStore(dir, AesHistoryCipher { key }).also { it.create("r1", 16000) }
    }
    private fun fileJson(store: VoiceRecordingStore, index: Int = 0) = JSONObject(String(store.read("r1", "text-$index"), Charsets.UTF_8))

    @Test fun `a part without times is saved as the file it always was`() {
        val s = store(); s.text("r1", 0, StudioText("Hello", "Hello", "en"))
        assertEquals(JSONObject().put("original", "Hello").put("text", "Hello").put("language", "en").toString(), String(s.read("r1", "text-0"), Charsets.UTF_8))
        val back = s.text("r1", 0); assertNull(back.words); assertNull(back.segments); assertEquals("Hello", back.text)
    }
    @Test fun `words and segments are saved with the part and read back`() {
        val s = store(); val words = listOf(TimedWord("Hello", 100, 400), TimedWord("world", 500, 900)); val segs = listOf(TimedSegment("Hello world", 100, 900))
        s.text("r1", 0, StudioText("Hello world", words = words, segments = segs))
        val back = s.text("r1", 0); assertEquals(words, back.words); assertEquals(segs, back.segments); assertEquals("Hello world", back.original)
        assertEquals(1, s.get("r1").transcriptChunks); assertEquals(2, s.get("r1").originalWords)
    }
    @Test fun `a part saved by the old code is still valid and reads as no times`() {
        val s = store()
        val old = JSONObject().put("original", "Old part").put("text", "Old part").put("language", JSONObject.NULL)
        s.importMember("r1", "text-0", old.toString().toByteArray())
        val back = s.text("r1", 0); assertEquals("Old part", back.text); assertNull(back.words); assertNull(back.segments); assertNull(back.language)
    }
    @Test fun `bad or oversize times read as no times and never fail the part`() {
        val s = store()
        val base = { JSONObject().put("original", "t").put("text", "t").put("language", "en") }
        val bad = listOf(
            base().put("words", "nope"), base().put("words", org.json.JSONArray().put("x")), base().put("words", org.json.JSONArray().put(org.json.JSONArray().put("a").put(5).put(1))),
            base().put("words", org.json.JSONArray().put(org.json.JSONArray().put("a").put(-1).put(1))), base().put("words", org.json.JSONArray().put(org.json.JSONArray().put("").put(0).put(1))),
            base().put("words", org.json.JSONArray().put(org.json.JSONArray().put("a").put("0").put(1))), base().put("words", org.json.JSONArray()),
            base().put("segments", org.json.JSONArray().put(org.json.JSONArray().put("s").put(0))),
            base().put("words", org.json.JSONArray((0..TimedSpeechParser.MAX_WORDS).map { org.json.JSONArray().put("w").put(0).put(1) })),
        )
        for ((i, j) in bad.withIndex()) {
            s.importMember("r1", "text-$i", j.toString().toByteArray())
            val back = s.text("r1", i); assertEquals("t", back.text); assertNull("entry $i", back.words); assertNull("entry $i", back.segments)
        }
    }
    @Test fun `times over the size limit are left out and the text is kept`() {
        val s = store()
        val words = (0 until TimedSpeechParser.MAX_WORDS).map { TimedWord("w".repeat(TimedSpeechParser.MAX_WORD_CHARS), 0, 1) }
        val segs = (0 until TimedSpeechParser.MAX_SEGMENTS).map { TimedSegment("s".repeat(TimedSpeechParser.MAX_SEGMENT_CHARS), 0, 1) }
        assertTrue(words.sumOf { it.text.length } + segs.sumOf { it.text.length } > PartTimes.MAX_BYTES)
        s.text("r1", 0, StudioText("kept", words = words, segments = segs))
        val back = s.text("r1", 0); assertEquals("kept", back.text); assertNull(back.words); assertNull(back.segments)
        assertFalse(fileJson(s).has("words")); assertFalse(fileJson(s).has("segments"))
        assertTrue("the file stays under the 3 MB import limit", s.read("r1", "text-0").size < 3_000_000)
    }
    @Test fun `the size limit counts bytes, so CJK times that fit in characters do not pass the import limit`() {
        val s = store()
        // 6,000 words of 100 CJK characters: 600,000 characters (under 1,000,000) but 1.8 MB of UTF-8
        val word = "\u4f60".repeat(TimedSpeechParser.MAX_WORD_CHARS)
        val words = (0 until TimedSpeechParser.MAX_WORDS).map { TimedWord(word, 0, 1) }
        s.text("r1", 0, StudioText("kept", words = words))
        assertNull(s.text("r1", 0).words); assertEquals("kept", s.text("r1", 0).text)
        assertTrue(s.read("r1", "text-0").size < 3_000_000)
        // a smaller CJK part still saves, and its file stays within the limit
        val some = (0 until 2_000).map { TimedWord(word.take(40), it * 10L, it * 10L + 5) }
        s.text("r1", 1, StudioText("some", words = some)); assertEquals(some, s.text("r1", 1).words)
        assertTrue(s.read("r1", "text-1").size < PartTimes.MAX_BYTES + 100_000)
    }
    @Test fun `a full dense part fits the limit and round trips`() {
        val s = store(); val words = (0 until 5_000).map { TimedWord("w$it", it * 6L, it * 6L + 4) }
        s.text("r1", 0, StudioText("dense", words = words)); assertEquals(words, s.text("r1", 0).words)
    }
    @Test fun `an edit that rewrites a saved part keeps its times`() {
        val s = store(); val words = listOf(TimedWord("a", 0, 100))
        s.text("r1", 0, StudioText("a", words = words)); s.text("r1", 0, s.text("r1", 0).copy(text = "A, edited"))
        assertEquals(words, s.text("r1", 0).words); assertEquals("A, edited", s.text("r1", 0).text)
    }
}
