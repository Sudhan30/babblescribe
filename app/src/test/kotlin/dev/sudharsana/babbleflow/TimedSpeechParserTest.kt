package dev.sudharsana.babbleflow

import okhttp3.MultipartBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimedSpeechParserTest {
    private fun word(text: String, s: Double, e: Double) = """{"word":"$text","start":$s,"end":$e}"""

    @Test fun `an OpenAI verbose answer gives words, segments, language and usage`() {
        val body = """{"task":"transcribe","language":"english","duration":4.2,"text":"Hello there.","words":[${word("Hello", 0.0, 0.4)},${word("there", 0.5, 0.9)}],
            "segments":[{"id":0,"seek":0,"start":0.0,"end":0.9,"text":" Hello there.","tokens":[1,2],"avg_logprob":-0.1}],"usage":{"type":"duration","seconds":4.2}}"""
        val p = TimedSpeechParser.parse(body, 30_000)
        assertFalse(p.invalid); assertEquals("Hello there.", p.text); assertEquals("en", p.language)
        assertEquals(listOf(TimedWord("Hello", 0, 400), TimedWord("there", 500, 900)), p.words)
        assertEquals(listOf(TimedSegment("Hello there.", 0, 900)), p.segments)
        assertEquals(4200L, p.usage?.audioMs)
    }
    @Test fun `a Scribe answer keeps words only, skips spacing and audio events, and maps a three letter language`() {
        val body = """{"language_code":"eng","language_probability":0.99,"text":"Hi there","audio_duration_secs":2.5,"words":[
            {"text":"Hi","start":0.1,"end":0.3,"type":"word","speaker_id":"speaker_0"},{"text":" ","start":0.3,"end":0.4,"type":"spacing"},
            {"text":"(laughter)","start":0.4,"end":0.9,"type":"audio_event"},{"text":"there","start":0.9,"end":1.2,"type":"word"}]}"""
        val p = TimedSpeechParser.parse(body, 30_000)
        assertEquals(listOf(TimedWord("Hi", 100, 300), TimedWord("there", 900, 1200)), p.words)
        assertNull(p.segments); assertEquals("en", p.language); assertEquals(2500L, p.usage?.audioMs)
    }
    @Test fun `unknown fields, nested values and wrong types are skipped`() {
        val body = """{"x":{"a":[1,{"b":[[],{}]}]},"text":"ok","words":[7,"x",null,${word("a", 0.0, 1.0)},{"word":5,"start":0,"end":1},{"word":"b","start":"0.5","end":"1.0"}],"segments":"none","language":5}"""
        val p = TimedSpeechParser.parse(body, 30_000)
        assertEquals("ok", p.text); assertEquals(listOf(TimedWord("a", 0, 1000), TimedWord("b", 500, 1000)), p.words); assertNull(p.segments); assertNull(p.language)
    }
    @Test fun `bad times drop the entry, and an end before the start is clamped`() {
        val body = """{"text":"t","words":[
            {"word":"neg","start":-1,"end":1},{"word":"huge","start":0,"end":1e9},{"word":"nan","start":"NaN","end":1},{"word":"inf","start":"Infinity","end":2},
            {"word":"missing","start":1},{"word":"back","start":2.0,"end":1.0},{"word":"fine","start":3,"end":4}]}"""
        assertEquals(listOf(TimedWord("back", 2000, 2000), TimedWord("fine", 3000, 4000)), TimedSpeechParser.parse(body, 30_000).words)
    }
    @Test fun `a word that starts past the chunk is dropped and an end is held to the chunk plus a second`() {
        // chunk 30 s: the limit is 31 s
        val body = """{"text":"t","words":[{"word":"in","start":29.5,"end":29.9},{"word":"late","start":30.9,"end":99},{"word":"edge","start":31.0,"end":31.5},{"word":"bogus","start":900.0,"end":901.0},{"word":"over","start":31.001,"end":32}],
            "segments":[{"text":"seg","start":30.9,"end":500},{"text":"gone","start":400,"end":401}]}"""
        val p = TimedSpeechParser.parse(body, 30_000)
        assertEquals(listOf(TimedWord("in", 29_500, 29_900), TimedWord("late", 30_900, 31_000), TimedWord("edge", 31_000, 31_000)), p.words)
        assertEquals(listOf(TimedSegment("seg", 30_900, 31_000)), p.segments)
    }
    @Test fun `one bogus time no longer turns the saved part into no times`() {
        val p = TimedSpeechParser.parse("""{"text":"t","words":[{"word":"a","start":0,"end":1},{"word":"b","start":5000,"end":5001}]}""", 30_000)
        assertEquals(listOf(TimedWord("a", 0, 1000)), p.words)
        val json = org.json.JSONObject(); assertTrue(PartTimes.put(json, p.words, p.segments)); assertEquals(p.words, PartTimes.readWords(json))
    }
    @Test fun `a short chunk has a short limit`() {
        val p = TimedSpeechParser.parse("""{"text":"t","words":[{"word":"a","start":0.5,"end":1},{"word":"b","start":2.5,"end":3}]}""", 1_000)
        assertEquals(listOf("a"), p.words!!.map { it.text })
    }
    @Test fun `words are cleaned and bounded in length`() {
        val long = "x".repeat(TimedSpeechParser.MAX_WORD_CHARS + 1)
        val body = """{"text":"t","words":[{"word":"  pad  ","start":0,"end":1},{"word":"","start":0,"end":1},{"word":"$long","start":0,"end":1},{"word":"a‮b","start":1,"end":2}]}"""
        assertEquals(listOf(TimedWord("pad", 0, 1000), TimedWord("ab", 1000, 2000)), TimedSpeechParser.parse(body, 30_000).words)
    }
    @Test fun `a dense part of a few thousand words parses fully`() {
        val n = 4_000   // 30 s at a very fast 8 words a second is 240; this is far past any real part
        val words = (0 until n).joinToString(",") { word("w$it", it * 0.0075, it * 0.0075 + 0.005) }
        val segments = (0 until 300).joinToString(",") { """{"text":"s $it","start":${it * 0.1},"end":${it * 0.1 + 0.09}}""" }
        val started = System.nanoTime()
        val p = TimedSpeechParser.parse("""{"text":"dense","words":[$words],"segments":[$segments]}""", 30_000)
        assertEquals(n, p.words!!.size); assertEquals(300, p.segments!!.size); assertEquals(TimedWord("w3999", 29_993, 29_998), p.words!!.last())
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", (System.nanoTime() - started) / 1_000_000 < 5_000)
    }
    @Test fun `more words than a part can hold keeps the text and drops all the times`() {
        val words = (0..TimedSpeechParser.MAX_WORDS).joinToString(",") { word("w", 0.0, 0.001) }
        val p = TimedSpeechParser.parse("""{"text":"too many","words":[$words],"segments":[{"text":"s","start":0,"end":1}]}""", 30_000)
        assertEquals("too many", p.text); assertNull("never half of them", p.words); assertEquals(1, p.segments!!.size)
        val segments = (0..TimedSpeechParser.MAX_SEGMENTS).joinToString(",") { """{"text":"s","start":0,"end":1}""" }
        assertNull(TimedSpeechParser.parse("""{"text":"x","segments":[$segments]}""", 30_000).segments)
    }
    @Test fun `a body that is not an object, or not JSON, is invalid`() {
        for (body in listOf("", "[]", "plain text", """{"text":""", """{"text":"a",}""", "null", "<html>")) assertTrue(body, TimedSpeechParser.parse(body, 30_000).invalid)
    }
    @Test fun `an error object becomes a server message and a missing text is left null`() {
        val p = TimedSpeechParser.parse("""{"error":{"message":"The model does not exist","type":"x"}}""", 30_000)
        assertEquals("Server says: The model does not exist", p.error); assertNull(p.text)
        assertNull(TimedSpeechParser.parse("""{"words":[]}""", 30_000).text)
    }
    @Test fun `usage numbers must be plain and in range`() {
        assertNull(TimedSpeechParser.parse("""{"text":"a","usage":{"seconds":"3","cost":-1,"input_tokens":1e13}}""", 30_000).usage)
        val p = TimedSpeechParser.parse("""{"text":"a","usage":{"seconds":3,"cost":0.5,"input_tokens":10,"completion_tokens":4}}""", 30_000).usage!!
        assertEquals(3000L, p.audioMs); assertEquals(500_000L, p.costMicros); assertEquals(10L, p.inputTokens); assertEquals(4L, p.outputTokens)
    }
    @Test fun `languages come from a code, a three letter code or an English name`() {
        assertEquals("ta", TimedSpeechParser.appLanguage("ta")); assertEquals("ta", TimedSpeechParser.appLanguage("tam")); assertEquals("ta", TimedSpeechParser.appLanguage("Tamil"))
        assertEquals("zh", TimedSpeechParser.appLanguage("chinese")); assertNull(TimedSpeechParser.appLanguage("klingon")); assertNull(TimedSpeechParser.appLanguage(null)); assertNull(TimedSpeechParser.appLanguage(""))
    }
    @Test fun `the allowlist is exact`() {
        assertTrue(WordTimeAllowlist.allows("whisper-1")); assertTrue(WordTimeAllowlist.allows("whisper-large-v3")); assertTrue(WordTimeAllowlist.allows("whisper-large-v3-turbo"))
        for (m in listOf("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "whisper-large-v3 ", "Whisper-1", "", "whisper")) assertFalse(m, WordTimeAllowlist.allows(m))
        assertFalse(WordTimeAllowlist.allows(null))
    }
    @Test fun `the learned flag is per model`() {
        val flags = WordTimeFlags()
        assertFalse(flags.isOff("whisper-1")); flags.turnOff("whisper-1"); assertTrue(flags.isOff("whisper-1")); assertFalse(flags.isOff("whisper-large-v3"))
    }

    // ---- requests ----
    private fun parts(request: okhttp3.Request) = (request.body as MultipartBody).parts.map {
        Regex("name=\"([^\"]+)\"").find(it.headers!!["Content-Disposition"]!!)!!.groupValues[1]
    }
    /** The multipart body with its random boundary replaced, so two requests can be compared byte for byte. */
    private fun normalized(request: okhttp3.Request): String {
        val body = request.body as MultipartBody; val buffer = Buffer(); body.writeTo(buffer)
        return buffer.readUtf8().replace(body.boundary, "BOUNDARY")
    }
    private val wav = ByteArray(64) { it.toByte() }
    private val server = ServerConfig("https://speech.example/v1", "whisper-large-v3", "auto", true)

    @Test fun `without times the OpenAI style request is exactly what it was`() {
        val legacy = TranscriberClient.transcriptionRequest(wav, "key", listOf("Babble"), setOf("en"), server)
        val plain = TranscriberClient.transcriptionRequest(wav, "key", listOf("Babble"), setOf("en"), server, wantTimes = false)
        assertEquals(normalized(legacy), normalized(plain))
        assertEquals(listOf("model", "file", "language", "prompt"), parts(plain))
        assertFalse(normalized(plain).contains("response_format")); assertFalse(normalized(plain).contains("timestamp"))
    }
    @Test fun `with times it adds verbose_json and both granularities after the existing fields`() {
        val timed = TranscriberClient.transcriptionRequest(wav, "key", listOf("Babble"), setOf("en"), server, wantTimes = true)
        assertEquals(listOf("model", "file", "language", "prompt", "response_format", "timestamp_granularities[]", "timestamp_granularities[]"), parts(timed))
        val text = normalized(timed)
        assertTrue(text.contains("verbose_json")); assertTrue(text.contains("\r\n\r\nword\r\n")); assertTrue(text.contains("\r\n\r\nsegment\r\n"))
    }
    @Test fun `the Scribe request is unchanged without times and adds one field with them`() {
        val s = ServerConfig("https://api.elevenlabs.io/v1", "scribe_v2", "auto", true)
        val legacy = ElevenLabsSpeechEngine.request(wav, "key", setOf("en"), s)
        val plain = ElevenLabsSpeechEngine.request(wav, "key", setOf("en"), s, wantTimes = false)
        assertEquals(normalized(legacy), normalized(plain)); assertEquals(listOf("model_id", "file", "language_code"), parts(plain))
        val timed = ElevenLabsSpeechEngine.request(wav, "key", setOf("en"), s, wantTimes = true)
        assertEquals(listOf("model_id", "file", "language_code", "timestamps_granularity"), parts(timed)); assertTrue(normalized(timed).contains("\r\n\r\nword\r\n"))
        assertEquals("the key stays in the header", "key", timed.header("xi-api-key")); assertFalse(timed.url.toString().contains("key"))
    }
    @Test fun `a request keeps asking for times when it is marked private only`() {
        val r = SpeechRequest(wav, setOf("en"), emptyList(), wantTimes = true).privateOnly()
        assertTrue(r.privateOnly); assertTrue(r.wantTimes)
        assertFalse(SpeechRequest(wav, setOf("en"), emptyList()).privateOnly().wantTimes)
    }
    @Test fun `caps say which engines can give times`() {
        assertTrue(ElevenLabsSpeechEngine(ServerConfig("https://api.elevenlabs.io/v1", "scribe_v2"), "k").caps.wordTimes)
        assertTrue(OpenAiTranscriptionEngine(ServerConfig("https://x.example/v1", "whisper-large-v3"), "k").caps.wordTimes)
        assertFalse(OpenAiTranscriptionEngine(ServerConfig("https://x.example/v1", "gpt-4o-transcribe"), "k").caps.wordTimes)
        assertFalse(EngineCaps(null, null, false, false, null, EngineNetwork.NONE).wordTimes)
    }
}
