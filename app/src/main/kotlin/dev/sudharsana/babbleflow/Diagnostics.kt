package dev.sudharsana.babbleflow

import android.content.Context
import android.os.Build
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Where a step sends audio or text, never which address. */
enum class RouteType { ON_DEVICE, PAIRED_SERVER, OWN_NETWORK, CLOUD }

/** [type] is null when the step points at a connection that was deleted. */
data class RouteFact(val type: RouteType?, /** The provider kind (openai_compatible, elevenlabs and so on). Null for the phone. */ val kind: String?, val on: Boolean)

/** One saved take, reduced to numbers and codes. Built only by [Diagnostics.take]; there is no field that can hold words. */
data class TakeFact(val dayMillis: Long, val seconds: Long, val route: String, val source: String, val cleanup: String, val codes: List<String>)

/** Things that went wrong right now, derived at export time. Nothing is stored for this. */
data class SetupChecks(
    val micGranted: Boolean, val phoneModel: String, val storageLow: Boolean,
    /** How many times Android ended the app's main process for low memory (its own exit history, read when the report is made). Null where Android cannot say: shown as unknown, never as 0. */
    val lowMemoryExits: Int? = null,
)

data class DiagnosticsInput(
    val versionName: String, val versionCode: Long, val sdk: Int, val manufacturer: String, val model: String,
    val speechSteps: List<RouteFact>, val polishing: Boolean, val polishSteps: List<RouteFact>,
    val checks: SetupChecks, val takes: List<TakeFact>,
    /** Usage of the last 30 days per feature and route type (BW U4). Counts and latency only; [Diagnostics.collect] and [Diagnostics.render] keep it to closed word sets. */
    val usage: List<UsageDiagnosticRow> = emptyList(),
    /** The polishing style id only, never a custom prompt or its length. Rendered only from the closed id list. */
    val polishStyle: String = PolishStyles.LIGHT,
    /** The Google account backup as a closed phrase (`off`, or `on`, the automatic mode and the last result code), or null in a build that has none. */
    val googleBackup: GoogleBackupFact? = null,
    /** Whether an installed model serves Language 1 and Language 2 of the language pair, or null while the pair is not active. No codes or model names. */
    val pairModels: Pair<Boolean, Boolean>? = null,
    /** How often each guided setup code was recorded on this phone. [Diagnostics.render] prints only the closed [SetupTrouble.CODES]. */
    val setupTrouble: Map<String, Int> = emptyMap(),
    /** How often each shared file failure code was recorded on this phone. [Diagnostics.render] prints only the closed [ShareTrouble.CODES]. */
    val shareTrouble: Map<String, Int> = emptyMap(),
)

/**
 * Guided connection setup failures, kept as a count per code and nothing else: no key, address, provider or time.
 * [record] accepts only the closed [CODES], so nothing a user typed or pasted can reach the file through here.
 */
object SetupTrouble {
    /** Get a key was hidden because no browser offers the browser panel. */
    const val PANEL_UNAVAILABLE = "PANEL_UNAVAILABLE"
    /** A key check came back Rejected. */
    const val KEY_CHECK_REJECTED = "KEY_CHECK_REJECTED"
    /** Sign in with OpenRouter ended without a key: the user closed the page, or the link carried no code. */
    const val SIGN_IN_CANCELLED = "SIGN_IN_CANCELLED"
    /** Older builds counted a return that carried another session value. Nothing records it now, but old counts still render. */
    const val SIGN_IN_SESSION_MISMATCH = "SIGN_IN_SESSION_MISMATCH"
    /** The browser could not tie babblescribe.com to this app. */
    const val SIGN_IN_NOT_VERIFIED = "SIGN_IN_NOT_VERIFIED"
    /** OpenRouter's answer to the exchange was no usable key and no HTTP status, or a key of a shape no key has. */
    const val EXCHANGE_FAILED = "EXCHANGE_FAILED"
    val CODES = listOf(PANEL_UNAVAILABLE, KEY_CHECK_REJECTED, SIGN_IN_CANCELLED, SIGN_IN_SESSION_MISMATCH, SIGN_IN_NOT_VERIFIED, EXCHANGE_FAILED)
    /** `EXCHANGE_HTTP_` and a three digit status: the one code with a number in it. */
    private val HTTP_CODE = Regex("EXCHANGE_HTTP_[0-9]{3}")
    fun isCode(code: String) = code in CODES || HTTP_CODE.matches(code)
    private const val MAX = 999
    private fun slot(code: String) = "setup_trouble_$code"

    fun record(c: Context, code: String) {
        if (!isCode(code)) return
        val prefs = c.appPrefs()
        prefs.edit().putInt(slot(code), (prefs.getInt(slot(code), 0) + 1).coerceAtMost(MAX)).apply()
    }

    fun counts(c: Context): Map<String, Int> =
        c.appPrefs().let { p ->
            val fixed = CODES.associateWith { p.getInt(slot(it), 0) }
            val http = p.all.keys.filter { it.startsWith("setup_trouble_") }.map { it.removePrefix("setup_trouble_") }.filter { HTTP_CODE.matches(it) }.associateWith { p.getInt(slot(it), 0) }
            (fixed + http).filterValues { it > 0 }
        }
}

/**
 * Why a shared file did not become a note, kept as a count per code and nothing else: no file name, no sender, no text, no time (design share-audio-in,
 * section 8). [record] accepts only the closed [CODES], so nothing a share carried can reach the file through here.
 */
object ShareTrouble {
    val CODES = listOf(
        "SHARE_NOT_CONTENT", "SHARE_OWN_AUTHORITY", "SHARE_HISTORY_OFF", "SHARE_QUEUE_FULL", "SHARE_TOO_LARGE", "SHARE_NO_SPACE", "SHARE_DUPLICATE",
        "DECODE_NO_AUDIO", "DECODE_HAS_VIDEO", "DECODE_FAILED", "DECODE_STALLED", "ROUTE_NONE", "ROUTE_ALL_FAILED", "SERVICE_TIMEOUT", "NO_SPEECH",
        "ROUTE_KEY_REJECTED", "ROUTE_OFFLINE", "ROUTE_QUOTA", "ROUTE_SERVER", "ROUTE_FORGOTTEN",
    )
    private const val MAX = 999
    private fun slot(code: String) = "share_trouble_$code"

    fun record(c: Context, code: String) {
        if (code !in CODES) return
        val prefs = c.appPrefs()
        prefs.edit().putInt(slot(code), (prefs.getInt(slot(code), 0) + 1).coerceAtMost(MAX)).apply()
    }

    fun counts(c: Context): Map<String, Int> =
        c.appPrefs().let { p -> CODES.associateWith { p.getInt(slot(it), 0) }.filterValues { it > 0 } }
}

/** On or off, the automatic mode and the last result code. No account, no name, no count. */
data class GoogleBackupFact(val on: Boolean, val schedule: String, val lastCode: String?)

/** Writes the previewed text as UTF-8. On any failure the just-created (empty) document is removed through [delete] and false is returned. */
fun writeDiagnostics(resolver: android.content.ContentResolver, uri: android.net.Uri, text: String,
    delete: (android.net.Uri) -> Unit = { runCatching { android.provider.DocumentsContract.deleteDocument(resolver, it) } }): Boolean =
    runCatching {
        (resolver.openOutputStream(uri) ?: error("Could not open the file")).use { it.write(text.toByteArray(Charsets.UTF_8)) }
    }.onFailure { delete(uri) }.isSuccess

/**
 * The opt in diagnostics file. [render] is a pure function from allowed facts to text, and the input types hold no free text
 * apart from the app version, the device name and a few code words, each cleaned by [safe] or an allowlist. The collector
 * reads only what the app already stores; it adds no log, makes no network call and needs no permission.
 */
object Diagnostics {
    private val SOURCES = setOf("studio", "overlay", "keyboard", "shared")
    private val CLEANUPS = setOf("none", "cleaned", "partial", "raw_fallback", "empty")
    private val SKIP_CODES = setOf("disabled", "private_take", "cloud_off", "language", "model_language", "too_long", "private_address", "setup", "setup_phone", "label_run")
    private val FAILURE_NAMES = FailureKind.values().map { it.name }.toSet()
    const val MAX_TAKES = 20

    /** Letters, digits and a few separators only, cut short. Anything else becomes a space. */
    internal fun safe(value: String, max: Int = 32): String =
        value.map { if (it.isLetterOrDigit() && it.code < 128 || it in " ._") it else ' ' }.joinToString("").trim().take(max).ifBlank { "unknown" }

    private fun code(raw: String?): String? = raw?.takeIf { it in FAILURE_NAMES || it in SKIP_CODES }

    /** A saved take as numbers and codes: the day it began, its length, the route kind, the entry point and any step trouble. */
    fun take(entry: TranscriptEntry): TakeFact {
        val codes = entry.speechSteps.mapNotNull { row -> code(row.failure)?.let { c -> if (row.status != null) "$c/${row.status}" else c } }
        return TakeFact(
            dayMillis = Instant.ofEpochMilli(entry.createdAt).truncatedTo(ChronoUnit.DAYS).toEpochMilli(),
            seconds = (entry.durationMs + 500) / 1000,
            route = when (entry.speechMode) { "phone" -> "on_device"; "remote" -> "remote"; else -> "unknown" },
            // Both shared kinds are one key: where the audio went is not something a report needs.
            source = (if (entry.source == TranscriptSource.SHARED_LOCAL) TranscriptSource.SHARED else entry.source).takeIf { it in SOURCES } ?: "other",
            cleanup = entry.cleanupOutcome.takeIf { it in CLEANUPS } ?: "other",
            codes = codes,
        )
    }

    fun render(input: DiagnosticsInput): String = buildString {
        fun line(text: String = "") = append(text).append('\n')
        fun steps(label: String, list: List<RouteFact>) {
            line(label)
            if (list.isEmpty()) line("  none")
            list.forEachIndexed { i, s -> line("  ${i + 1}. ${s.type?.name?.lowercase() ?: "removed"}${if (s.type != null) s.kind?.let { k -> ", provider kind $k" }.orEmpty() else ""}, ${if (s.on) "on" else "off"}") }
        }
        line("BabbleScribe diagnostics")
        line("Made on this phone when you asked for it. Nothing is sent anywhere. You choose where it is saved.")
        line()
        line("App: ${safe(input.versionName)} (build ${input.versionCode})")
        line("Android SDK: ${input.sdk}")
        line("Device: ${safe(input.manufacturer)} ${safe(input.model)}")
        line()
        line("Routes (types only, no addresses or keys)")
        steps("Speech steps:", input.speechSteps)
        input.googleBackup?.let { g ->
            val mode = g.schedule.takeIf { it in setOf("off", "daily", "weekly") } ?: "off"
            val code = g.lastCode?.takeIf { it.matches(Regex("[A-Z_]{2,24}")) } ?: "none"
            line("Google backup: ${if (g.on) "on" else "off"} · automatic $mode · last result $code")
        }
        line("Polishing: ${if (input.polishing) "on · style ${input.polishStyle.takeIf { it in PolishStyles.IDS } ?: "other"}" else "off"}")
        steps("Polish steps:", input.polishSteps)
        line()
        line("Checks right now")
        line("  MIC_PERMISSION: ${if (input.checks.micGranted) "ok" else "denied"}")
        line("  MODEL_MISSING: ${safe(input.checks.phoneModel)}")
        line("  LOW_STORAGE: ${if (input.checks.storageLow) "yes" else "no"}")
        line("  LOW_MEMORY_EXITS: ${input.checks.lowMemoryExits?.coerceIn(0, 999) ?: "unknown"}")
        input.pairModels?.let { (one, two) ->
            line("  PAIR_L1_MODEL: ${if (one) "yes" else "no"}")
            line("  PAIR_L2_MODEL: ${if (two) "yes" else "no"}")
        }
        line()
        val counts = input.takes.flatMap { it.codes }.groupingBy { it }.eachCount().entries.sortedBy { it.key }
        line("Step trouble in the last ${input.takes.size} saved takes")
        if (counts.isEmpty()) line("  none") else counts.forEach { line("  ${it.key}: ${it.value}") }
        line("Takes without words are listed in Notes.")
        line()
        line("Guided setup trouble (counts of codes kept on this phone, no keys or addresses)")
        val setup = (SetupTrouble.CODES + input.setupTrouble.keys.filter { SetupTrouble.isCode(it) && it !in SetupTrouble.CODES }.sorted()).filter { (input.setupTrouble[it] ?: 0) > 0 }
        if (setup.isEmpty()) line("  none") else setup.forEach { line("  $it: ${(input.setupTrouble[it] ?: 0).coerceIn(0, 999)}") }
        line()
        line("Shared file trouble (counts of codes kept on this phone, no file names or text)")
        val shared = ShareTrouble.CODES.filter { (input.shareTrouble[it] ?: 0) > 0 }
        if (shared.isEmpty()) line("  none") else shared.forEach { line("  $it: ${(input.shareTrouble[it] ?: 0).coerceIn(0, 999)}") }
        line()
        line("Calls in the last 30 days (counts and time only, no money, names or models)")
        val usage = input.usage.filter { it.feature in UsageSets.FEATURES && it.route in UsageSets.ROUTES }.sortedWith(compareBy({ it.feature }, { it.route }))
        if (usage.isEmpty()) line("  none")
        usage.forEach { u ->
            val failed = u.failures.entries.sortedBy { it.key }.joinToString(" ") { "${if (it.key in FAILURE_NAMES) it.key else "OTHER"}:${it.value}" }.ifBlank { "none" }
            line("  ${u.feature} via ${u.route.lowercase()}: ${u.calls} calls, failures $failed, median ${u.medianMs} ms, p95 ${u.p95Ms} ms")
        }
        line("Counted from the per call record, so private takes and calls removed by Clear history are not in it.")
        line()
        line("Recent saved takes (newest first, date only, UTC)")
        if (input.takes.isEmpty()) line("  none")
        input.takes.forEach { t ->
            line("  ${Instant.ofEpochMilli(t.dayMillis).atOffset(ZoneOffset.UTC).toLocalDate()}  ${t.seconds} s  route ${t.route}  from ${t.source}  cleanup ${t.cleanup}  codes ${t.codes.joinToString(" ").ifBlank { "none" }}")
        }
        line()
        line("Not included: transcripts, audio, notes, titles, dictionary words, snippets, keys, tokens, addresses, host names, provider names, contact details, text from other apps, and anything from private takes.")
    }

    private fun route(c: Context, step: FlowStep): RouteFact {
        if (step.isPhone) return RouteFact(RouteType.ON_DEVICE, null, step.enabled && !step.held)
        val connection = Connections.get(c, step.target)
        if (connection == null) return RouteFact(null, "removed", step.enabled && !step.held)
        return RouteFact(connection.routeType(), connection.kind.wire, step.enabled && !step.held)
    }

    /**
     * The count of low memory exits of the app's main process in the exit history Android keeps (Android 11 and later), read only: nothing is stored.
     * The voice keyboard runs in this process, so its kills are counted; the polishing process is not. Null (shown as unknown) on an older Android,
     * when this phone does not report low memory kills, or when the history cannot be read.
     */
    internal fun lowMemoryExits(c: Context): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !android.app.ActivityManager.isLowMemoryKillReportSupported()) return null
        return runCatching {
            val manager = c.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            manager.getHistoricalProcessExitReasons(c.packageName, 0, 0)
                .count { it.processName == c.packageName && it.reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY }
        }.getOrNull()
    }

    /** Reads the current setup and the saved takes. Free text never leaves this function. */
    fun collect(c: Context, entries: List<TranscriptEntry>): DiagnosticsInput {
        val info = runCatching { c.packageManager.getPackageInfo(c.packageName, 0) }.getOrNull()
        val prefs = c.appPrefs()
        val model = MODEL_CATALOG.firstOrNull { it.archive == prefs.getString("model_name", "") }
        val phoneModel = when {
            SpeechFlows.load(c).steps.none { it.isPhone && it.enabled } -> "not_used"
            model == null -> "not_chosen"
            ModelDownloader.isInstalled(c, model) -> "no"
            else -> "yes"
        }
        val polish = PolishFlows.load(c)
        return DiagnosticsInput(
            versionName = info?.versionName.orEmpty(), versionCode = info?.let { androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(it) } ?: 0,
            sdk = Build.VERSION.SDK_INT, manufacturer = Build.MANUFACTURER.orEmpty(), model = Build.MODEL.orEmpty(),
            speechSteps = SpeechFlows.load(c).steps.map { route(c, it) }, polishing = polish.enabled, polishSteps = polish.steps.map { route(c, it) },
            checks = SetupChecks(micGranted(c), phoneModel, !Problems.hasRoom(Problems.freeBytes(c.noBackupFilesDir)), lowMemoryExits(c)),
            takes = entries.sortedByDescending { it.createdAt }.take(MAX_TAKES).map(::take),
            usage = runCatching { UsageSinks.log(c).diagnostics(30) }.getOrDefault(emptyList()),
            polishStyle = PolishStyles.read(c).id,
            googleBackup = runCatching { cloudBackup(c)?.backup?.value?.takeIf { it.available }?.let { GoogleBackupFact(it.setUp, it.schedule, it.lastResult) } }.getOrNull(),
            setupTrouble = SetupTrouble.counts(c),
            shareTrouble = ShareTrouble.counts(c),
            pairModels = LanguagePair.current(c)?.let { pair ->
                val installed = ModelForLanguage.installed(c)
                val active = ModelForLanguage.active(c)
                (ModelForLanguage.pick(pair.first, installed, active) != null) to (ModelForLanguage.pick(pair.second, installed, active) != null)
            },
        )
    }
}
