package dev.sudharsana.babbleflow

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import java.io.File

/** The wire between the app and the `:polish` process: one Messenger, three messages. Text travels in the bundle and is never logged. */
internal object LocalPolishProtocol {
    const val MSG_POLISH = 1
    const val MSG_CANCEL = 2
    const val MSG_RESULT = 3
    private const val ID = "id"; private const val MODEL = "model"; private const val SYSTEM = "system"; private const val USER = "user"
    private const val MAX_TOKENS = "maxTokens"; private const val DEADLINE = "deadline"; private const val KIND = "kind"
    private const val TEXT = "text"; private const val FIRST = "first"; private const val TOTAL = "total"; private const val TOKENS = "tokens"
    private const val TPS = "tps"; private const val BACKEND = "backend"
    private const val ENGINE_START = "engineStart"; private const val WARM = "warm"; private const val REUSE = "reuse"; private const val REUSED = "reused"; private const val PREPARE = "prepare"

    fun request(r: LocalPolishHost.Request) = Bundle().apply {
        putInt(ID, r.id); putString(MODEL, r.modelId); putString(SYSTEM, r.system); putString(USER, r.user)
        putInt(MAX_TOKENS, r.maxTokens); putLong(DEADLINE, r.deadlineMs); putBoolean(REUSE, r.reuse)
    }
    /**
     * Null only for a message that is not a request at all (a missing field, or text over 20,000 characters): the service answers REFUSED to those too.
     * The numeric bounds are the host's ([LocalPolishHost.submit] refuses them with a clear answer), so there is one place that decides.
     */
    fun request(b: Bundle): LocalPolishHost.Request? {
        val model = b.getString(MODEL) ?: return null
        val system = b.getString(SYSTEM) ?: return null; val user = b.getString(USER) ?: return null
        val maxTokens = b.getInt(MAX_TOKENS, -1); val deadline = b.getLong(DEADLINE, -1)
        if (user.length > 20_000 || system.length > 20_000) return null
        return LocalPolishHost.Request(b.getInt(ID), model, system, user, maxTokens, deadline, b.getBoolean(REUSE, false))
    }
    fun result(r: LocalPolishHost.Result) = Bundle().apply {
        putInt(ID, r.id); putString(KIND, r.kind.name); putString(BACKEND, r.backend?.name)
        putLong(ENGINE_START, r.engineStartMs); putBoolean(WARM, r.warm) // numbers only: never text
        r.reply?.let { putString(TEXT, it.text); putLong(FIRST, it.firstTokenMs); putLong(TOTAL, it.totalMs); putInt(TOKENS, it.decodeTokens ?: -1); putDouble(TPS, it.tokensPerSecond ?: -1.0); putBoolean(REUSED, it.reused); putLong(PREPARE, it.prepareMs) }
    }
    /** What the service does with one message (shared with the tests, so they drive the real handling). Answers go to the message's reply Messenger. */
    fun serve(host: LocalPolishHost, msg: Message) {
        when (msg.what) {
            MSG_POLISH -> {
                val replyTo = msg.replyTo
                val send = { result: LocalPolishHost.Result -> runCatching { replyTo?.send(Message.obtain(null, MSG_RESULT).apply { data = result(result) }) } }
                // A request that cannot be read is answered, never dropped: the client would otherwise wait out its whole deadline.
                val request = request(msg.data)
                if (request == null) { send(LocalPolishHost.Result(msg.data.getInt("id"), LocalPolishHost.Kind.REFUSED)); return }
                host.submit(request) { result -> send(result) }
            }
            MSG_CANCEL -> host.cancel(msg.data.getInt("id"))
        }
    }
    fun result(b: Bundle): LocalPolishHost.Result? {
        val kind = runCatching { LocalPolishHost.Kind.valueOf(b.getString(KIND) ?: return null) }.getOrNull() ?: return null
        val backend = b.getString(BACKEND)?.let { runCatching { LocalPolishBackend.valueOf(it) }.getOrNull() }
        val reply = b.getString(TEXT)?.let { LocalPolishReply(it, b.getLong(FIRST), b.getLong(TOTAL), b.getInt(TOKENS, -1).takeIf { n -> n >= 0 }, b.getDouble(TPS, -1.0).takeIf { n -> n > 0 }, b.getBoolean(REUSED, false), b.getLong(PREPARE, 0).coerceAtLeast(0)) }
        return LocalPolishHost.Result(b.getInt(ID), kind, reply, backend, b.getLong(ENGINE_START, 0).coerceAtLeast(0), b.getBoolean(WARM, false))
    }
}

/**
 * Hosts the on phone polishing engine in its own process (`android:process=":polish"`, not exported, bound with a Messenger). The keyboard, the
 * floating mic and the main app never load the native library, so a native crash or a low memory kill costs one step, not the app. All logic is in
 * [LocalPolishHost]; this class only connects it to Android.
 */
class LocalPolishService : Service() {
    private lateinit var host: LocalPolishHost
    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("local-polish").apply { start() }
        val main = Handler(Looper.getMainLooper())
        val worker = Handler(thread.looper)
        val downloader = LocalModelDownloader(filesDir, File(cacheDir, "litertlm"))
        host = LocalPolishHost(
            loader = LiteRtLocalPolish,
            // The service never hashes: the app verified the file (LocalPolishClient) and the marker, size, mtime and version are the proof here.
            modelPath = { id -> LocalPolishModels.find(id)?.takeIf { downloader.isReady(it) }?.let { downloader.file(it).path } },
            cacheDir = File(cacheDir, "litertlm").apply { mkdirs() }.path,
            backends = PrefsBackendMemory(this),
            timers = LocalPolishHost.Timers { delay, task -> val t = Runnable { task.run() }; main.postDelayed(t, delay); object : LocalPolishHost.Cancelable { override fun cancel() { main.removeCallbacks(t) } } },
            worker = java.util.concurrent.Executor { worker.post(it) },
            exit = { Process.killProcess(Process.myPid()) },
        )
        messenger = Messenger(Handler(Looper.getMainLooper()) { msg -> handle(msg); true })
    }

    private fun handle(msg: Message) = LocalPolishProtocol.serve(host, msg)

    override fun onBind(intent: Intent?): IBinder? = messenger.binder

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level: Int) { if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) host.trim() }

    override fun onDestroy() { thread.quitSafely(); super.onDestroy() }
}

/**
 * Which backend worked last, and how many GPU first requests timed out in a row, kept together per app build and driver ([key]: version code and
 * [android.os.Build.FINGERPRINT]) so a new build or a new driver starts with a fresh GPU try and a zero count. [remember] rewrites the file, so it also
 * clears the count (a GPU success remembers GPU). The count is written with `commit`: the process ends right after a timeout.
 */
internal class PrefsBackendMemory(ctx: Context, private val key: String = "${BuildConfig.VERSION_CODE}|${android.os.Build.FINGERPRINT}") : LocalPolishHost.BackendMemory {
    private val prefs = ctx.getSharedPreferences("local_polish_backend", Context.MODE_PRIVATE)
    private val countKey get() = "$key#gpu_first_timeouts"
    override fun preferred() = prefs.getString(key, null)?.let { runCatching { LocalPolishBackend.valueOf(it) }.getOrNull() }
    override fun remember(backend: LocalPolishBackend) { prefs.edit().clear().putString(key, backend.name).commit() }
    override fun gpuFirstTimeouts() = prefs.getInt(countKey, 0)
    override fun addGpuFirstTimeout(): Int { val n = gpuFirstTimeouts() + 1; prefs.edit().putInt(countKey, n).commit(); return n }
}

/** What the phone looked like just before a section: the input of [LocalPolishPlan.skip]. */
internal object LocalPolishConditions {
    fun read(ctx: Context): LocalPolishPlan.Conditions {
        val power = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val battery = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val memory = ActivityManager.MemoryInfo().also { (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        return LocalPolishPlan.Conditions(power.currentThermalStatus, if (level >= 0 && scale > 0) level * 100 / scale else -1, charging, power.isPowerSaveMode, memory.lowMemory)
    }
}
