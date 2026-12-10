package dev.sudharsana.babbleflow

import org.json.JSONObject

/**
 * The one strict rule for calling a failed call "the service refused the model the step asked for" (ADR-0017 section 4).
 *
 * A failed call counts only when one of these holds. A refusal is a client error: signals 2 and 3 carry no status of their own, but they count
 * at any 4xx status except 429. A 429 and every 5xx answer is never a refusal, whatever its body says: a busy or failing service is not a
 * service that refused the model. (A rejected key, an empty balance and a busy service keep their own words: FlowNotice reads them first.)
 *
 * | # | Signal |
 * |---|---|
 * | 1 | 404, and `error.message`, `error.code`, `error.param` or `detail` contains the step's exact model id |
 * | 2 | `error.code` is exactly `model_not_found`, at a 4xx status other than 429 |
 * | 3 | `error.param` is exactly `model`, at a 4xx status other than 429 |
 * | 4 | a Gemini call answers 404 and its error message names the step's model id (signal 1: Gemini's error has no code or param) |
 * | 5 | a Deepgram call answers 400 or 404 and its `err_msg` names the step's model id |
 *
 * Never a refusal: a plain text or HTML body; any body that says "maximum context length", whatever its other fields say; a body about the
 * account's data policy, guardrails or allowed providers (a privacy setting, not the model, even when it names the model); a language error;
 * a 404 that says "model" and does not name the step's model (an answer about the account's data policy); any 422 that meets neither
 * signal 2 nor 3; every other failure.
 *
 * "Names the model" means the exact id, not a longer id that starts with it: `whisper-large-v3` is not named by `whisper-large-v3-turbo`.
 * A letter, a digit, or one of `- _ / : .` followed by a letter or digit on the far side continues an id. Gemini's `models/` prefix does not.
 *
 * Only a yes or no leaves this object. The body is read for the signals and is never kept, shown, logged or used to pick a model: the
 * refused model is always the step's own stored model id. It runs only on a failed call, over a body that is already read and capped, and
 * it never throws: anything it cannot read is not a refusal.
 */
internal object ModelRefusal {
    /** Which service's body is read: signal 5 belongs to Deepgram only. */
    enum class Service { OPENAI_STYLE, GEMINI, DEEPGRAM }

    private const val MODEL_NOT_FOUND = "model_not_found"
    private const val CONTEXT_LENGTH = "maximum context length"
    private const val GEMINI_PREFIX = "models/"
    /** Words of an answer about the account's own settings. Such an answer is never a refused model, even when it names the model. */
    private val ACCOUNT_SETTINGS = listOf("data policy", "guardrail", "allowed providers")
    private val JOINERS = "-_/:."

    fun strict(status: Int, body: String, model: String, service: Service = Service.OPENAI_STYLE): Boolean = try {
        decide(status, body, model, service)
    } catch (_: Exception) {
        false
    }

    private fun decide(status: Int, body: String, model: String, service: Service): Boolean {
        if (status !in 400..499 || status == 429) return false
        if (body.contains(CONTEXT_LENGTH, ignoreCase = true)) return false
        if (ACCOUNT_SETTINGS.any { body.contains(it, ignoreCase = true) }) return false
        val json = JsonGuard.objectValue(body)
        val error = json.optJSONObject("error")
        val message = text(error?.opt("message"))
        val code = text(error?.opt("code"))
        val param = text(error?.opt("param"))
        val detail = text(json.opt("detail"))
        val errMsg = text(json.opt("err_msg"))
        val errCode = text(json.opt("err_code"))
        if (isLanguageError(message, code, param, detail, errMsg, errCode)) return false
        if (code == MODEL_NOT_FOUND) return true
        if (param == "model") return true
        val id = model.trim().removePrefix(GEMINI_PREFIX)
        if (status == 404 && listOf(message, code, param, detail).any { names(it, id) }) return true
        return service == Service.DEEPGRAM && (status == 400 || status == 404) && names(errMsg, id)
    }

    /**
     * Whether [body] is a JSON error from the service: a JSON object with an `error`, `detail`, `err_msg`, `err_code` or `category` field.
     * A yes or no about the shape of the answer, nothing from the body. It proves the request reached the service's own API, so a 404 with
     * such a body is not a wrong address. It never throws.
     */
    fun jsonError(body: String): Boolean = try {
        val json = JsonGuard.objectValue(body)
        listOf("error", "detail", "err_msg", "err_code", "category").any { json.has(it) && !json.isNull(it) }
    } catch (_: Exception) {
        false
    }

    /** A value of the body as text, or null when it is missing or JSON null. */
    private fun text(value: Any?): String? = if (value == null || value == JSONObject.NULL) null else value.toString()

    private fun isLanguageError(message: String?, code: String?, param: String?, detail: String?, errMsg: String?, errCode: String?): Boolean =
        param.equals("language", ignoreCase = true) ||
            listOf(code, errCode).any { it?.contains("language", ignoreCase = true) == true } ||
            listOf(message, detail, errMsg).any { it?.contains("language", ignoreCase = true) == true }

    /** True when [text] holds [id] as a whole id: not inside a longer one. A blank id names nothing. */
    internal fun names(text: String?, id: String): Boolean {
        if (text == null || id.isBlank()) return false
        var from = 0
        while (true) {
            val at = text.indexOf(id, from)
            if (at < 0) return false
            if (startsId(text, at) && endsId(text, at + id.length)) return true
            from = at + 1
        }
    }

    private fun alnum(c: Char) = c.isLetterOrDigit()

    private fun startsId(text: String, at: Int): Boolean {
        if (at == 0) return true
        val c = text[at - 1]
        if (alnum(c)) return false
        if (c !in JOINERS) return true
        if (c == '/' && text.regionMatches(at - GEMINI_PREFIX.length, GEMINI_PREFIX, 0, GEMINI_PREFIX.length) && (at - GEMINI_PREFIX.length == 0 || !alnum(text[at - GEMINI_PREFIX.length - 1]))) return true
        return at < 2 || !alnum(text[at - 2])
    }

    private fun endsId(text: String, end: Int): Boolean {
        if (end >= text.length) return true
        val c = text[end]
        if (alnum(c)) return false
        if (c !in JOINERS) return true
        return end + 1 >= text.length || !alnum(text[end + 1])
    }
}
