package dev.sudharsana.babbleflow

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread
/**
 * Spike build only entry for the on phone polishing measurement (design onphone-polishing, PR 3). It runs in the `:polish` process, like the
 * engine will, so the memory it reports is the engine's own. Start it with adb:
 *
 *     adb shell am start -n dev.sudharsana.babblescribe.spike/dev.sudharsana.babbleflow.LocalPolishSpikeActivity --es backend gpu
 *
 * Extras: `backend` is `cpu` (default) or `gpu`; `deadline` is seconds per note (default 300); `model` is a file name inside filesDir/models/polish (default gemma-4-E2B-it.litertlm, the Hugging Face file name).
 * The result is written to filesDir/polish-spike/result-<backend>.json and logged under the tag LocalPolishSpike.
 */
class LocalPolishSpikeActivity : Activity() {
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = TextView(this).apply { setTextIsSelectable(true); setPadding(32, 48, 32, 32); textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        setContentView(ScrollView(this).apply { addView(view) })
        val backend = if (intent.getStringExtra("backend").equals("gpu", true)) LocalPolishBackend.GPU else LocalPolishBackend.CPU
        // A bare file name only: the extra can never point outside the models folder.
        val name = intent.getStringExtra("model")?.takeIf { it.isNotBlank() && it == File(it).name } ?: DEFAULT_MODEL
        val deadlineMs = intent.getIntExtra("deadline", (LocalPolishSpike.DEADLINE_MS / 1000).toInt()).coerceIn(5, 3600) * 1000L
        val model = File(filesDir, "models/polish/$name")
        if (!model.isFile) {
            show("No model file at ${model.path}\nPush it first (docs/designs/onphone-polishing.md, section Spike results).")
            return
        }
        show("Running on ${backend.name}. Loading ${model.name} (${model.length()} bytes). Do not leave this screen.")
        thread(name = "polish-spike") {
            val report = LocalPolishSpike.run(
                LiteRtLocalPolish, BuildConfig.LITERTLM_VERSION, model.path, model.length(), backend,
                File(cacheDir, "litertlm").apply { mkdirs() }.path, { read() }, deadlineMs = deadlineMs,
            )
            val json = LocalPolishSpike.toJson(report, device()).toString(2)
            File(filesDir, "polish-spike").apply { mkdirs() }.resolve("result-${backend.name.lowercase()}.json").writeText(json)
            val text = LocalPolishSpike.summary(report)
            Log.i(TAG, "RESULT_JSON $json")
            text.lines().forEach { Log.i(TAG, it) }
            runOnUiThread { show(text) }
        }
    }

    private fun show(text: String) { view.text = text }

    private fun read(): LocalPolishSpike.Reading {
        val status = runCatching { File("/proc/self/status").readLines() }.getOrDefault(emptyList())
        fun kb(key: String) = status.firstOrNull { it.startsWith("$key:") }?.filter { it.isDigit() }?.toLongOrNull()
        val battery: Intent? = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return LocalPolishSpike.Reading(
            peakRssKb = kb("VmHWM"), rssKb = kb("VmRSS"),
            thermalStatus = (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus,
            batteryTempTenthsC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE },
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else null,
        )
    }

    private fun device(): JSONObject {
        val info = ActivityManager.MemoryInfo().also { (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        return JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "").put("totalMemBytes", info.totalMem).put("availMemBytes", info.availMem)
            .put("process", android.app.Application.getProcessName()).put("fingerprint", Build.FINGERPRINT)
    }

    companion object {
        const val TAG = "LocalPolishSpike"
        const val DEFAULT_MODEL = "gemma-4-E2B-it.litertlm"
    }
}
