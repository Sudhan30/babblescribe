package dev.sudharsana.babbleflow

/**
 * Removes the reasoning text some models write before their answer (design polish-model-choice section 4.3). Pure, so it is tested on its own.
 *
 * Rules, in this order:
 * 1. Every closed `<think>...</think>` block is removed, wherever it sits (an empty pair too).
 * 2. It fails closed: if any `<think>` or `</think>` tag is still left, the result is empty. That covers an unclosed leading block, a close tag with
 *    no opener (some templates pre fill the opening tag), nested blocks and an open tag in the middle. The empty result is the caller's cue to keep
 *    the original words, so a half stripped reply never reaches the user.
 * Tags match without regard to case. The result is trimmed.
 */
object ThinkingText {
    private val closed = Regex("<think>.*?</think>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    private val anyTag = Regex("</?think>", RegexOption.IGNORE_CASE)

    fun strip(reply: String): String {
        val text = closed.replace(reply, "")
        return if (anyTag.containsMatchIn(text)) "" else text.trim()
    }
}
