package dev.sudharsana.babbleflow

import okhttp3.Headers
import org.json.JSONObject

/**
 * What a text provider said a call used (ADR-006 section 4). Every field is null when the provider left it out, sent something that is
 * not a finite non negative number, or sent a figure past a sane cap. A bad figure never fails the call: it is simply not recorded.
 */
data class ProviderUsage(val inputTokens: Long? = null, val outputTokens: Long? = null, val costMicros: Long? = null) {
    companion object {
        val NONE = ProviderUsage()

        /** No model reads more than this in one call; a bigger figure is a bug or a lie. */
        const val MAX_TOKENS = 100_000_000L
        /** $100 for a single text call is far past any real price, so a bigger "cost" is not trusted. */
        const val MAX_COST_MICROS = 100_000_000L
        /** Bodies are capped at 1 MB by [TextCall]; a larger string is not parsed twice. */
        private const val MAX_JSON_CHARS = 1_000_000

        /**
         * Reads the usage block of a successful response. [protocol] is null for the paired server, which reports no usage (time only).
         * Only the fields of that protocol are read: OpenAI style chat and Groq `usage.prompt_tokens` and `completion_tokens` (OpenRouter's
         * `usage.cost` in USD becomes micro USD), Anthropic and the OpenAI Responses API `usage.input_tokens` and `output_tokens`, Gemini
         * `usageMetadata.promptTokenCount` and `candidatesTokenCount` (plus `thoughtsTokenCount`, which Gemini bills as output).
         * [headers] is part of the contract so a provider that reports usage in headers can be added without touching callers; none is read today.
         */
        @Suppress("UNUSED_PARAMETER")
        fun parse(protocol: CleanupProviderConfig.Provider?, json: String, headers: Headers? = null): ProviderUsage {
            if (protocol == null || json.length > MAX_JSON_CHARS) return NONE
            return try {
                val root = JsonGuard.objectValue(json)
                when (protocol) {
                    CleanupProviderConfig.Provider.OPENAI_COMPATIBLE -> chat(root.optJSONObject("usage"), withCost = true)
                    CleanupProviderConfig.Provider.GROQ -> chat(root.optJSONObject("usage"), withCost = false)
                    CleanupProviderConfig.Provider.ANTHROPIC, CleanupProviderConfig.Provider.OPENAI_RESPONSES -> {
                        val u = root.optJSONObject("usage")
                        ProviderUsage(count(u, "input_tokens"), count(u, "output_tokens"))
                    }
                    CleanupProviderConfig.Provider.GEMINI -> {
                        val u = root.optJSONObject("usageMetadata")
                        val candidates = count(u, "candidatesTokenCount")
                        val thoughts = count(u, "thoughtsTokenCount")
                        val output = if (candidates == null && thoughts == null) null else (candidates ?: 0) + (thoughts ?: 0)
                        ProviderUsage(count(u, "promptTokenCount"), output?.takeIf { it <= MAX_TOKENS })
                    }
                }
            } catch (_: Exception) {
                NONE
            }
        }

        private fun chat(u: JSONObject?, withCost: Boolean) =
            ProviderUsage(count(u, "prompt_tokens"), count(u, "completion_tokens"), if (withCost) costMicros(u) else null)

        /** A JSON number that is finite, not negative and within [MAX_TOKENS]. Text, booleans, null and nested values are ignored. */
        private fun count(o: JSONObject?, key: String): Long? {
            val d = (o?.opt(key) as? Number)?.toDouble() ?: return null
            return if (d.isFinite() && d >= 0 && d <= MAX_TOKENS) d.toLong() else null
        }

        /** `usage.cost` is USD as a number. */
        private fun costMicros(u: JSONObject?): Long? {
            val usd = (u?.opt("cost") as? Number)?.toDouble() ?: return null
            if (!usd.isFinite() || usd < 0 || usd > MAX_COST_MICROS / 1_000_000.0) return null
            return Math.round(usd * 1_000_000.0)
        }
    }
}
