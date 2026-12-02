package dev.sudharsana.babbleflow

/**
 * What this build is allowed to do. The `play` flavor is HTTPS only and hides personal voice (ADR-007 owner decisions);
 * the `oss` flavor keeps the private network HTTP opt in and personal voice. Every gate reads these two values, so a
 * flavor never needs its own copy of a screen or a client.
 */
internal object Distribution {
    val allowPlainHttp: Boolean get() = BuildConfig.ALLOW_PLAIN_HTTP
    val personalVoice: Boolean get() = BuildConfig.PERSONAL_VOICE

    const val HTTPS_ONLY = "This version of BabbleScribe connects over HTTPS only. Use an https:// address, or install the GitHub build for a plain HTTP home network server."
    const val PERSONAL_VOICE_OFF = "Personal voice is not available in this version of BabbleScribe."

    /** Fails closed when this build hides personal voice. Guards the client, so a stray call cannot reach the server. */
    fun requirePersonalVoice() = check(personalVoice) { PERSONAL_VOICE_OFF }

    /** True when [baseUrl] cannot be used here: this build refuses plain HTTP and the saved address is not HTTPS. */
    fun needsHttps(baseUrl: String): Boolean = !allowPlainHttp && baseUrl.isNotBlank() && !baseUrl.trim().startsWith("https://", ignoreCase = true)
}
