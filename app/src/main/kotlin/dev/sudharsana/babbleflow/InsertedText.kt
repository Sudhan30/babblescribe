package dev.sudharsana.babbleflow

/**
 * The three flags spelled with tag characters (England, Scotland and Wales, the only ones in the emoji standard) as the first group, else any tag
 * character. Tag characters are invisible on their own, so they can carry text the reader never sees.
 */
private val TAG_CHARACTERS = Regex(
    "(\\x{1F3F4}\\x{E0067}\\x{E0062}(?:\\x{E0065}\\x{E006E}\\x{E0067}|\\x{E0073}\\x{E0063}\\x{E0074}|\\x{E0077}\\x{E006C}\\x{E0073})\\x{E007F})|[\\x{E0000}-\\x{E007F}]",
)

/**
 * Drops halves of a character that have no partner, then tag characters other than those of the three real flags. In that order one pass is final:
 * removing a tag can then never join two halves into a new one.
 */
internal fun dropHiddenPairs(text: CharSequence): String {
    val whole = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> { whole.append(c).append(text[i + 1]); i++ }
            c.isSurrogate() -> {}
            else -> whole.append(c)
        }
        i++
    }
    return TAG_CHARACTERS.replace(whole) { it.groups[1]?.value.orEmpty() }
}

/**
 * Text that leaves BabbleScribe for another app's field. A transcript, model reply or server answer may carry
 * control characters (a stray ESC, NUL or a trailing newline that presses Enter in a chat box), so they never go through.
 * Tab and line feed stay inside the text because dictated lists use them; only a trailing CR or LF is trimmed.
 */
internal fun sanitizeInsertedText(text: String): String {
    val kept = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c == '\r' -> if (i + 1 < text.length && text[i + 1] == '\n') {} else kept.append('\n')
            c == '\n' || c == '\t' -> kept.append(c)
            isBasicHiddenControl(c) -> {}
            else -> kept.append(c)
        }
        i++
    }
    return dropHiddenPairs(kept).trimEnd('\n', '\r')
}
