package dev.sudharsana.babbleflow

/**
 * One strict pre-check for JSON that comes from outside the phone, run before `org.json` sees it (Drive answers, file backups,
 * model replies).
 *
 * `org.json` is lenient: it takes single quoted strings, `//`, `/* */` and `#` comments, and unquoted text. A scan that only knows
 * double quotes can be fooled by those (`{'q':'"', ...}` hides the nesting that follows), and the recursive parser then overflows
 * the stack. This check refuses `'`, `/` and `#` anywhere outside a double quoted string, never lets the depth go below zero,
 * requires the brackets to balance, and enforces [problem]'s maximum depth, which counts the root object as level 1.
 * Real JSON never needs those three characters outside a string.
 */
internal object JsonGuard {
    const val MAX_DEPTH = 32

    /** Check the complete document before Android's recursive JSON parser sees any of it. */
    fun objectValue(text: String): org.json.JSONObject {
        checkDocument(text)
        return org.json.JSONObject(DepthLimitedTokener(text))
    }

    /** Model output envelopes were historically lenient. Preserve that syntax while
     * enforcing the same actual parser recursion bound, rather than falling through as plain text. */
    fun lenientObjectValue(text: String): org.json.JSONObject = org.json.JSONObject(DepthLimitedTokener(text))

    fun arrayValue(text: String): org.json.JSONArray {
        checkDocument(text)
        return org.json.JSONArray(DepthLimitedTokener(text))
    }

    /** Android accepts lenient unquoted tokens. Bound the parser's actual recursion,
     * even if such a token fools the conservative lexical preflight's quote state. */
    private class DepthLimitedTokener(text: String) : org.json.JSONTokener(text) {
        private var depth = 0
        override fun nextValue(): Any? {
            if (++depth > MAX_DEPTH) throw org.json.JSONException("JSON is too deeply nested")
            return try { super.nextValue() } finally { depth-- }
        }
    }

    private fun checkDocument(text: String) {
        if (problem(text, MAX_DEPTH) != null) throw org.json.JSONException("JSON is malformed or too deeply nested")
    }

    enum class Problem { TOO_DEEP, UNBALANCED, UNSUPPORTED }

    /** The first rule [text] breaks, or null when it is safe to hand to `org.json`. */
    fun problem(text: String, maxDepth: Int): Problem? {
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in text) {
            if (quoted) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
                continue
            }
            when (char) {
                '"' -> quoted = true
                '\'', '/', '#' -> return Problem.UNSUPPORTED
                '{', '[' -> if (++depth > maxDepth) return Problem.TOO_DEEP
                '}', ']' -> if (--depth < 0) return Problem.UNBALANCED
            }
        }
        return if (depth != 0 || quoted) Problem.UNBALANCED else null
    }
}
