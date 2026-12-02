package dev.sudharsana.babbleflow

/** How a key compares with a provider's usual key shape. */
sealed interface ShapeVerdict {
    /** The key fits the preset's shape. */
    object Matches : ShapeVerdict
    /** The preset has no shape, or the key fits no preset's shape: nothing to warn about, nothing confirmed. */
    object Unknown : ShapeVerdict
    /** The key does not fit this preset but fits [other]'s shape. */
    data class LooksLike(val other: ConnectionPreset) : ShapeVerdict
    /** The preset has a shape and the key fits no preset's shape. */
    object DoesNotMatch : ShapeVerdict
}

/** Pure helpers for a pasted API key. Nothing here logs or stores the key. */
object KeyCleaner {
    /** The most characters [maskedPreview] ever shows of a key. */
    const val PREVIEW_MAX = 10
    private const val HEAD = 6
    private const val TAIL = 4
    private val QUOTES = "\"'`“”‘’"
    private val WHITESPACE = Regex("[\\s\\u00A0\\u200B\\u200C\\u200D\\uFEFF]+")
    private val BEARER = Regex("^bearer", RegexOption.IGNORE_CASE)

    /**
     * Removes surrounding quotes, a leading `Bearer `, and every space and line break (a key is one token, and a copy often brings a trailing newline
     * or a wrapped line). The order matters: a quoted `"Bearer sk-..."` loses the quotes first.
     */
    fun clean(raw: String): String {
        var text = raw.trim { it.isWhitespace() || it in QUOTES }
        val bearer = BEARER.find(text)
        if (bearer != null && text.length > bearer.value.length && text[bearer.value.length].isWhitespace()) text = text.substring(bearer.value.length)
        return WHITESPACE.replace(text, "").trim { it in QUOTES }
    }

    /**
     * A short look at what landed, such as `sk-or-…a1f3`: the first 6 and the last 4 characters. Never more than [PREVIEW_MAX] characters of the key
     * are shown, and a key too short to hide a middle shows only its first 2 characters.
     */
    fun maskedPreview(key: String): String {
        val k = key.trim()
        if (k.isEmpty()) return ""
        if (k.length < HEAD + TAIL + 4) return k.take(2) + "…"
        return k.take(HEAD) + "…" + k.takeLast(TAIL)
    }

    /** Whether [key] fits [preset]'s shape, or fits another preset's instead. Looks only at the text; never decides whether the key works. */
    fun shapeVerdict(preset: ConnectionPreset?, key: String, presets: List<ConnectionPreset> = CONNECTION_PRESETS): ShapeVerdict {
        val shape = preset?.keyShape ?: return ShapeVerdict.Unknown
        val k = key.trim()
        if (shape.containsMatchIn(k)) return ShapeVerdict.Matches
        val other = presets.firstOrNull { it.title != preset.title && it.keyShape?.containsMatchIn(k) == true }
        return if (other != null) ShapeVerdict.LooksLike(other) else ShapeVerdict.DoesNotMatch
    }
}
