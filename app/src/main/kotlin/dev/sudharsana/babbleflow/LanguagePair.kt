package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The two languages of the toggle in order. [last] is the one the next recording starts on unless the user chose another. */
data class PairState(val first: String, val second: String, val last: String) {
    operator fun contains(code: String) = code == first || code == second

    /** The other language of the pair, or null when [code] is not in it. */
    fun other(code: String): String? = when (code) { first -> second; second -> first; else -> null }
}

/**
 * The language pair (design language-toggle section 1). The two languages live in `transcription_languages`; this object adds the on or off
 * switch, which one is Language 1, and the last used language. It is the one reader: [state] follows any write from any writer through a
 * preference listener bound at process start, like [PhoneOnly]. Nothing here repairs a stored value; an invalid combination reads as "no pair".
 */
object LanguagePair {
    const val ON_KEY = "language_pair_on"
    const val FIRST_KEY = "language_pair_first"
    const val LAST_KEY = "language_pair_last"
    private val KEYS = setOf(ON_KEY, FIRST_KEY, LAST_KEY, TranscriptionLanguages.PREF_KEY)

    @Volatile private var prefs: SharedPreferences? = null
    private val mirror = MutableStateFlow<PairState?>(null)
    // Held in a field: SharedPreferences keeps listeners weakly, so a lambda held nowhere would be collected.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == null || key in KEYS) mirror.value = read(p)
    }

    /** Observed by screens and the recording controller. Null while the pair is not active. */
    val state: StateFlow<PairState?> get() = mirror

    /** Binds to the app preferences. Called next to [PhoneOnly.install] when the process starts. */
    fun install(c: Context) = install(c.applicationContext.appPrefs())

    /** Binds to [p]. A seam for tests that have no Context. */
    @VisibleForTesting internal fun install(p: SharedPreferences) {
        if (prefs !== p) {
            prefs?.unregisterOnSharedPreferenceChangeListener(listener)
            prefs = p
            p.registerOnSharedPreferenceChangeListener(listener)
        }
        mirror.value = read(p)
    }

    /** Reads again, for a change that is not a preference write (the feature flag in a test). */
    @VisibleForTesting internal fun refresh() { prefs?.let { mirror.value = read(it) } }

    @VisibleForTesting internal fun reset() {
        prefs?.unregisterOnSharedPreferenceChangeListener(listener)
        prefs = null
        mirror.value = null
    }

    /** The pair as stored right now, read from the preferences and not from [state]. */
    fun current(c: Context): PairState? = read(c.appPrefs())

    /**
     * The whole validity rule: the feature is on, the switch is on, and the set holds exactly two codes that are both known. When
     * `language_pair_first` is not one of the two the order is [TranscriptionLanguages.ordered]; `last` falls back to Language 1.
     */
    internal fun read(p: SharedPreferences): PairState? {
        if (!BilingualFlags.feature || !p.getBoolean(ON_KEY, false)) return null
        val codes = p.getStringSet(TranscriptionLanguages.PREF_KEY, emptySet()).orEmpty()
        if (codes.size != 2 || codes.any { it !in TranscriptionLanguages.CODES }) return null
        val stored = p.getString(FIRST_KEY, null)
        val first = if (stored != null && stored in codes) stored else TranscriptionLanguages.ordered(codes).first { it in codes }
        val second = codes.first { it != first }
        val last = p.getString(LAST_KEY, null)?.takeIf { it == first || it == second } ?: first
        return PairState(first, second, last)
    }

    private fun publish(c: Context) { mirror.value = read(c.appPrefs()) }

    /**
     * Sets both languages, which one is first, and switches the pair on, in one commit. Refuses (and writes nothing) the same code twice
     * or a code that is not known.
     */
    fun setPair(c: Context, first: String, second: String): Boolean {
        if (first == second || first !in TranscriptionLanguages.CODES || second !in TranscriptionLanguages.CODES) return false
        val ok = c.appPrefs().edit().putStringSet(TranscriptionLanguages.PREF_KEY, setOf(first, second)).putString(FIRST_KEY, first)
            .putBoolean(ON_KEY, true).commit()
        publish(c)
        return ok
    }

    fun setOn(c: Context, on: Boolean): Boolean = c.appPrefs().edit().putBoolean(ON_KEY, on).commit().also { publish(c) }

    fun setFirst(c: Context, code: String): Boolean {
        if (code !in TranscriptionLanguages.CODES) return false
        return c.appPrefs().edit().putString(FIRST_KEY, code).commit().also { publish(c) }
    }

    /** Remembers the language of the recording that just ended, on this phone only. */
    fun remember(c: Context, code: String) {
        val p = c.appPrefs()
        if (code !in TranscriptionLanguages.CODES || p.getString(LAST_KEY, null) == code) return
        p.edit().putString(LAST_KEY, code).apply()
        publish(c)
    }
}
