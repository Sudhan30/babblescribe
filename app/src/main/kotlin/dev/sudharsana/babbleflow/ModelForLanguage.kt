package dev.sudharsana.babbleflow

import android.content.Context

/** Languages the user chose that [model] cannot transcribe. Empty when they chose Auto detect. */
internal fun missingLanguages(model: Model, chosen: Set<String>): List<String> {
    val gone = chosen - model.languages.toSet()
    return TranscriptionLanguages.ordered(gone).filter { it in gone }
}

/** Whether [model] covers every chosen language; with Auto detect chosen, whether it is multilingual. */
internal fun fitsLanguages(model: Model, chosen: Set<String>): Boolean =
    if (chosen.isEmpty()) model.languages.size > 1 else missingLanguages(model, chosen).isEmpty()

/**
 * Which on-phone model serves one language (design language-toggle section 2, decision D10). Pure: the caller says what is installed and
 * which model is active, so the rule is the same for routing, for the download list and for the checks on screen.
 */
internal object ModelForLanguage {
    /**
     * The active model when it is among [installed], lists [language] and is not multilingual Whisper. Otherwise the installed model that
     * lists [language]: a narrower model first, then the fewest languages (the most specialised), ties broken by catalog order. A wide model only wins when no other installed model lists the language, and among wide models catalog order decides (Whisper first). Null when none lists it.
     */
    fun pick(language: String, installed: List<Model>, active: String?): Model? {
        installed.firstOrNull { it.archive == active && language in it.languages && !isWide(it) }
            ?.let { return it }
        return installed.filter { language in it.languages }
            .minWithOrNull(compareBy<Model>({ isWide(it) }, { if (isWide(it)) 0 else it.languages.size }, { MODEL_CATALOG.indexOfFirst { m -> m.archive == it.archive }.let { i -> if (i < 0) Int.MAX_VALUE else i } }))
    }

    /** Multilingual Whisper and every catalog model marked [Model.wide]: a model that covers many languages but is not the best at any one of them. */
    private fun isWide(m: Model): Boolean = m.wide || LocalTranscriber.multilingualWhisper(m.architecture, m)

    /** The catalog models that are on this phone, in catalog order. */
    fun installed(c: Context): List<Model> = MODEL_CATALOG.filter { ModelDownloader.isInstalled(c, it) }

    /** The archive name of the active model (`model_name`), which may be blank. */
    fun active(c: Context): String = c.appPrefs().getString("model_name", "").orEmpty()

    /** [pick] over what is installed on this phone. */
    fun pickInstalled(c: Context, language: String): Model? = pick(language, installed(c), active(c))

    /** What to download so [language] has a model: nothing when one is installed, else the model [pick] gives over the whole catalog. */
    fun toDownload(c: Context, language: String): Model? =
        if (pickInstalled(c, language) != null) null else pick(language, MODEL_CATALOG, active(c))
}
