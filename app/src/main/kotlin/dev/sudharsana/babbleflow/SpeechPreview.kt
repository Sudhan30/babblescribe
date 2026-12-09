package dev.sudharsana.babbleflow

import android.content.Context

/** Where a take goes, named for the badge: a private connection (own network, or the paired GPU server) is never called cloud. */
internal enum class PreviewRoute {
    PHONE, GPU_SERVER, OWN_NETWORK, CLOUD;

    companion object {
        fun of(c: Context, step: FlowStep): PreviewRoute = of(step.isPhone, Connections.get(c, step.target))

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
 * Where the next take would go, read from the speech flow without changing it: the language hint and whether the first step that
 * can run is on this phone. Shown by the keyboard chip and the recording badge. Holds no key, address or provider name.
 */
internal data class SpeechPreview(val language: String, val onPhone: Boolean, val route: PreviewRoute = if (onPhone) PreviewRoute.PHONE else PreviewRoute.CLOUD) {
    /** Language code to show: "EN", or null for auto detect. */
    val tag: String? get() = language.takeIf { it.isNotBlank() && !it.equals("auto", true) }?.substringBefore('-')?.substringBefore('_')?.uppercase()

    companion object {
        /** The read the Recorder badge runs off the main thread. A test swaps it to hold the read; production never does. */
        internal var recorderRead: (Context, String?) -> SpeechPreview? = { c, language -> read(c, language) }

        fun read(c: Context): SpeechPreview? =
            runCatching { SpeechFlows.firstRunnable(c) }.getOrNull()?.let { SpeechPreview(it.language, it.isPhone, PreviewRoute.of(c, it)) }

        /**
         * Where a take in [language] would go: the step language filters and the model language rule apply ([SpeechFlows.firstRunnable] with a language).
         * A null [language] is [read] as before. Used while the language toggle is on, so the badge follows the shown language.
         */
        fun read(c: Context, language: String?): SpeechPreview? =
            if (language == null) read(c)
            else runCatching { SpeechFlows.firstRunnable(c, language) }.getOrNull()?.let { SpeechPreview(it.language.takeUnless { l -> l.equals("auto", true) } ?: language, it.isPhone, PreviewRoute.of(c, it)) }
    }
}
