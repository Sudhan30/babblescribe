package dev.sudharsana.babbleflow

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Dispatcher
import okhttp3.Interceptor
import java.io.IOException

/**
 * "On this phone only": the strictest privacy level and the one place that decides it. While it is on, nothing leaves the phone:
 * no cloud connection and no paired server, for speech, polishing, rewrites, titles, Polished in, labels, voice commands and sync.
 *
 * Every layer asks here, and the last one cannot be skipped: [interceptor] sits on every client that [privateHttpOnly] builds,
 * and that is the only way any user data client is built (a source scan test enforces it). The model download client is the one
 * exception: it only fetches a public file and sends none of the user's words or audio.
 *
 * The state is the `phone_only` preference, read live on every request. [state] mirrors it for screens.
 */
object PhoneOnly {
    const val KEY = "phone_only"
    const val LABEL = "On this phone only"
    const val NOTHING_LEAVES = "Nothing leaves this phone"
    const val STAYS = "Your voice and words stay on this phone"
    const val BACKUP_STILL_RUNS = " · your encrypted Google backup still runs"

    /** What it means next to the older switch, shown where both appear. */
    const val RELATIONSHIP = "On this phone only is stricter than Phone and my server only, and overrides it while it is on."

    const val NO_MODEL = "On this phone only is on, but no speech model is installed here. Download the recommended model to dictate."
    const val NO_MODEL_BUTTON = "Download the recommended model"
    const val POLISH_PAUSED_NOTICE = "Polishing is paused while On this phone only is on"
    const val REWRITE_PAUSED = "Not rewritten · paused while On this phone only is on · your original is kept"
    const val TITLE_PAUSED = "Titles are paused while On this phone only is on"
    const val COMMAND_PAUSED = "Voice commands are paused while On this phone only is on"
    const val ROUTE_PAUSED = "On this phone only is on · choose this phone"
    const val SYNC_PAUSED = "Sync is paused while On this phone only is on"
    const val REFUSED = "Nothing was sent. On this phone only is on."

    /**
     * One dispatcher for every gated client, so turning the switch on can cancel the calls already running. Sharing it raises the limits
     * a little: several clients now draw on the same pool.
     */
    internal val dispatcher = Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 }

    @Volatile private var prefs: SharedPreferences? = null
    private val mirror = MutableStateFlow(false)
    // Held in a field: SharedPreferences keeps listeners weakly, so a lambda held nowhere would be collected.
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == null || key == KEY) mirror.value = p.getBoolean(KEY, false)
    }

    /** Observed by screens. Never consulted to enforce anything: [isOn] reads the preference itself. */
    val state: StateFlow<Boolean> get() = mirror

    /** Binds to the app preferences. Called first thing in [BabbleFlowApplication.onCreate], and by [isOn] with a context. */
    fun install(c: Context) = install(c.applicationContext.appPrefs())

    /** Binds to [p]. A seam for tests that have no Context; the app always goes through the Context overload. */
    @VisibleForTesting internal fun install(p: SharedPreferences) {
        if (prefs === p) return
        prefs?.unregisterOnSharedPreferenceChangeListener(listener)
        prefs = p
        p.registerOnSharedPreferenceChangeListener(listener)
        mirror.value = p.getBoolean(KEY, false)
    }

    /**
     * True while nothing may leave the phone. Read live, so a switch made a moment ago holds for the very next request.
     * Before the preferences are bound ([PhoneOnlyInitializer] binds them before any component starts, so this is only a seam) a device
     * answers "on": the gate fails closed. A desktop test JVM answers "off".
     */
    fun isOn(): Boolean = prefs?.getBoolean(KEY, false) ?: uninstalledAnswer()

    internal fun uninstalledAnswer(vmName: String? = System.getProperty("java.vm.name")) = vmName?.contains("Dalvik", ignoreCase = true) == true

    /** The keyboard may turn the switch on from a locked phone, never off. */
    fun mayChange(newValue: Boolean, locked: Boolean) = newValue || !locked

    fun isOn(c: Context): Boolean { install(c); return isOn() }

    /** Turns it on or off at once. Turning it off wakes the paused recording sync. */
    fun set(c: Context, on: Boolean) {
        install(c)
        // commit, not apply: the very next request, on any thread, must already see the new state.
        c.applicationContext.appPrefs().edit().putBoolean(KEY, on).commit()
        mirror.value = on
        if (on) {
            // Calls already running must not finish: cancel them, and the queued sync work (it runs again after the switch goes off).
            dispatcher.cancelAll()
            // Idle pooled connections to cloud hosts cannot carry a request now (the gate refuses first), but close them anyway.
            TextCall.evictIdleConnections()
            runCatching { androidx.work.WorkManager.getInstance(c.applicationContext).cancelUniqueWork(VoiceSyncWorker.WORK_NAME) }
        } else runCatching { VoiceSyncWorker.schedule(c.applicationContext) }
    }

    /** Throws [PhoneOnlyRefused] while on. For code that is about to send something. */
    fun require() { if (isOn()) throw PhoneOnlyRefused() }

    /**
     * The speech flow a take may use: only steps on this phone. A flow with no usable phone step gets the default one, which follows
     * the chosen model, so a missing model reads as "download a model" and never as a silent fallback to a server.
     */
    fun restrict(flow: SpeechFlow, on: Boolean = isOn()): SpeechFlow {
        if (!on) return flow
        val phone = flow.steps.filter { it.isPhone && it.active }
        return flow.copy(steps = phone.ifEmpty { listOf(FlowStep(PHONE_TARGET, addedAt = 0)) }, cloudAllowed = false)
    }

    /** Refuses every request while on: before a connection is opened, and again once one is, before any header or body is written. */
    internal val interceptor = Interceptor { chain ->
        // Unbound counts as on: a request that runs before the preferences are known is refused.
        val p = prefs ?: throw PhoneOnlyRefused()
        if (p.getBoolean(KEY, false)) throw PhoneOnlyRefused()
        // The same two moments refuse a request for a paired server that was forgotten since its client read the token.
        PairedForgets.check(chain.request())
        chain.proceed(chain.request())
    }

    @VisibleForTesting internal fun reset() {
        prefs?.unregisterOnSharedPreferenceChangeListener(listener)
        prefs = null
        mirror.value = false
    }
}

/** A request was refused because On this phone only is on. It is an [IOException] so every caller already treats it as "could not reach". */
class PhoneOnlyRefused : IOException(PhoneOnly.REFUSED)

internal fun Throwable.isPhoneOnlyRefusal() = generateSequence(this) { it.cause }.any { it is PhoneOnlyRefused }
