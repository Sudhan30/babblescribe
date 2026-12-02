package dev.sudharsana.babbleflow

import android.content.Context

/** One list price. [amountMicros] is micro USD per [unit]: `audio_hour`, `input_mtok` or `output_mtok` (per million tokens). */
data class PriceEntry(val preset: String, val model: String, val unit: String, val amountMicros: Long, val minBilledSeconds: Int = 0, val source: String = "", val checked: String = "")

/** An estimate and the table version that produced it, stored in `calls.price_version` (ADR-006 section 4). */
data class PriceEstimate(val micros: Long, val version: String)

/**
 * Bundled list prices for estimates (ADR-006 section 4). Read from `assets/usage-prices.json`, never fetched. A preset or model the
 * table does not know gives no estimate; nothing is guessed. Free allowances are not subtracted.
 */
class PriceTable(val version: String, entries: List<PriceEntry>) {
    private val byKey = entries.associateBy { Triple(it.preset, it.model, it.unit) }
    val size get() = byKey.size

    fun lookup(preset: String?, model: String, unit: String): PriceEntry? = preset?.let { byKey[Triple(it, model, unit)] }

    /** Audio billed at the entry's rate, with its minimum per request applied. Null when the model has no audio price. */
    fun estimateAudio(preset: String?, model: String, audioMs: Long): PriceEstimate? {
        val entry = lookup(preset, model, AUDIO_HOUR) ?: return null
        val billedMs = maxOf(entry.minBilledSeconds * 1000L, audioMs.coerceAtLeast(0))
        return try {
            PriceEstimate(Math.addExact(Math.multiplyExact(entry.amountMicros, billedMs), MS_PER_HOUR / 2) / MS_PER_HOUR, version)
        } catch (_: ArithmeticException) {
            null // an absurd length gives no estimate rather than a wrapped one
        }
    }

    /** Tokens at the input and output rates. Null unless every non zero side has a price. */
    fun estimateTokens(preset: String?, model: String, inputTokens: Long, outputTokens: Long): PriceEstimate? {
        val input = if (inputTokens > 0) lookup(preset, model, INPUT_MTOK) ?: return null else null
        val output = if (outputTokens > 0) lookup(preset, model, OUTPUT_MTOK) ?: return null else null
        if (input == null && output == null) return null
        return try {
            val sum = Math.addExact(Math.multiplyExact(input?.amountMicros ?: 0, inputTokens), Math.multiplyExact(output?.amountMicros ?: 0, outputTokens))
            PriceEstimate(Math.addExact(sum, 500_000L) / 1_000_000, version)
        } catch (_: ArithmeticException) {
            null
        }
    }

    companion object {
        const val ASSET = "usage-prices.json"
        const val AUDIO_HOUR = "audio_hour"
        const val INPUT_MTOK = "input_mtok"
        const val OUTPUT_MTOK = "output_mtok"
        private val UNITS = setOf(AUDIO_HOUR, INPUT_MTOK, OUTPUT_MTOK)
        private const val MS_PER_HOUR = 3_600_000L

        /** Throws on a malformed table or an unknown unit, so a bad asset fails the test, not a user's estimate. */
        fun parse(json: String): PriceTable {
            val root = JsonGuard.objectValue(json)
            val list = root.getJSONArray("entries")
            val entries = (0 until list.length()).map { i ->
                val e = list.getJSONObject(i)
                val unit = e.getString("unit")
                require(unit in UNITS) { "Unknown price unit" }
                val amount = e.getLong("amount_micros")
                require(amount >= 0) { "Negative price" }
                PriceEntry(e.getString("preset"), e.getString("model"), unit, amount, e.optInt("min_billed_s"), e.optString("source"), e.optString("checked"))
            }
            return PriceTable(root.getString("version"), entries)
        }

        fun load(context: Context): PriceTable = parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })
    }
}
