package dev.sudharsana.babbleflow

/**
 * The one spacing rule for words put at the cursor, shared by the floating mic and the voice keyboard: whether one space goes in front of
 * [text]. [before] ends with the character before the cursor (before the selection, when one is being replaced). [after] is what follows the
 * cursor or selection, when the surface may read it; the keyboard may not, and passes null. Anything unknown means no space. Nothing is kept.
 *
 * A space goes in only after a letter, digit or closing punctuation and only before a letter, digit or opening quote or bracket, never in a
 * script written without spaces and never inside a word.
 */
internal fun joinSpace(before: CharSequence?, text: String, after: CharSequence? = null): String {
    if (text.isEmpty() || before.isNullOrEmpty()) return text
    val last = Character.codePointBefore(before, before.length)
    val first = text.codePointAt(0)
    if (spaceless(last) || spaceless(first)) return text
    if (!(Character.isLetterOrDigit(first) || first < 0x10000 && first.toChar() in OPENING)) return text
    val word = inWord(last)
    if (word && !after.isNullOrEmpty() && inWord(Character.codePointAt(after, 0))) return text
    val closes = word || last < 0x10000 && (last.toChar() in CLOSING || last.toChar() in STRAIGHT_QUOTES && closingQuote(before))
    return if (closes) " $text" else text
}

private const val OPENING = "([{\"'“‘«„¿¡"

/** Sentence punctuation (Latin, Arabic, Hindi) and the quotes and brackets that only close. “ is left out: it opens in English. */
private const val CLOSING = ".,!?;:…؟،؛۔।॥)]}”’»"

private const val STRAIGHT_QUOTES = "\"'"

/** A straight quote looks the same both ways, so it closes only when the character before it is seen to end a word or a sentence. */
private fun closingQuote(before: CharSequence): Boolean {
    if (before.length < 2) return false
    val previous = Character.codePointBefore(before, before.length - 1)
    return inWord(previous) || previous < 0x10000 && previous.toChar() in CLOSING
}

/** A letter or digit, or a mark that completes one: Tamil, Hindi and Arabic words often end in one. Variation selectors belong to emoji. */
private fun inWord(cp: Int): Boolean {
    if (Character.isLetterOrDigit(cp)) return true
    val type = Character.getType(cp).toByte()
    return (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK) && cp !in 0xFE00..0xFE0F && cp < 0xE0000
}

/** Chinese, Japanese, Thai, Lao, Khmer and Burmese, with the shared CJK punctuation and width forms their keyboards use. */
private fun spaceless(cp: Int): Boolean {
    if (cp in 0x3000..0x303F || cp == 0x30FB || cp == 0x30FC || cp in 0xFF00..0xFF0F || cp in 0xFF1A..0xFF20 || cp in 0xFF5B..0xFF9F) return true
    return when (Character.UnicodeScript.of(cp)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.BOPOMOFO,
        Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR -> true
        else -> false
    }
}
