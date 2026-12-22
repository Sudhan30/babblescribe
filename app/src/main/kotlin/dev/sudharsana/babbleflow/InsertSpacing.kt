package dev.sudharsana.babbleflow

/**
 * The one spacing rule for words put at the cursor, shared by the floating mic and the voice keyboard: whether one space goes in front of
 * [text]. [before] ends with the character before the cursor (before the selection, when one is being replaced). [after] is what follows the
 * cursor or selection, when the surface may read it; the keyboard may not, and passes null. Anything unknown means no space. Nothing is kept.
 *
 * A space goes in only after a letter, digit, closing punctuation or a sign that ends a phrase, and only before a letter, digit, price or
 * opening quote or bracket, never in a script written without spaces and never inside a word.
 */
internal fun joinSpace(before: CharSequence?, text: String, after: CharSequence? = null): String {
    if (text.isEmpty() || before.isNullOrEmpty()) return text
    val last = Character.codePointBefore(before, before.length)
    val first = text.codePointAt(0)
    if (spaceless(last) || spaceless(first)) return text
    val price = currency(first) && text.length > Character.charCount(first) && Character.isDigit(text.codePointAt(Character.charCount(first)))
    if (!(Character.isLetterOrDigit(first) || price || first < 0x10000 && first.toChar() in OPENING)) return text
    val word = inWord(last)
    if (word && !after.isNullOrEmpty() && inWord(Character.codePointAt(after, 0))) return text
    val closes = word || closingSign(last) || currency(last) && Character.isLetter(first) ||
        last < 0x10000 && (last.toChar() in CLOSING || last.toChar() in STRAIGHT_QUOTES && closingQuote(before, after))
    return if (closes) " $text" else text
}

private const val OPENING = "([{\"'“‘«„¿¡"

/** Sentence punctuation (Latin, Arabic, Hindi) and the quotes and brackets that only close. “ is left out: it opens in English. */
private const val CLOSING = ".,!?;:…؟،؛۔।॥)]}”’»"

private const val STRAIGHT_QUOTES = "\"'"

/**
 * A straight quote looks the same both ways, so it closes only when the character before it is seen to end a word or a sentence. A surface that
 * reads one character (no [after], the keyboard) cannot see that, and takes it as closing.
 */
private fun closingQuote(before: CharSequence, after: CharSequence?): Boolean {
    if (before.length < 2) return after == null
    val previous = Character.codePointBefore(before, before.length - 1)
    return inWord(previous) || previous < 0x10000 && previous.toChar() in CLOSING
}

private fun currency(cp: Int) = Character.getType(cp).toByte() == Character.CURRENCY_SYMBOL

/** Emoji, signs such as ° and ™, and percent end a phrase. The keyboard reads one UTF-16 unit, so an emoji arrives there as a lone surrogate. */
private fun closingSign(cp: Int): Boolean {
    val type = Character.getType(cp).toByte()
    return cp == '%'.code || cp == 0x2030 || cp == 0x066A || cp == 0xFE0F || cp == 0x20E3 || cp in 0x1F3FB..0x1F3FF ||
        type == Character.OTHER_SYMBOL || type == Character.SURROGATE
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
