package dev.sudharsana.babbleflow

/**
 * Recognizes engine output that is only sound tags such as "[Music]", "(silence)", "[BLANK_AUDIO]" or "♪ ♪". Whisper style engines
 * invent these for pieces without speech, so a tag only result is treated as empty.
 *
 * A segment is removed only when it is wrapped in [..], (..) or *..*, has at most [MAX_TAG_WORDS] words, and contains a word from [TAG_WORDS].
 * Anything else, including a polite phrase like "Thank you.", is real text and stays: dropping real words is worse than showing a stray tag.
 * Text in other scripts is never matched, so it stays unless it is made of tags alone. Blank input is false, since blank is already handled.
 */
object NonSpeechTags {
    const val MAX_TAG_WORDS = 4
    val TAG_WORDS = listOf(
        "music", "applause", "silence", "blank_audio", "blank audio", "noise", "laughter", "laughs",
        "inaudible", "no speech", "background", "static", "beep", "upbeat", "instrumental",
    )
    // A segment never holds its own opening bracket, so a failed match stops at the next one and the search stays linear on any input.
    private val SEGMENT = Regex("""\[([^\[\]]*)]|\(([^()]*)\)|\*([^*]*)\*""")
    private val LEFTOVER = Regex("""[\s\p{P}\p{S}]*""")
    private val MUSIC_SYMBOLS = Regex("[♪♫♬]")
    private val WORD_SPLIT = Regex("""\s+""")

    fun isOnlyTags(text: String): Boolean {
        if (text.isBlank()) return false
        var removedAny = MUSIC_SYMBOLS.containsMatchIn(text)
        val stripped = SEGMENT.replace(text) { m ->
            val inner = (m.groups[1] ?: m.groups[2] ?: m.groups[3])?.value.orEmpty().lowercase().replace('_', ' ')
            val words = inner.split(WORD_SPLIT).filter { it.isNotEmpty() }
            val isTag = words.isNotEmpty() && words.size <= MAX_TAG_WORDS &&
                TAG_WORDS.any { inner.contains(it.replace('_', ' ')) }
            if (isTag) {
                removedAny = true
                " "
            } else m.value
        }
        if (!removedAny) return false
        return LEFTOVER.matches(MUSIC_SYMBOLS.replace(stripped, " "))
    }
}
