package dev.sudharsana.babbleflow

/**
 * The one switch for the language toggle (design language-toggle section 9). With it off, [LanguagePair.state] is null, every route is captured
 * the way it always was, and stored pair values and recording languages are left alone. The feature is on for every build. The switch stays so a
 * release can turn it off again without removing code. Tests set it explicitly and restore it.
 */
internal object BilingualFlags {
    @Volatile var feature: Boolean = true
}
