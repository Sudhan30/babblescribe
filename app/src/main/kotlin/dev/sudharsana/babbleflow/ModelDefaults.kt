package dev.sudharsana.babbleflow

import android.content.Context

/** The ordered model ids of one preset and one task. The first entry is the preset's default. */
data class DefaultsList(val preset: String, val task: String, val models: List<String>)

/**
 * Bundled model preferences (ADR-0017 section 1). Read from `assets/model-defaults.json`, never fetched. Only the four presets that
 * have a second choice (OpenRouter and Groq, each for speech and for text) have a list; every other preset keeps its one fixed id.
 * `defaultModel` stays pure and keeps reading `ConnectionPreset.speechModel` and `textModel`; a unit test pins each of those to the
 * first entry here. Nothing reads this table during composition. Nothing in the app shows a model id from it.
 */
class ModelDefaults(val version: String, lists: List<DefaultsList>) {
    private val byKey = lists.associateBy { it.preset to it.task }
    val size get() = byKey.size

    /** The ids for [preset] and [task] in preference order, or empty when the preset has no list. Writing and polishing read the text list. */
    fun models(preset: String?, task: Task): List<String> = preset?.let { byKey[it to taskKey(task)]?.models }.orEmpty()

    companion object {
        const val ASSET = "model-defaults.json"
        const val SPEECH = "speech"
        const val TEXT = "text"
        private val TASKS = setOf(SPEECH, TEXT)

        fun taskKey(task: Task) = if (task == Task.SPEECH) SPEECH else TEXT

        /** Throws on a malformed file, so a bad asset fails the test and never a user's step. */
        fun parse(json: String): ModelDefaults {
            val root = JsonGuard.objectValue(json)
            val array = root.getJSONArray("lists")
            val lists = (0 until array.length()).map { i ->
                val e = array.getJSONObject(i)
                val task = e.getString("task")
                require(task in TASKS) { "Unknown task" }
                val ids = e.getJSONArray("models")
                val models = (0 until ids.length()).map { ids.getString(it) }
                require(models.isNotEmpty()) { "Empty model list" }
                require(models.all { it.isNotBlank() && it == it.trim() && !it.endsWith(":free") }) { "Bad model id" }
                require(models.size == models.toSet().size) { "Duplicate model id" }
                DefaultsList(e.getString("preset"), task, models)
            }
            require(lists.size == lists.map { it.preset to it.task }.toSet().size) { "Duplicate list" }
            return ModelDefaults(root.getString("version"), lists)
        }

        fun load(context: Context): ModelDefaults = parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })
    }
}
