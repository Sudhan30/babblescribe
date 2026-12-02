package dev.sudharsana.babbleflow

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Spike build only (onphone-speed S3b): runs every passage twice on one loaded engine, once on a plain conversation and once on a copy of the saved
 * instructions, and writes both answers with their times, so equal output and the time saved can be read off. It also reads the memory of the
 * process and of the phone after load, after a plain request, and after the first reuse request (template plus one copy).
 * A foreground service in the `:polish` process (like the engine), so it never takes the screen and survives the user switching apps. Start it with adb:
 *
 *     adb shell am start-foreground-service -n dev.sudharsana.babblescribe.spike/dev.sudharsana.babbleflow.LocalPolishReuseSpikeService --es backend gpu --es model gemma-4-E4B-it.litertlm --es style polished
 *
 * Extras: `backend` cpu|gpu, `model` a file name in filesDir/models/polish, `style` light|polished (default light), `deadline` seconds per request.
 * Passages: filesDir/polish-spike/passages.json, an array of {id, language, input}. Result: filesDir/polish-spike/reuse-<backend>-<model>-<style>.json.
 */
class LocalPolishReuseSpikeService : android.app.Service() {
    override fun onBind(intent: android.content.Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("spike", "Spike", android.app.NotificationManager.IMPORTANCE_MIN))
        val note = android.app.Notification.Builder(this, "spike").setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("Reuse measurement running").build()
        startForeground(1, note, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val backend = if (intent?.getStringExtra("backend").equals("gpu", true)) LocalPolishBackend.GPU else LocalPolishBackend.CPU
        val name = intent?.getStringExtra("model")?.takeIf { it.isNotBlank() && it == File(it).name } ?: "gemma-4-E4B-it.litertlm"
        val styleId = if (intent?.getStringExtra("style").equals("polished", true)) PolishStyles.POLISHED else PolishStyles.LIGHT
        val deadlineMs = (intent?.getIntExtra("deadline", 300) ?: 300).coerceIn(5, 3600) * 1000L
        val model = File(filesDir, "models/polish/$name")
        val passagesFile = File(filesDir, "polish-spike/passages.json")
        val out = File(filesDir, "polish-spike").resolve("reuse-${backend.name.lowercase()}-${name.removeSuffix(".litertlm")}-${styleId}.json")
        out.delete()
        thread(name = "polish-reuse-spike") {
            val wake = getSystemService(Context.POWER_SERVICE).let { it as android.os.PowerManager }.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "spike:reuse").apply { acquire(3 * 3600_000L) }
            val json = try {
                if (!model.isFile || !passagesFile.isFile) JSONObject().put("error", "missing model or passages")
                else run(model, backend, LocalPolishModels.ALL.first { name.lowercase().contains(if (it === LocalPolishModels.GEMMA_4_E2B) "e2b" else "e4b") }, styleId, deadlineMs, passagesFile)
            } catch (t: Throwable) { JSONObject().put("error", "${t.javaClass.simpleName}: ${t.message}") }
            out.writeText(json.toString(2))
            Log.i(TAG, "DONE ${out.name}")
            wake.release()
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    /** Runs [block] while a thread reads memory every 80 ms; returns the extremes seen: the lowest free memory and the highest process figures. */
    private fun <R> sampling(block: () -> R): JSONObject {
        var minAvail = Long.MAX_VALUE; var maxRss = 0L; var maxGfx = 0L; var maxNative = 0L; var maxPss = 0L; var n = 0
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        fun take() { val m = mem(); n++
            minAvail = minOf(minAvail, m.getLong("availMemMb")); maxRss = maxOf(maxRss, m.optLong("rssKb")); maxGfx = maxOf(maxGfx, m.optLong("pssGraphicsKb")); maxNative = maxOf(maxNative, m.optLong("pssNativeKb")); maxPss = maxOf(maxPss, m.optLong("pssTotalKb")) }
        val t = thread(name = "mem-sampler") { while (!stop.get()) { take(); Thread.sleep(80) } }
        try { block() } finally { stop.set(true); t.join(); take() }
        return JSONObject().put("samples", n).put("minAvailMemMb", minAvail).put("maxRssKb", maxRss).put("maxPssGraphicsKb", maxGfx).put("maxPssNativeKb", maxNative).put("maxPssTotalKb", maxPss)
            .put("peakRssKb", mem().optLong("peakRssKb"))
    }

    private fun mem(): JSONObject {
        val status = runCatching { File("/proc/self/status").readLines() }.getOrDefault(emptyList())
        fun kb(key: String) = status.firstOrNull { it.startsWith("$key:") }?.filter { it.isDigit() }?.toLongOrNull()
        val info = ActivityManager.MemoryInfo().also { (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        val stats = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.memoryStats
        return JSONObject().put("rssKb", kb("VmRSS")).put("peakRssKb", kb("VmHWM")).put("availMemMb", info.availMem / 1048576).put("totalMemMb", info.totalMem / 1048576)
            .put("pssGraphicsKb", stats["summary.graphics"]?.toLongOrNull()).put("pssNativeKb", stats["summary.native-heap"]?.toLongOrNull()).put("pssTotalKb", stats["summary.total-pss"]?.toLongOrNull())
    }

    private fun run(model: File, backend: LocalPolishBackend, catalog: LocalPolishModel, styleId: String, deadlineMs: Long, passagesFile: File): JSONObject {
        val arr = JSONArray(passagesFile.readText())
        val samples = (0 until arr.length()).map { arr.getJSONObject(it).let { o -> LocalPolishSpike.Sample(o.getString("id"), o.getString("language"), o.getString("input")) } }
        val system = PolishPrompts.phoneFor(styleId, catalog)
        val root = JSONObject().put("backendRequested", backend.name).put("model", model.name).put("style", styleId).put("library", BuildConfig.LITERTLM_VERSION).put("passages", samples.size)
        val t0 = System.nanoTime()
        val engine = LiteRtLocalPolish.load(model.path, backend, File(cacheDir, "litertlm").apply { mkdirs() }.path, catalog.thinkingOff)
        root.put("loadMs", (System.nanoTime() - t0) / 1_000_000).put("backendUsed", engine.backend.name)
        engine.use {
            val memory = JSONObject().put("afterLoad", mem())
            fun call(s: LocalPolishSpike.Sample, reuse: Boolean, sys: String = system) = engine.polish(sys, LocalPolishSpike.userMessage(s), LocalPolishSpike.tokenBudget(s), deadlineMs, reuse)
            val first = samples.first()
            // The first plain request also warms the kernels (graphics chip), and is not counted in the timings.
            call(first, false)
            // Memory is sampled WHILE each request runs (every 80 ms, the lowest free memory and the highest use), so a copy that closes with its request is still counted.
            memory.put("duringPlain", sampling { call(first, false) })
            lateinit var built: LocalPolishReply
            memory.put("duringFirstReuse_templateAndOneCopy", sampling { built = call(first, true) })
            memory.put("duringSecondReuse_templateAndOneCopy", sampling { call(first, true) })
            // A second instruction text makes a second template: both are alive while this request runs.
            val otherSystem = if (PolishStyles.POLISHED in catalog.styles) PolishPrompts.phoneFor(if (styleId == PolishStyles.POLISHED) PolishStyles.LIGHT else PolishStyles.POLISHED, catalog) else "$system\n"
            memory.put("duringSecondTemplate_twoTemplatesAndOneCopy", sampling { call(first, true, otherSystem) })
            memory.put("afterAll", mem())
            root.put("memory", memory).put("templateBuildRequest", JSONObject().put("firstTokenMs", built.firstTokenMs).put("totalMs", built.totalMs).put("prepareMs", built.prepareMs).put("reused", built.reused))
            val rows = JSONArray()
            var equal = 0
            for (s in samples) {
                // Alternate so heat and background load affect both sides alike; flip the order each passage.
                val plainFirst = rows.length() % 2 == 0
                val a = if (plainFirst) call(s, false) else call(s, true)
                val b = if (plainFirst) call(s, true) else call(s, false)
                val plain = if (plainFirst) a else b; val reused = if (plainFirst) b else a
                val same = ThinkingText.strip(plain.text) == ThinkingText.strip(reused.text)
                if (same) equal++
                rows.put(JSONObject().put("id", s.id).put("language", s.language).put("equal", same).put("plainFirst", plainFirst)
                    .put("plain", JSONObject().put("firstTokenMs", plain.firstTokenMs).put("totalMs", plain.totalMs).put("tokens", plain.decodeTokens ?: -1).put("text", plain.text))
                    .put("reuse", JSONObject().put("firstTokenMs", reused.firstTokenMs).put("totalMs", reused.totalMs).put("tokens", reused.decodeTokens ?: -1).put("reused", reused.reused).put("prepareMs", reused.prepareMs).put("text", reused.text)))
            }
            root.put("rows", rows).put("memoryEnd", mem())
            root.put("summary", JSONObject().put("equal", equal).put("of", samples.size).put("reusedFlagAllTrue", (0 until rows.length()).all { rows.getJSONObject(it).getJSONObject("reuse").getBoolean("reused") }))
        }
        return root
    }

    companion object { const val TAG = "LocalPolishReuseSpike" }
}
