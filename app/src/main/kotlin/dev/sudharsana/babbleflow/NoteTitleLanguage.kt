package dev.sudharsana.babbleflow

/** The language the title button hands to the title service. */
internal object NoteTitleLanguage {
    /**
     * The language the speech step reported, else (only while the language pair is active) the language the recording asked for, else "auto".
     * The requested language matters because on-phone models such as Parakeet and IndicConformer report no language of their own.
     */
    fun of(entry: TranscriptEntry, pairActive: Boolean): String =
        entry.reportedLanguage ?: (if (pairActive) entry.requestedLanguage else null) ?: "auto"
}
