package dev.sudharsana.babbleflow

/**
 * Where a saved note came from ([TranscriptEntry.source]). Existing values are `studio`, `overlay`, `keyboard` and `meeting`. A file shared
 * from another app is saved as [SHARED] (speech flow) or [SHARED_LOCAL] (kept off the cloud). Older builds keep unknown values as they are.
 */
object TranscriptSource {
    const val SHARED = "shared"
    const val SHARED_LOCAL = "shared_local"

    /**
     * Whether the words are the user's own dictation. A shared note holds another person's voice, so every "me" feature (Insights, Themes and
     * tone, voice samples, snippets, voice commands, automatic polishing and titles, the widget) leaves it out. One helper, so no feature decides alone.
     */
    fun isOwnVoice(source: String): Boolean = source != SHARED && source != SHARED_LOCAL

    /** Whether the user chose to keep this note's audio off cloud connections. Later cloud tools on it ask first. */
    fun isKeptOffCloud(source: String): Boolean = source == SHARED_LOCAL
}
