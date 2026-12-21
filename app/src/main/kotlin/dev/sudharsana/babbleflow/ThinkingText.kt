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
    private val anyTag = Regex("</?think>", RegexOption.IGNORE_CASE)

    /**
     * [text] without its closed `<think>...</think>` blocks. One pass forward: a regex for this takes time that grows with the square of an answer
     * full of opening tags with no end.
     */
    fun withoutBlocks(text: String, ignoreCase: Boolean = false): String {
        val out = StringBuilder()
        var from = 0
        while (true) {
            val open = text.indexOf("<think>", from, ignoreCase)
            val close = if (open < 0) -1 else text.indexOf("</think>", open + 7, ignoreCase)
            if (close < 0) break
            out.append(text, from, open)
            from = close + 8
        }
        return out.append(text, from, text.length).toString()
    }

    fun strip(reply: String): String {
        val text = withoutBlocks(reply, ignoreCase = true)
        return if (anyTag.containsMatchIn(text)) "" else text.trim()
    }
}
