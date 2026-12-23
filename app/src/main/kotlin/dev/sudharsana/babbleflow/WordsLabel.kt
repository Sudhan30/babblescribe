package dev.sudharsana.babbleflow

/** "1 word", "0 words", "2 words". [shown] is the number as the screen formats it, for example with separators. */
internal fun wordsLabel(count: Long, shown: String = count.toString()): String = "$shown ${if (count == 1L || count == -1L) "word" else "words"}"

internal fun wordsLabel(count: Int, shown: String = count.toString()): String = wordsLabel(count.toLong(), shown)

/**
 * The localised form of [wordsLabel]: the plural follows the phone's language and the size of the number, so a fall of 2 reads like 2.
 * [shown] is the number as the screen formats it, with its sign.
 */
internal fun wordsLabel(c: android.content.Context, count: Long, shown: String = count.toString()): String =
    c.resources.getQuantityString(R.plurals.words_count, count.coerceIn(-Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt().let { kotlin.math.abs(it) }, shown)

internal fun wordsLabel(c: android.content.Context, count: Int, shown: String = count.toString()): String = wordsLabel(c, count.toLong(), shown)
