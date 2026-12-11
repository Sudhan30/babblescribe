package dev.sudharsana.babbleflow

import android.content.Context
import androidx.annotation.StringRes

/** The bottom bar items that light up. The record button in the middle is not a destination. */
internal enum class BarItem(val route: String) { HOME("home"), NOTES("history"), SETTINGS("settings") }

/**
 * One row of the routing table. [parents] is the back stack to build under a deep start, [barItem] is the bar item
 * that lights on this screen (null for none), [showsBar] says whether the bar is visible there, and [aliases] are
 * old or alternative `screen` names that open this route.
 */
internal data class Destination(
    val route: String,
    @StringRes val titleRes: Int,
    @StringRes val backRes: Int,
    val parents: List<String>,
    val barItem: BarItem?,
    val showsBar: Boolean,
    val aliases: List<String> = emptyList(),
)

/**
 * Every navigation destination in one place. Route strings equal the legacy screen names so Intent extras
 * ("screen"), shortcuts and the `navigate(String)` callbacks inside screens keep working unchanged.
 * Titles, Back labels, parents, bar items and aliases all come from [destinations]; add a screen there and nowhere else.
 *
 * Provider editor, transcript detail and the settings dialogs are full-screen dialogs owned by their screens;
 * system Back closes them and lands on the screen that opened them, so they are not separate destinations.
 */
internal object Routes {
    const val HOME = "home"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
    const val MODELS = "models"
    /** The Models destination with its optional language filter (language toggle). A plain `models` still matches it. */
    const val LANGUAGE_ARG = "language"
    const val MODELS_PATTERN = "$MODELS?$LANGUAGE_ARG={$LANGUAGE_ARG}"
    const val PROVIDERS = "providers"
    const val FLOW = "flow"
    const val POLISH_FLOW = "polish-flow"
    const val SPEAKER_FLOW = "speaker-flow"
    const val SERVER = "server"
    const val PERSONAL_VOICE = "personal-voice"
    const val BACKUP = "backup"
    const val SETUP = "setup"
    const val STUDIO = "studio"
    const val MEETING = "meeting"
    const val INSIGHTS = "insights"
    const val LICENCES = "licences"
    const val MODEL_LICENCES = "model-licences"
    const val WELCOME = "welcome"
    const val USAGE = "usage"
    const val POLISH_STYLE = "polish-style"
    const val SNIPPETS = "snippets"
    /** The Settings status board steps, in the order a recording travels, then More. */
    const val SPEECH = "speech"
    const val POLISHING = "polishing"
    const val WRITING = "writing"
    const val TYPING = "typing"
    const val MORE = "more"
    const val ADVANCED = "advanced"
    /** One note's detail over History. The id travels as a back stack argument, so it survives process recreation. */
    const val NOTE_ARG = "noteId"
    const val NOTE = "history/{$NOTE_ARG}"

    fun note(id: String): String = "history/${android.net.Uri.encode(id)}"

    /** Models filtered to [language]; a code that is not in [TranscriptionLanguages.CODES] gives the plain Models route. */
    fun models(language: String?): String = if (language != null && language in TranscriptionLanguages.CODES) "$MODELS?$LANGUAGE_ARG=$language" else MODELS

    /** The language of a `models?language=xx` target, or null for any other string or a code that is not known. */
    fun modelsLanguage(target: String?): String? =
        target?.takeIf { it.startsWith("$MODELS?$LANGUAGE_ARG=") }?.substringAfter('=')?.takeIf { it in TranscriptionLanguages.CODES }

    /** The route without its query, so `models?language={language}` compares equal to [MODELS]. */
    fun base(route: String?): String? = route?.substringBefore('?')

    /** One meeting's read only view. The id travels as a back stack argument, like a note's. */
    const val MEETING_VIEW = "meeting-view/{$NOTE_ARG}"
    fun meetingView(id: String): String = "meeting-view/${android.net.Uri.encode(id)}"

    /** A meeting's transcript opened as an ordinary note page (edit, polish, title). [NOTE] hands a meeting over to the meeting view; this route does not. */
    const val MEETING_NOTE = "meeting-note/{$NOTE_ARG}"
    fun meetingNote(id: String): String = "meeting-note/${android.net.Uri.encode(id)}"

    /**
     * True for a concrete in-app target that carries an id: `history/<id>`, `meeting-view/<id>` or `meeting-note/<id>`.
     * These are never names an outside caller may send (see [isKnown]), so [resolve] cannot map them; the app opens them as they are.
     */
    fun isIdTarget(target: String): Boolean = idPrefixes.any { target.startsWith(it) }
    private val idPrefixes = listOf(NOTE, MEETING_VIEW, MEETING_NOTE).map { it.substringBefore('{') }

    private val underSettings = listOf(SETTINGS)

    /** The routing table. An unknown `screen` value is not in it and opens Home. */
    val destinations: List<Destination> = listOf(
        Destination(HOME, R.string.routes_title_home, R.string.routes_back_home, emptyList(), BarItem.HOME, true),
        // "history" is the internal route id of the Notes list. Every earlier name for it, History, Library and Recordings, still opens it.
        Destination(HISTORY, R.string.routes_title_history, R.string.routes_back_history, emptyList(), BarItem.NOTES, true, listOf("recordings", "library", "notes")),
        Destination(NOTE, R.string.routes_title_history, R.string.routes_back_history, listOf(HISTORY), BarItem.NOTES, false),
        Destination(SETTINGS, R.string.routes_title_settings, R.string.routes_back_settings, emptyList(), BarItem.SETTINGS, true),
        Destination(MODELS, R.string.routes_title_models, R.string.routes_back_models, underSettings, BarItem.SETTINGS, true),
        Destination(PROVIDERS, R.string.routes_title_providers, R.string.routes_back_providers, underSettings, null, false, listOf("provider-editor")),
        Destination(FLOW, R.string.routes_title_flow, R.string.routes_back_flow, underSettings, null, false),
        Destination(POLISH_FLOW, R.string.routes_title_polish_flow, R.string.routes_back_polish_flow, underSettings, null, false),
        Destination(SPEAKER_FLOW, R.string.routes_title_speaker_flow, R.string.routes_back_speaker_flow, underSettings, null, false),
        Destination(SERVER, R.string.routes_title_server, R.string.routes_back_server, underSettings, null, false),
        Destination(PERSONAL_VOICE, R.string.routes_title_personal_voice, R.string.routes_back_personal_voice, underSettings, null, false),
        Destination(BACKUP, R.string.routes_title_backup, R.string.routes_back_backup, underSettings, null, false),
        Destination(SETUP, R.string.routes_title_setup, R.string.routes_back_setup, underSettings, null, false),
        Destination(STUDIO, R.string.routes_title_studio, R.string.routes_back_studio, emptyList(), null, true, listOf("playground")),
        Destination(MEETING, R.string.routes_title_meeting, R.string.routes_back_meeting, emptyList(), null, true),
        Destination(MEETING_VIEW, R.string.routes_title_meeting, R.string.routes_back_meeting, emptyList(), null, false),
        Destination(MEETING_NOTE, R.string.routes_title_history, R.string.routes_back_history, listOf(HISTORY), BarItem.NOTES, false),
        Destination(INSIGHTS, R.string.routes_title_insights, R.string.routes_back_insights, emptyList(), BarItem.NOTES, true),
        Destination(LICENCES, R.string.routes_title_licences, R.string.routes_back_licences, underSettings, null, false),
        Destination(MODEL_LICENCES, R.string.routes_title_model_licences, R.string.routes_back_model_licences, underSettings, null, false),
        Destination(WELCOME, R.string.routes_title_welcome, R.string.routes_back_welcome, underSettings, null, false),
        Destination(USAGE, R.string.routes_title_usage, R.string.routes_back_usage, underSettings, null, false),
        Destination(POLISH_STYLE, R.string.routes_title_polish_style, R.string.routes_back_polish_style, underSettings, null, false),
        Destination(SNIPPETS, R.string.routes_title_snippets, R.string.routes_back_snippets, underSettings, null, false),
        // The step screens. Their aliases are the old names of the screens now reached from inside each step: an outside link
        // with an old name lands on the step. Inside the app those screens are still real routes (see [resolveInternal]).
        Destination(SPEECH, R.string.routes_title_speech, R.string.routes_back_speech, underSettings, BarItem.SETTINGS, true, listOf(WELCOME, FLOW, SPEAKER_FLOW)),
        Destination(POLISHING, R.string.routes_title_polishing, R.string.routes_back_polishing, underSettings, BarItem.SETTINGS, true, listOf(POLISH_STYLE, POLISH_FLOW)),
        Destination(WRITING, R.string.routes_title_writing, R.string.routes_back_writing, underSettings, BarItem.SETTINGS, true),
        Destination(TYPING, R.string.routes_title_typing, R.string.routes_back_typing, underSettings, BarItem.SETTINGS, true, listOf(SNIPPETS)),
        Destination(MORE, R.string.routes_title_more, R.string.routes_back_more, underSettings, BarItem.SETTINGS, true),
        Destination(ADVANCED, R.string.settings_more_advanced_title, R.string.routes_back_advanced, underSettings, BarItem.SETTINGS, true),
    )

    private val byRoute: Map<String, Destination> = destinations.associateBy { it.route }
    /** Names an outside caller may send: every route except a note, a meeting view or Advanced (which holds a privacy switch) plus every alias. */
    private val byExternalName: Map<String, String> = run {
        val outside = destinations.filter { it.route != NOTE && it.route != MEETING_VIEW && it.route != MEETING_NOTE && it.route != ADVANCED }
        // Aliases go last so an alias wins over a route of the same name: the old "flow" lands on the Speech step. "models" is not an alias: it opens Models.
        outside.associate { it.route to it.route } + outside.flatMap { d -> d.aliases.map { it to d.route } }
    }
    /** Route names the app itself navigates to; an old name that now has a step screen is still a real screen inside the app. */
    private val internalNames: Set<String> = byRoute.keys - NOTE - MEETING_VIEW - MEETING_NOTE

    /** The table row for [route] (a `models?language=xx` target counts as Models); Home for anything else. */
    fun destination(route: String?): Destination = byRoute[base(route)] ?: byRoute.getValue(HOME)

    /** Destinations with a bottom-bar item of their own; they share one back stack with Home at its root. */
    val tabs: List<String> = BarItem.entries.map { it.route }
    /** Screens that show the bottom bar. */
    val withBottomBar: Set<String> = destinations.filter { it.showsBar }.map { it.route }.toSet()

    /** Names an external Intent may ask for: the route names plus the legacy aliases. */
    fun isKnown(screen: String?): Boolean = screen != null && (screen in byExternalName || modelsLanguage(screen) != null)

    /** Maps any legacy screen string to a destination; unknown values fall back to Home. */
    fun resolve(screen: String): String = if (modelsLanguage(screen) != null) screen else byExternalName[screen] ?: HOME

    /** For the app's own navigation: a route name is kept as it is, so Models opens Models. Anything else resolves like an outside name. */
    fun resolveInternal(target: String): String = if (target in internalNames || modelsLanguage(target) != null) target else resolve(target)

    /** The back stack to build under a deep start, so Back from a deep link walks up instead of exiting. */
    fun parents(route: String): List<String> = byRoute[base(route)]?.parents.orEmpty()

    fun title(context: Context, route: String?): String = context.getString(destination(route).titleRes)

    /** Lower case destination name for "Back to ..." descriptions. */
    fun backLabel(context: Context, route: String?): String = context.getString(destination(route).backRes)

    /** The bar item that lights on [route], or null when none does. */
    fun barItem(route: String?): BarItem? = byRoute[base(route)]?.barItem
}
