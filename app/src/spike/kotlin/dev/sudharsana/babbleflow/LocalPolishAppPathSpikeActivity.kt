package dev.sudharsana.babbleflow

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Spike build only: runs the SHIPPED path of the This phone step, not the engine harness: the polishing flow with a phone step, the route capture, the
 * production `AndroidDictationCleaner`, `LocalPhoneStep`, `LocalPolishClient`, the `:polish` service and the engine. Needs the pinned model at
 * filesDir/models/polish/<id>.litertlm, pushed by hand. Extras: `model=e2b|e4b` (default e4b: the phone is reported as 6 GiB for e2b, 12 GiB for e4b),
 * `set=short|long|all` (default short), `backend=cpu` (remember CPU first, for an emulator). Result lines go to the log under LocalPolishApp: language, outcome, sections, timing and the polished text of
 * the FIXED sample notes (never user text).
 * adb shell am start -n dev.sudharsana.babblescribe.spike/dev.sudharsana.babbleflow.LocalPolishAppPathSpikeActivity --es model e4b
 */
class LocalPolishAppPathSpikeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this).apply { setPadding(32, 48, 32, 32); textSize = 12f; text = "Running..." }
        setContentView(ScrollView(this).apply { addView(view) })
        val lines = StringBuilder()
        fun say(s: String) { Log.i(TAG, s); lines.appendLine(s); runOnUiThread { view.text = lines.toString() } }
        val e2b = intent.getStringExtra("model").equals("e2b", true)
        val set = intent.getStringExtra("set") ?: "short"
        CoroutineScope(Dispatchers.Default).launch {
            val gib = 1024L * 1024 * 1024
            LocalPhoneModel.deviceProvider = { LocalPolishDevice(listOf("arm64-v8a", "x86_64"), (if (e2b) 6 else 12) * gib, 50 * gib) }
            // The emulator's software Vulkan hangs a GPU engine instead of failing it, so the check starts on CPU: the same remembered choice the service reads.
            if (intent.getStringExtra("backend").equals("cpu", true))
                getSharedPreferences("local_polish_backend", MODE_PRIVATE).edit().clear().putString("${BuildConfig.VERSION_CODE}|${android.os.Build.FINGERPRINT}", "CPU").commit()
            PolishFlows.save(applicationContext, PolishFlow(1, true, listOf(FlowStep(PHONE_TARGET, addedAt = 0, id = "phone-polish"))))
            val route = CleanupRouting.capture(applicationContext)
            if (route == null || !route.phoneModel) { say("no phone route"); return@launch }
            say("route model=${route.model} id=${route.phoneModelId}")
            val cleaner = AndroidDictationCleaner(applicationContext)
            val notes = LocalPolishSpike.SAMPLES.map { it.id to (it.language to it.text) } + if (set == "long" || set == "all") longNotes() else emptyList()
            val chosen = if (set == "long") notes.filter { it.first.endsWith("-long") } else if (set == "all") notes else notes.filter { !it.first.endsWith("-long") }
            for ((id, pair) in chosen) {
                val (language, text) = pair
                val t = System.nanoTime()
                val result = cleaner.clean(CleanupDocument({ sequenceOf(text) }), route, language, emptyList()) { }
                val verdict = if (result.outcome == "cleaned" || result.outcome == "empty") "polished" else result.outcome
                say("note=$id lang=$language outcome=${result.outcome} sections=${result.cleanedSections}/${result.totalSections} style=${result.style} ms=${(System.nanoTime() - t) / 1_000_000} warning=${result.warning}")
                say("  in : ${text.take(160)}")
                say("  out: ${result.text.take(160)}  [$verdict]")
            }
            say("DONE")
        }
    }

    /** Longer fixed notes (a few hundred characters) in the scripts of the check, to make the cutting and the joining visible. */
    private fun longNotes(): List<Pair<String, Pair<String, String>>> = listOf(
        "en-long" to ("en" to "Um so I wanted to follow up on the meeting we had on Monday, uh, we agreed to move the review to Thursday, no sorry, Friday morning, and I will send the draft to Priya before that so she has time to read it. Also please remember to book the room for ten people, not twelve. ".repeat(2)),
        "ta-long" to ("ta" to "அம் நாளைக்கு காலைல பத்து மணிக்கு மீட்டிங் இருக்கு, இல்ல, பதினொரு மணிக்கு, அதுக்கு முன்னாடி அந்த அறிக்கையை அனுப்பிடுங்க. உம் அப்புறம் அறைக்கு பத்து பேர், பன்னிரண்டு பேர் இல்ல, முன்பதிவு செய்யுங்க. ".repeat(2)),
        "hi-long" to ("hi" to "उम तो कल सुबह हम दस बजे मिलेंगे, नहीं नहीं, ग्यारह बजे, और रिपोर्ट पहले ही भेज देना। अं और कमरा दस लोगों के लिए बुक कर देना, बारह नहीं। ".repeat(2)),
        "ar-long" to ("ar" to "اممم غدا سنجتمع في الساعة العاشرة صباحا، لا، الحادية عشرة، وأرجو أن ترسل التقرير قبل ذلك. ااا واحجز القاعة لعشرة أشخاص، لا لاثني عشر. ".repeat(2)),
        "zh-long" to ("zh" to "嗯我们明天早上十点见面，不对，十一点，请在那之前把报告发给我。呃还有请订一个能坐十个人的房间，不是十二个。".repeat(3)),
    )

    companion object { const val TAG = "LocalPolishApp" }
}
