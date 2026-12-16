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

/**
 * What the one tap offers for a step whose model a service refused (ADR-0017 section 5).
 * [nextModel] is the first entry in the bundled preference list (or the preset's fixed default) that is not the step's refused model,
 * or null when the app knows no other model for that service (the button then says "Choose a model" and opens the step's model picker).
 */
internal data class RefusedModelAction(
    val step: FlowStep,
    val task: Task,
    val connection: Connection,
    val nextModel: String?,
) {
    fun notice(c: Context): String = c.getString(R.string.model_refused_notice, connection.name)
    fun buttonLabel(c: Context): String =
        if (nextModel != null) c.getString(R.string.model_refused_use, friendlyModelName(nextModel))
        else c.getString(R.string.rerun_choose_model)
    /** Switches the step to [nextModel]. False when the flow refuses it (the model is already held, the step is gone): nothing changes then. */
    fun applyNext(c: Context): Boolean {
        val model = nextModel ?: return false
        return apply(c, model, step.language)
    }

    /** Switches the step to [model] (and [language] for speech). False when the flow refuses it: nothing changes then. */
    fun apply(c: Context, model: String, language: String?): Boolean = runCatching {
        if (task == Task.SPEECH) SpeechFlows.updateStep(c, step.id, model, language ?: step.language)
        else PolishFlows.updateStep(c, step.id, model)
    }.isSuccess
}

internal fun refusedModelAction(c: Context, stepId: String?, task: Task): RefusedModelAction? {
    if (stepId.isNullOrBlank()) return null
    val step = (if (task == Task.SPEECH) SpeechFlows.load(c).steps else PolishFlows.load(c).steps).firstOrNull { it.id == stepId }
        ?: return null
    if (step.isPhone) return null
    val connection = Connections.all(c).firstOrNull { it.id == step.target } ?: return null
    val preset = connectionPresetFor(connection)?.title
    val bundled = runCatching { ModelDefaults.load(c).models(preset, task) }.getOrDefault(emptyList())
    val candidates = bundled.ifEmpty { listOfNotNull(defaultModel(connection, task).takeIf { it.isNotBlank() }) }
    val refused = step.model.trim()
    // A model the flow already holds for this connection (and language, for speech) cannot be applied: updateStep refuses a duplicate, even a switched off one.
    val held = if (task == Task.SPEECH) {
        SpeechFlows.load(c).steps.filter { it.id != step.id && it.target == step.target && it.language == step.language }.map { it.model }
    } else {
        PolishFlows.load(c).steps.filter { it.id != step.id && it.target == step.target }.map { it.model }
    }.toSet()
    val nextModel = candidates.firstOrNull { it != refused && it !in held }
    return RefusedModelAction(step, task, connection, nextModel)
}

/**
 * In-memory handoff from the floating mic or voice keyboard to the app's refused-model dialog (ADR-0017 section 5).
 * Never travels in an exported Intent.
 */
internal object OpenRefusedStep {
    data class Request(val stepId: String, val task: Task)
    @Volatile private var pending: Request? = null
    fun request(stepId: String, task: Task) { synchronized(this) { pending = Request(stepId, task) } }
    fun take(): Request? = synchronized(this) { pending.also { pending = null } }
}
