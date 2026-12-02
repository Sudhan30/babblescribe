package dev.sudharsana.babbleflow

import org.json.JSONArray

object PostProcessor {
    data class Result(val text: String?, val error: String?)

    fun parseResponse(json: String): Result = try {
        val obj = JsonGuard.objectValue(json)
        val text = when {
            obj.has("error") -> throw IllegalArgumentException(serverSays(obj.optJSONObject("error")?.optString("message") ?: "Provider error"))
            obj.has("candidates") -> {
                val candidates = obj.getJSONArray("candidates")
                require(candidates.length() > 0) { "No candidates in response" }
                val candidate = candidates.getJSONObject(0)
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
                require(choice.optString("finish_reason") != "length") { "Text response was truncated" }
                val message=choice.getJSONObject("message")
                if(message.isNull("content")) "" else message.getString("content")
            }
            obj.has("output") -> {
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
                require(obj.optString("stop_reason") !in setOf("max_tokens","refusal")) { "Text response did not complete" }
                val content=obj.getJSONArray("content")
                (0 until content.length()).mapNotNull { i ->
                    val part=content.getJSONObject(i)
                    part.optString("text").takeIf { part.optString("type")=="text" }
                }.joinToString("\n")
            }
            else -> throw IllegalArgumentException("Unknown response format")
        }.trim()
        require(text.isNotEmpty()) { "Empty text response" }
        Result(sanitizeResponse(text),null)
    } catch(e:Exception) { Result(null,e.message ?: "Could not parse provider response") }

    /** Sanitizes text model responses, removing reasoning blocks (<think>), code fences,
     * JSON envelopes, and preambles from models like Gemini, Llama, and DeepSeek. */
    fun sanitizeResponse(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(?s)<think>.*?</think>"), "").trim()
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
        s = s.replace(Regex("^(?i)(?:here\\s+is\\s+(?:the\\s+)?(?:cleaned\\s+)?(?:transcript|text|result)|cleaned\\s+(?:transcript|text)):\\s*"), "").trim()
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("“") && s.endsWith("”")))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return stripTranscriptTags(s) ?: ""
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
     * accents, capitals and a few ASR corrections don't count as new. */
    fun looksGenerated(raw: String, cleaned: String): Boolean {
        if (cleaned.length > raw.length * 1.4 + 40) return true
        val rawWords = words(raw).toSet()
        val cleanedWords = words(cleaned)
        if (cleanedWords.size < 8) return false
        val newWords = cleanedWords.count { it !in rawWords }
        return newWords > cleanedWords.size / 2
    }

    private fun words(s: String): List<String> =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
}
