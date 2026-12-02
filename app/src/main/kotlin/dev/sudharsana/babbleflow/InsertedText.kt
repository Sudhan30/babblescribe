package dev.sudharsana.babbleflow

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
    return kept.toString().trimEnd('\n', '\r')
}
