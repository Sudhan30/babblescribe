package dev.sudharsana.babbleflow

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Spike build only: drives the real `:polish` service through [LocalPolishClient] with the pinned catalog file in filesDir/models/polish
 * (named `<id>.litertlm`, pushed by hand). It verifies the file (a full hash on first use), polishes two fixed notes, then forces the deadline
 * watchdog with a 2 second deadline (the process must die and answer TIMEOUT), then polishes again to prove a fresh process starts.
 * Start: adb shell am start -n dev.sudharsana.babblescribe.spike/dev.sudharsana.babbleflow.LocalPolishServiceSpikeActivity
 * Result lines are logged under LocalPolishSvc (fixed sample text only, never user text).
 */
class LocalPolishServiceSpikeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this).apply { setPadding(32, 48, 32, 32); textSize = 12f; text = "Running..." }
        setContentView(ScrollView(this).apply { addView(view) })
        val lines = StringBuilder()
        fun say(s: String) { Log.i(TAG, s); lines.appendLine(s); runOnUiThread { view.text = lines.toString() } }
        CoroutineScope(Dispatchers.Default).launch {
            // Extras: model=e2b|e4b (default e2b), quick=1 runs the five fixed notes only (no forced kill) and leaves the process up for a memory reading.
            val model = if (intent.getStringExtra("model").equals("e4b", true)) LocalPolishModels.GEMMA_4_E4B else LocalPolishModels.GEMMA_4_E2B
            val quick = intent.getStringExtra("quick") == "1"
            val client = LocalPolishClient(applicationContext)
            val t0 = System.nanoTime()
            say("verified=${client.verified(model)} in ${(System.nanoTime() - t0) / 1_000_000} ms")
            val system = PolishPrompts.phone()
            val samples = LocalPolishSpike.SAMPLES
            suspend fun one(label: String, i: Int, deadline: Long) {
                val s = samples[i]; val t = System.nanoTime()
                val r = client.polish(model.id, system, LocalPolishSpike.userMessage(s), LocalPolishPlan.maxOutputTokens(s.text.codePointCount(0, s.text.length)), deadline)
                val verdict = r.reply?.let { LocalPolishSpike.judge(s.text, it.text).first }
                say("$label sample=${s.id} kind=${r.kind} backend=${r.backend} verdict=$verdict ms=${(System.nanoTime() - t) / 1_000_000}")
            }
            if (quick) {
                samples.indices.forEach { one("note", it, 300_000) }
                say("DONE")
                return@launch
            }
            one("first", 0, 100_000)
            one("second", 1, 120_000)
            one("watchdog", 2, 2_000)
            one("afterKill", 1, 240_000)
            say("DONE")
        }
    }
    companion object { const val TAG = "LocalPolishSvc" }
}
