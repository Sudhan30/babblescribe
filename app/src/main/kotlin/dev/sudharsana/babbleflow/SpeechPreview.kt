package dev.sudharsana.babbleflow

import android.content.Context

/** Where a take goes, named for the badge: a private connection (own network, or the paired GPU server) is never called cloud. */
internal enum class PreviewRoute {
    PHONE, GPU_SERVER, OWN_NETWORK, CLOUD;

    companion object {
        /** [connection] is null for a step whose connection is gone, which counts as cloud: nothing proves it stays private. */
        fun of(phone: Boolean, connection: Connection?): PreviewRoute = when {
            phone -> PHONE
            connection == null -> CLOUD
            connection.id == PAIRED_SERVER_ID -> GPU_SERVER
            connection.isPrivate() -> OWN_NETWORK
            else -> CLOUD
        }
    }
}

/**
 * Where the next take would go, read from the speech flow without changing it: the language hint and whether the step the take starts on is
 * on this phone. Shown by the keyboard chip and the recording badge. Holds no key, address or provider name.
 */
internal data class SpeechPreview(val language: String, val onPhone: Boolean, val route: PreviewRoute = if (onPhone) PreviewRoute.PHONE else PreviewRoute.CLOUD) {
    /** Language code to show: "EN", or null for auto detect. */
    val tag: String? get() = language.takeIf { it.isNotBlank() && !it.equals("auto", true) }?.substringBefore('-')?.substringBefore('_')?.uppercase()

    companion object {
        /** The read the Recorder badge runs off the main thread. A test swaps it to hold the read; production never does. */
        internal var recorderRead: (Context, String?, Boolean) -> SpeechPreview? = { c, language, privateSession -> read(c, language, privateSession) }

        /** The class of a step, as the badge names it. A step whose connection is gone never runs, so it never reaches the badge. */
        private fun routeOf(cls: StepClass?) = when (cls) {
            StepClass.PHONE -> PreviewRoute.PHONE
            StepClass.PAIRED_SERVER -> PreviewRoute.GPU_SERVER
            StepClass.OWN_NETWORK -> PreviewRoute.OWN_NETWORK
            else -> PreviewRoute.CLOUD
        }

        fun read(c: Context): SpeechPreview? = read(c, null)

        /**
         * Where a take in [language] would go: the step the function says the take starts on ([SpeechFlows.choice]), with the step language filters and
         * the model language rule applied for a captured language. A null [language] reads an ordinary take. Used while the language toggle is on, so the
         * badge follows the shown language; [privateSession] passes over a step that sits out private sessions.
         */
        fun read(c: Context, language: String?, privateSession: Boolean = false): SpeechPreview? {
            val step = runCatching { SpeechFlows.choice(c, language, privateSession) }.getOrNull() ?: return null
            val runs = step.runs ?: return null
            val tag = if (language == null) runs.language else runs.language.takeUnless { it.equals("auto", true) } ?: language
            return SpeechPreview(tag, step.runsClass == StepClass.PHONE, routeOf(step.runsClass))
        }
    }
}
