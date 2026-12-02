package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.json.JSONObject

/**
 * The times of one transcript part, kept in the part's own `text-N` file next to its text (ADR-011 M3b). Written only when the part has them,
 * so a part without times is byte for byte the file it always was, and an old part reads as "no times". Read back with every bound checked: a
 * bad or oversize entry is "no times", never an error, because the text is what the note needs.
 */
internal object PartTimes {
    /** The encoded times of one part may not pass this; over it they are left out and the text is still saved. */
    const val MAX_BYTES = 1_000_000
    /** Part relative times: a part is 30 s, so this only stops nonsense. */
    private const val MAX_MS = 3_600_000L

    /** Adds `words` and `segments` to [json] when present and within [MAX_BYTES] together. Returns whether anything was added. */
    fun put(json: JSONObject, words: List<TimedWord>?, segments: List<TimedSegment>?): Boolean {
        val w = words?.takeIf { it.isNotEmpty() && it.size <= TimedSpeechParser.MAX_WORDS }?.let { list ->
            JSONArray().apply { list.forEach { put(JSONArray().put(it.text).put(it.startMs).put(it.endMs)) } }
        }
        val s = segments?.takeIf { it.isNotEmpty() && it.size <= TimedSpeechParser.MAX_SEGMENTS }?.let { list ->
            JSONArray().apply { list.forEach { put(JSONArray().put(it.text).put(it.startMs).put(it.endMs)) } }
        }
        if (w == null && s == null) return false
        // The bytes the file will hold: UTF-8 takes up to 4 bytes a character, so counting characters would let CJK times pass the limit.
        if (bytes(w) + bytes(s) > MAX_BYTES) return false
        w?.let { json.put("words", it) }; s?.let { json.put("segments", it) }
        return true
    }

    private fun bytes(a: JSONArray?): Int = a?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0

    fun readWords(json: JSONObject): List<TimedWord>? = read(json.optJSONArray("words"), TimedSpeechParser.MAX_WORDS, TimedSpeechParser.MAX_WORD_CHARS) { t, s, e -> TimedWord(t, s, e) }
    fun readSegments(json: JSONObject): List<TimedSegment>? = read(json.optJSONArray("segments"), TimedSpeechParser.MAX_SEGMENTS, TimedSpeechParser.MAX_SEGMENT_CHARS) { t, s, e -> TimedSegment(t, s, e) }

    private fun <T> read(array: JSONArray?, maxCount: Int, maxChars: Int, make: (String, Long, Long) -> T): List<T>? {
        if (array == null || array.length() == 0 || array.length() > maxCount) return null
        val out = ArrayList<T>(array.length())
        for (i in 0 until array.length()) {
            val entry = array.optJSONArray(i) ?: return null
            if (entry.length() != 3) return null
            val text = entry.opt(0) as? String ?: return null
            val start = (entry.opt(1) as? Number)?.toLong() ?: return null
            val end = (entry.opt(2) as? Number)?.toLong() ?: return null
            if (text.isBlank() || text.length > maxChars || start !in 0..MAX_MS || end !in start..MAX_MS) return null
            out += make(text, start, end)
        }
        return out
    }
}
