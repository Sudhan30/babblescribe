package dev.sudharsana.babbleflow

import org.json.JSONArray

object PostProcessor {
    data class Result(val text: String?, val error: String?, /** The service said it stopped at its output limit. */ val truncated: Boolean = false)

    /** Finish reasons that mean the service stopped on a filter or a fault, whatever text came with them. */
    private fun failedFinish(reason: String) = reason.lowercase().let { it.startsWith("content_filter") || it in setOf("error", "safety", "recitation", "refusal") }

    private class Truncated(message: String) : IllegalArgumentException(message)

    /** [maxChars] refuses a longer answer before any of it is read as text. [said] is the text that was sent for polishing, see [sanitizeResponse]. */
    fun parseResponse(json: String, maxChars: Int = Int.MAX_VALUE, said: String? = null): Result = try {
        val obj = JsonGuard.objectValue(json)
        val text = when {
            obj.has("error") && !obj.isNull("error") -> throw IllegalArgumentException(serverSays(obj.optJSONObject("error")?.optString("message") ?: "Provider error"))
            obj.has("candidates") -> {
                val candidates = obj.getJSONArray("candidates")
                require(candidates.length() > 0) { "No candidates in response" }
                val candidate = candidates.getJSONObject(0)
                // Checked before the content, which an answer cut off at its limit may not have at all.
                val finish = if (candidate.isNull("finishReason")) "" else candidate.optString("finishReason").uppercase()
                if (finish == "MAX_TOKENS") throw Truncated("Text response was truncated")
                require(finish.isEmpty() || finish == "STOP") { "Text response did not complete" }
                val content = candidate.getJSONObject("content")
                val parts = content.getJSONArray("parts")
                (0 until parts.length()).map { i ->
                    parts.getJSONObject(i).getString("text")
                }.joinToString("\n")
            }
            obj.has("choices") -> {
                val choices=obj.getJSONArray("choices")
                require(choices.length()>0) { "No choices in response" }
                val choice = choices.getJSONObject(0)
                if (choice.optString("finish_reason").lowercase() in setOf("length", "max_tokens", "model_length")) throw Truncated("Text response was truncated")
                require(!failedFinish(choice.optString("finish_reason"))) { "Text response did not complete" }
                val message=choice.getJSONObject("message")
                if(message.isNull("content")) "" else message.getString("content")
            }
            obj.has("output") -> {
                if (obj.optString("status") == "incomplete" && obj.optJSONObject("incomplete_details")?.optString("reason") != "content_filter") throw Truncated("Text response did not complete")
                require(obj.optString("status") !in setOf("incomplete","failed")) { "Text response did not complete" }
                val output=obj.getJSONArray("output")
                (0 until output.length()).flatMap { i ->
                    val content=output.getJSONObject(i).optJSONArray("content") ?: JSONArray()
                    (0 until content.length()).mapNotNull { j ->
                        val part=content.getJSONObject(j)
                        part.optString("text").takeIf { part.optString("type")=="output_text" }
                    }
                }.joinToString("\n")
            }
            obj.has("content") -> {
                if (obj.optString("stop_reason").lowercase() in setOf("max_tokens","model_context_window_exceeded")) throw Truncated("Text response did not complete")
                require(!failedFinish(obj.optString("stop_reason"))) { "Text response did not complete" }
                val content=obj.getJSONArray("content")
                (0 until content.length()).mapNotNull { i ->
                    val part=content.getJSONObject(i)
                    part.optString("text").takeIf { part.optString("type")=="text" }
                }.joinToString("\n")
            }
            else -> throw IllegalArgumentException("Unknown response format")
        }.trim()
        require(text.isNotEmpty()) { "Empty text response" }
        require(text.length <= maxChars) { "Text response did not complete" }
        Result(sanitizeResponse(text, said),null)
    } catch(_:org.json.JSONException) {
        // A parser message can quote the service's answer.
        Result(null,"Unknown response")
    } catch(e:Exception) { Result(null,e.message ?: "Could not parse provider response",e is Truncated) }

    /** Sanitizes text model responses, removing reasoning blocks (<think>), code fences,
     * JSON envelopes, and preambles from models like Gemini, Llama, and DeepSeek.
     *
     * A polishing caller passes [said], the words the answer was made from: an opening or outer quote marks that the speaker's own text has are
     * theirs, not the model's, and stay. */
    fun sanitizeResponse(raw: String, said: String? = null): String {
        var s = raw.trim()
        s = ThinkingText.withoutBlocks(s).trim()
        if (s.startsWith("```")) {
            val fenceEnd = s.lastIndexOf("```")
            if (fenceEnd > 3) {
                val firstLineBreak = s.indexOf('\n')
                if (firstLineBreak in 0 until fenceEnd) {
                    s = s.substring(firstLineBreak + 1, fenceEnd).trim()
                }
            }
        }
        if (s.startsWith("{") && s.endsWith("}")) {
            runCatching {
                val json = JsonGuard.lenientObjectValue(s)
                val extracted = json.optString("target").takeIf { it.isNotBlank() }
                    ?: json.optString("cleaned").takeIf { it.isNotBlank() }
                    ?: json.optString("text").takeIf { it.isNotBlank() }
                    ?: json.optString("result").takeIf { it.isNotBlank() }
                if (extracted != null) s = extracted.trim()
            }
        }
        PREAMBLE.find(s)?.let { if (said == null || !opensWith(said, it.value)) s = s.substring(it.range.last + 1).trim() }
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("“") && s.endsWith("”"))) && (said == null || addedQuotes(said, s))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return stripTranscriptTags(s) ?: ""
    }

    private val PREAMBLE = Regex("^(?i)(?:here\\s+is\\s+(?:the\\s+)?(?:cleaned\\s+)?(?:transcript|text|result)|cleaned\\s+(?:transcript|text)):\\s*")
    /** Sounds and words a polish may drop from the front of a take, so the words after them still open it. */
    private val LEADING_FILLERS = setOf("um", "umm", "uh", "uhh", "ah", "er", "erm", "hmm", "so", "well", "okay", "ok", "like")
    private const val QUOTE_MARKS = "\"“”„«»「」『』"
    private const val OPENING_QUOTES = "“„«「『"
    private val HERES = Regex("(?i)\\bhere['’]s\\b")
    /** How many words of the speaker's own may come before an opening phrase ("right, here is the result"). */
    private const val WORDS_BEFORE = 2

    /** Whether [said] opens with the words of [phrase], whatever the case and punctuation, "here's" being "here is". */
    private fun opensWith(said: String, phrase: String): Boolean {
        val words = AlignedSectionCheck.words(said.replace(HERES, "here is")).map { it.key }.dropWhile { it in LEADING_FILLERS }
        val opening = AlignedSectionCheck.words(phrase).map { it.key }
        return (0..WORDS_BEFORE).any { words.drop(it).take(opening.size) == opening }
    }

    /**
     * The outer quote marks of [answer] are the model's: [said] neither starts nor ends with one, and the first mark between them, if any, opens a
     * quote. In `"Stop," he said. "Go."` it closes one, so the outer two belong to different quotes and stay.
     */
    private fun addedQuotes(said: String, answer: String): Boolean {
        val own = said.trim()
        if (own.firstOrNull()?.let { it in QUOTE_MARKS } == true || own.lastOrNull()?.let { it in QUOTE_MARKS } == true) return false
        val inner = answer.substring(1, answer.length - 1)
        val at = inner.indexOfFirst { it in QUOTE_MARKS }
        return at <= 0 || inner[at] in OPENING_QUOTES || inner[at - 1].isWhitespace()
    }

    /** [cleanup] Removes any <transcript> tags the model echoes back. */
    fun stripTranscriptTags(text: String?): String? =
        text?.replace(Regex("</?transcript>", RegexOption.IGNORE_CASE), "")?.trim()

    /** [cleanup] Deterministic guard: true if [cleaned] can't be a cleanup
     * of [raw], i.e. the model generated or rewrote content instead. The
     * caller then inserts the raw transcript. Cleanup only removes filler
     * and adds punctuation, capitals and the odd line break, so it never
     * (a) grows the text by much, or (b) leaves most of the words new.
     * Words are compared lowercase, accent- and punctuation-free, so fixed
     * accents, capitals and a few ASR corrections don't count as new. Chinese,
     * Japanese, Thai and the like are compared by pairs of characters (see [words]). */
    fun looksGenerated(raw: String, cleaned: String): Boolean {
        if (cleaned.length > raw.length * 1.4 + 40) return true
        val rawWords = words(raw).toSet()
        val cleanedWords = words(cleaned)
        if (cleanedWords.size < 8) return false
        val newWords = cleanedWords.count { it !in rawWords }
        return newWords > cleanedWords.size / 2 && !rewrittenFromKana(raw, cleaned)
    }

    /**
     * Japanese that was recognised in kana alone and rewritten with kanji has mostly new pairs, but the kana that remain are the
     * speaker's, in the speaker's order. An answer the model wrote itself shares fewer of them. Only when [raw] has next to no
     * kanji, and [cleaned] still has enough kana to tell (Japanese prose is rarely under a quarter kana). Writing with kanji makes
     * text shorter, never longer, so an answer longer than [raw] (the words said back and then a reply) or under a third of it (a few
     * words in place of a long take) is not a rewrite. Katakana and hiragana are the same words.
     */
    internal fun rewrittenFromKana(raw: String, cleaned: String): Boolean {
        val said = AlignedSectionCheck.words(raw)
        if (said.count { Character.UnicodeScript.of(it.key.codePointAt(0)) == Character.UnicodeScript.HAN } * 10 > said.size) return false
        val answered = AlignedSectionCheck.words(cleaned)
        if (answered.size > said.size || answered.size * 3 < said.size) return false
        val kana = kanaOf(answered)
        if (kana.isEmpty() || kana.size * 4 < answered.size) return false
        val found = AlignedSectionCheck.match(kana, kanaOf(said), {})
        return found.count { it >= 0 } * 5 >= kana.size * 4
    }

    /** The kana words of [words], katakana read as hiragana. */
    private fun kanaOf(words: List<AlignedSectionCheck.Word>) = words.filter { it.key.codePointAt(0) in KANA }.map { word ->
        val key = String(CharArray(word.key.length) { i -> word.key[i].let { if (it in '\u30A1'..'\u30F6') it - 0x60 else it } })
        AlignedSectionCheck.Word(key, word.start, word.end, word.solo)
    }

    private val KANA = 0x3041..0x30FF

    /**
     * The words of [s]. A script written without spaces has no words to split at, and punctuation that polishing adds would make every
     * phrase look new, so there each pair of neighbouring characters counts as one word, read across punctuation and spaces. A pair,
     * not a single character: two unrelated sentences of one such language share many of their characters.
     */
    internal fun words(s: String): List<String> {
        val text = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        val out = mutableListOf<String>()
        val word = StringBuilder()
        var previous: String? = null // the character before, while a run without spaces lasts
        var paired = false
        fun endWord() {
            if (word.isNotEmpty()) out += word.toString()
            word.clear()
        }
        fun endRun() {
            if (!paired) previous?.let { out += it }
            previous = null
            paired = false
        }
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!inWord(cp)) {
                endWord() // punctuation and spaces do not end a run without spaces
            } else if (withoutSpaces(cp)) {
                endWord()
                val here = String(Character.toChars(cp))
                previous?.let {
                    out += it + here
                    paired = true
                }
                previous = here
            } else {
                endRun()
                word.appendCodePoint(cp)
            }
        }
        endWord()
        endRun()
        return out
    }

    /** Letters and every kind of number, fractions, superscripts and Roman numerals included. */
    private fun inWord(cp: Int) = Character.isLetterOrDigit(cp) ||
        Character.getType(cp).toByte().let { it == Character.LETTER_NUMBER || it == Character.OTHER_NUMBER }

    /** The long vowel marks of Japanese belong to no one script, but are part of the words around them. */
    private fun withoutSpaces(cp: Int) =
        cp == 0x30FC || cp == 0xFF70 || Character.UnicodeScript.of(cp) in AlignedSectionCheck.SOLO
}
