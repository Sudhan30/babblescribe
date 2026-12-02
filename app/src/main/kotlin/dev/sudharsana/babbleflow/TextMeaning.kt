package dev.sudharsana.babbleflow

/** Additional phone-side acceptance rule. The shared multilingual negation patterns stay unchanged. */
internal object TextMeaning {
    const val MESSAGE = "The result changed a negation; your original is kept"

    fun preserved(original: String, output: String): Boolean {
        val before = NegationRules.hasNegation(original, output)
        val after = NegationRules.hasNegation(output)
        return before == after && !NegationRules.swappedForYes(original, output)
    }

    fun requirePreserved(original: String, output: String) {
        require(preserved(original, output)) { MESSAGE }
    }
}
