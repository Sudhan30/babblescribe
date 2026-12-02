package dev.sudharsana.babbleflow

/** How fast a catalog model is, relative to the others in the same catalog. Derived, never stored. */
enum class LocalPolishSpeed(val text: String, val res: Int) {
    FASTEST("Fastest", R.string.l10n_fin_c_speed_fastest), FAST("Fast", R.string.l10n_fin_c_speed_fast), BALANCED("Balanced", R.string.l10n_fin_c_speed_balanced),
    SLOW("Slow", R.string.l10n_fin_c_speed_slow), SLOWEST("Slowest", R.string.l10n_fin_c_speed_slowest);
    /** The word in the phone's language. [text] is the English constant. */
    fun label(c: android.content.Context): String = c.getString(res)
}

/** Pure rules for picking a polishing model (design polish-model-choice sections 4.1 and 4.2). */
object LocalPolishChoice {
    /**
     * The label from the model's place in the rank order of [catalog]: the first is FASTEST and the last SLOWEST. One model is BALANCED.
     * The ones between spread over FAST, BALANCED and SLOW in order, evenly by position.
     */
    fun speedLabel(model: LocalPolishModel, catalog: List<LocalPolishModel> = LocalPolishModels.ALL): LocalPolishSpeed {
        val ordered = catalog.sortedBy { it.speedRank }
        val index = ordered.indexOfFirst { it.id == model.id }
        require(index >= 0) { "The model is not in the catalog" }
        val n = ordered.size
        return when {
            n == 1 -> LocalPolishSpeed.BALANCED
            index == 0 -> LocalPolishSpeed.FASTEST
            index == n - 1 -> LocalPolishSpeed.SLOWEST
            else -> {
                // Middle models: positions 1..n-2 map onto the three middle labels.
                val middle = (n - 2)
                val slot = ((index - 1) * 3) / middle
                listOf(LocalPolishSpeed.FAST, LocalPolishSpeed.BALANCED, LocalPolishSpeed.SLOW)[slot]
            }
        }
    }

    /**
     * The fastest model that fits the phone's ABI and memory (storage is ignored: setup shows that on its own) and passed [language].
     * [language] is a code such as `ta` or `en-US`; only the part before the first dash or underscore counts. A null language means none is
     * known, so the language rule is skipped.
     */
    fun recommended(device: LocalPolishDevice, language: String?, models: List<LocalPolishModel> = LocalPolishModels.ALL): LocalPolishModel? {
        val base = language?.substringBefore('-')?.substringBefore('_')?.lowercase()?.takeIf { it.isNotEmpty() }
        return models.sortedBy { it.speedRank }.firstOrNull { m ->
            LocalPolishGate.ABI in device.abis && device.totalMemBytes >= m.minTotalMemBytes &&
                (m.languages.isEmpty() || base == null || base in m.languages)
        }
    }
}
