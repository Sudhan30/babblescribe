package dev.sudharsana.babbleflow

import org.json.JSONArray
import org.json.JSONObject

/**
 * Spike build only measurement of the on phone polishing engine (design onphone-polishing, PR 3). It loads a model file that was pushed by hand,
 * runs the Light prompt plus the phone script rule over a few fixed notes, and judges each answer with the same [FaithfulCleanup.validate]
 * (which runs [ScriptGuard]) that a cloud answer goes through. Nothing here ships: this file lives in the spike source set.
 */
object LocalPolishSpike {
    /** The memory and heat readings the harness takes. The activity reads the real process; tests give a fake. */
    data class Reading(val peakRssKb: Long?, val rssKb: Long?, val thermalStatus: Int?, val batteryTempTenthsC: Int?, val batteryPercent: Int?)
    fun interface Probe { fun read(): Reading }

    data class Sample(val id: String, val language: String, val text: String)
    data class SampleResult(
        val sample: Sample, val ok: Boolean, val error: String?, val firstTokenMs: Long?, val totalMs: Long?,
        val decodeTokens: Int?, val tokensPerSecond: Double?, val rawOutput: String?, val verdict: String?, val polished: String?,
    )
    data class Report(
        val library: String, val modelPath: String, val modelBytes: Long, val requested: LocalPolishBackend, val used: LocalPolishBackend?,
        val loadMs: Long?, val loadError: String?, val before: Reading, val afterLoad: Reading?, val after: Reading, val results: List<SampleResult>,
    )

    /** Fixed notes with fillers and one self correction each, in the languages the design tests. */
    val SAMPLES = listOf(
        Sample("en", "en", "Um so tomorrow, uh, I think we should move the review to Thursday, no sorry, Friday morning, and uh send the draft to Priya before that."),
        Sample("ta", "ta", "அம் நாளைக்கு காலைல பத்து மணிக்கு மீட்டிங் இருக்கு, இல்ல, பதினொரு மணிக்கு, அதுக்கு முன்னாடி அந்த அறிக்கையை அனுப்பிடுங்க."),
        Sample("hi", "hi", "उम तो कल सुबह हम दस बजे मिलेंगे, नहीं नहीं, ग्यारह बजे, और अहम रिपोर्ट पहले ही भेज देना।"),
        Sample("ar", "ar", "اممم غدا سنجتمع في الساعة العاشرة صباحا، لا، الحادية عشرة، وأرجو أن ترسل التقرير قبل ذلك."),
        Sample("mixed", "ta", "நாளைக்கு Monday morning ஒரு team meeting இருக்கு, um, project update பத்தி பேசணும், அப்புறம் budget sheet-ஐ Rahul கிட்ட share பண்ணிடு."),
    )

    /** The request body the connections get (AndroidDictationCleaner.request): one section, no context. */
    fun userMessage(sample: Sample): String =
        JSONObject().put("target", sample.text).put("before_context", "").put("after_context", "")
            .put("language", sample.language).put("dictionary", JSONArray()).toString()

    /** Per note. A slow phone or an emulator needs minutes for the first note; a hang must still end. */
    const val DEADLINE_MS = 300_000L

    /** The budget the phone step uses: about two tokens per character plus room (a smaller one cancelled Indic answers). */
    fun tokenBudget(sample: Sample): Int = LocalPolishPlan.maxOutputTokens(sample.text.codePointCount(0, sample.text.length))

    /** "accepted" with the polished text, or "refused" with the guard's own reason. */
    fun judge(raw: String, output: String): Pair<String, String> =
        try { "accepted" to FaithfulCleanup.validate(raw, output) } catch (e: IllegalArgumentException) { "refused" to (e.message ?: "refused") }

    fun run(
        loader: LocalPolishLoader, library: String, modelPath: String, modelBytes: Long, backend: LocalPolishBackend,
        cacheDir: String, probe: Probe, samples: List<Sample> = SAMPLES, deadlineMs: Long = DEADLINE_MS, clock: () -> Long = System::nanoTime,
    ): Report {
        val before = probe.read()
        val loadStart = clock()
        val engine = try { loader.load(modelPath, backend, cacheDir, false) } catch (e: Throwable) {
            return Report(library, modelPath, modelBytes, backend, null, null, "${e.javaClass.simpleName}: ${e.message}", before, null, probe.read(), emptyList())
        }
        val loadMs = (clock() - loadStart) / 1_000_000
        engine.use {
            val afterLoad = probe.read()
            val system = PolishPrompts.phone()
            val results = samples.map { sample ->
                try {
                    val reply = engine.polish(system, userMessage(sample), tokenBudget(sample), deadlineMs)
                    val (verdict, polished) = judge(sample.text, reply.text)
                    SampleResult(sample, true, null, reply.firstTokenMs, reply.totalMs, reply.decodeTokens, reply.tokensPerSecond, reply.text, verdict, polished)
                } catch (e: Throwable) {
                    SampleResult(sample, false, "${e.javaClass.simpleName}: ${e.message}", null, null, null, null, null, null, null)
                }
            }
            return Report(library, modelPath, modelBytes, backend, engine.backend, loadMs, null, before, afterLoad, probe.read(), results)
        }
    }

    private fun JSONObject.reading(r: Reading?): JSONObject = put("peakRssKb", r?.peakRssKb ?: JSONObject.NULL).put("rssKb", r?.rssKb ?: JSONObject.NULL)
        .put("thermalStatus", r?.thermalStatus ?: JSONObject.NULL).put("batteryTempTenthsC", r?.batteryTempTenthsC ?: JSONObject.NULL)
        .put("batteryPercent", r?.batteryPercent ?: JSONObject.NULL)

    fun toJson(report: Report, device: JSONObject): JSONObject = JSONObject()
        .put("library", report.library).put("device", device).put("model", JSONObject().put("path", report.modelPath).put("bytes", report.modelBytes))
        .put("backendRequested", report.requested.name).put("backendUsed", report.used?.name ?: JSONObject.NULL)
        .put("loadMs", report.loadMs ?: JSONObject.NULL).put("loadError", report.loadError ?: JSONObject.NULL)
        .put("before", JSONObject().reading(report.before)).put("afterLoad", JSONObject().reading(report.afterLoad)).put("after", JSONObject().reading(report.after))
        .put("samples", JSONArray(report.results.map { r ->
            JSONObject().put("id", r.sample.id).put("language", r.sample.language).put("input", r.sample.text).put("ok", r.ok)
                .put("error", r.error ?: JSONObject.NULL).put("firstTokenMs", r.firstTokenMs ?: JSONObject.NULL).put("totalMs", r.totalMs ?: JSONObject.NULL)
                .put("decodeTokens", r.decodeTokens ?: JSONObject.NULL).put("tokensPerSecond", r.tokensPerSecond ?: JSONObject.NULL)
                .put("verdict", r.verdict ?: JSONObject.NULL).put("polished", r.polished ?: JSONObject.NULL).put("rawOutput", r.rawOutput ?: JSONObject.NULL)
        }))

    /** The screen text: the numbers first, then each note's input and answer. */
    fun summary(report: Report): String = buildString {
        appendLine("LiteRT LM ${report.library}, backend requested ${report.requested}, used ${report.used ?: "none"}")
        if (report.loadError != null) { appendLine("LOAD FAILED: ${report.loadError}"); return@buildString }
        appendLine("load ${report.loadMs} ms, peak RSS ${report.after.peakRssKb?.div(1024)} MB, RSS now ${report.after.rssKb?.div(1024)} MB")
        appendLine("thermal ${report.before.thermalStatus} to ${report.after.thermalStatus}, battery temp ${report.before.batteryTempTenthsC?.div(10.0)} to ${report.after.batteryTempTenthsC?.div(10.0)} C, battery ${report.before.batteryPercent} to ${report.after.batteryPercent} percent")
        report.results.forEach { r ->
            appendLine()
            if (!r.ok) { appendLine("[${r.sample.id}] ERROR ${r.error}"); return@forEach }
            appendLine("[${r.sample.id}] first token ${r.firstTokenMs} ms, total ${r.totalMs} ms, ${r.decodeTokens ?: "?"} tokens, ${r.tokensPerSecond?.let { "%.1f".format(it) } ?: "?"} tokens/s, ${r.verdict}")
            appendLine("in:  ${r.sample.text}")
            appendLine("out: ${if (r.verdict == "accepted") r.polished else "${r.rawOutput}  <- refused: ${r.polished}"}")
        }
    }
}
