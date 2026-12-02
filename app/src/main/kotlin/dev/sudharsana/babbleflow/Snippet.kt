package dev.sudharsana.babbleflow

/**
 * ADR-010 BW-006: a snippet is a spoken trigger and the text it expands to. [trigger] and [expansion] are stored NFC, exactly as typed, never NFKC,
 * so an address keeps its exact characters. Nothing here is wired into dictation yet.
 */
data class Snippet(val id: String, val trigger: String, val expansion: String, val createdAt: Long, val updatedAt: Long) {
    /** Never prints the trigger or the expansion: both can be an address, a number or an account detail. */
    override fun toString() = "Snippet(id=$id)"
}

/** The user's snippets and the spoken cue that introduces a trigger inside a take. */
data class SnippetSet(val cue: String = SnippetPrefs.DEFAULT_CUE, val items: List<Snippet> = emptyList())

/**
 * The plain preference of the feature (ADR-010 section 3). With no snippets nothing happens, whatever the switch says. The cue lives in the encrypted
 * file only ([SnippetSet.cue]): one source of truth, so a restored file can never disagree with a setting.
 */
object SnippetPrefs {
    const val ENABLED = "snippets_enabled"
    const val DEFAULT_CUE = "snippet"
    const val DEFAULT_ENABLED = true
}
