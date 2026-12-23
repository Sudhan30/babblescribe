package dev.sudharsana.babbleflow

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** The additive counters shared by `daily` and `monthly`. Order matters: it is the column order of both tables. */
private val COUNTERS = listOf("calls", "failures", "private_calls", "audio_ms", "billed_ms", "input_tokens", "output_tokens",
    "reported_micros", "estimated_micros", "credits", "maybe_paid_micros")

/** Closed value sets (ADR-006 section 4). Anything else is refused, so a free text field cannot slip into the file. */
object UsageSets {
    val FEATURES = setOf("speech", "polish", "title", "rewrite", "command", "labels", "speakers")
    val ROUTES = RouteType.entries.map { it.name }.toSet()
    val STATUSES = setOf("ok", "failed", "cancelled", "rejected")
    val COST_SOURCES = setOf("reported", "estimated", "none")
    /** The processors of the on phone polishing engine ([LocalPolishBackend] names). */
    val BACKENDS = LocalPolishBackend.entries.map { it.name }.toSet()
    const val MAX_MODEL = 100
    const val MAX_SHORT = 40
    /** Connection ids are UUIDs, plus `phone` and `configured-server`. A name a user typed would not pass this shape. */
    val ID = Regex("[A-Za-z0-9_-]{1,64}")
    /** A model id as providers write it. Anything else (spaces, free text a user could type into a custom field) is stored as [CUSTOM_MODEL]. */
    val MODEL = Regex("[A-Za-z0-9._:/@+-]{1,100}")
    const val CUSTOM_MODEL = "custom"
    fun model(raw: String): String = if (MODEL.matches(raw) && !looksLikeSecretOrAddress(raw)) raw else CUSTOM_MODEL

    private val HOST_PORT = Regex("[A-Za-z0-9.-]+:[0-9]{1,5}")
    private val IPV4 = Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
    private val KEY_PREFIXES = listOf("sk-", "gsk_", "AIza", "xai-", "or-")

    /** A model id is a name. A URL, an address, a host:port or a key someone pasted into the model field is not, and must not be written to the file. */
    private fun looksLikeSecretOrAddress(v: String): Boolean {
        if ("://" in v || '@' in v) return true
        // A long run with no separator is not a model name: bare hex or base64 keys look like this.
        if (v.length >= 24 && v.none { it in "-/.:" }) return true
        val colon = v.indexOf(':')
        if (colon >= 0 && (v.indexOf('/', colon) >= 0)) return true
        if (HOST_PORT.matches(v) || IPV4.containsMatchIn(v)) return true
        return KEY_PREFIXES.any { v.startsWith(it, ignoreCase = true) }
    }
}

/**
 * One call as the sink reports it. No text, audio, key, URL, host, connection name or note id fits here. [costMicros] is the reported
 * cost, or the estimate when [costSource] is `estimated`; for a [maybePaid] failure it is the estimate of what may have been charged.
 */
data class UsageCall(
    val runId: String, val feature: String, val connectionId: String, val connectionKind: String, val route: String, val model: String,
    val status: String, val latencyMs: Long, val failure: String? = null, val httpStatus: Int? = null,
    val audioMs: Long? = null, val billedMs: Long? = null, val inputTokens: Long? = null, val outputTokens: Long? = null,
    val costMicros: Long? = null, val credits: Long? = null, val costSource: String = "none", val priceVersion: String? = null,
    val maybePaid: Boolean = false,
    /** The history epoch when the take began. A sink drops the `calls` row (not the totals) when Clear history has run since. Never stored. */
    val epoch: Long? = null,
    /** On phone calls only: the engine was already running when the request arrived. Null for every other call. */
    val warm: Boolean? = null,
    /** On phone polishing only: the processor that ran the request, a [UsageSets.BACKENDS] name. Null for every other call. */
    val backend: String? = null,
    /** On phone polishing only (onphone-speed S3b): the request started from saved instructions. Null for every other call and for rows from before version 3. */
    val reused: Boolean? = null,
)

/**
 * What a private take may add to the daily totals (ADR-006 section 4). There is no run id, model, kind, route, latency or status text
 * here, so a private call cannot leave anything but counters, whoever builds it.
 */
data class PrivateUsage(
    val connectionId: String, val feature: String, val failed: Boolean = false,
    val audioMs: Long? = null, val billedMs: Long? = null, val inputTokens: Long? = null, val outputTokens: Long? = null,
    val costMicros: Long? = null, val credits: Long? = null, val costSource: String = "none", val maybePaid: Boolean = false,
)

/** A stored `calls` row. */
data class RecentCall(val id: Long, val at: Long, val call: UsageCall)

data class UsageCounters(
    val calls: Long = 0, val failures: Long = 0, val privateCalls: Long = 0, val audioMs: Long = 0, val billedMs: Long = 0,
    val inputTokens: Long = 0, val outputTokens: Long = 0, val reportedMicros: Long = 0, val estimatedMicros: Long = 0,
    val credits: Long = 0, val maybePaidMicros: Long = 0,
)

/** Counters for one connection and feature. [period] is a `yyyy-MM-dd` day or `yyyy-MM` month, or empty for a summed window. */
data class UsageTotal(val period: String, val connectionId: String, val feature: String, val counters: UsageCounters)

/** Latency of the `ok` calls of one connection and feature, from `calls` rows (private calls have none). */
data class LatencyStat(val connectionId: String, val feature: String, val calls: Int, val medianMs: Long, val p95Ms: Long)

/** The median request time of the newest on phone polishing rows, split by whether the engine was already running. A side with no rows is null. */
data class PhonePolishLatency(val warmMs: Long?, val warmCount: Int, val coldMs: Long?, val coldCount: Int)

/** One feature and route type over the diagnostics window. [failures] is keyed by failure kind name. Holds no money, id or model. */
data class UsageDiagnosticRow(
    val feature: String, val route: String, val calls: Long, val failures: Map<String, Int>, val okCalls: Int, val medianMs: Long, val p95Ms: Long,
)

class UsageDatabase(private val context: Context, name: String = NAME) : SQLiteOpenHelper(context, name, null, VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE calls (id INTEGER PRIMARY KEY, at INTEGER NOT NULL, run_id TEXT NOT NULL, feature TEXT NOT NULL,
            connection_id TEXT NOT NULL, connection_kind TEXT NOT NULL, route TEXT NOT NULL, model TEXT NOT NULL, status TEXT NOT NULL,
            failure TEXT, http_status INTEGER, latency_ms INTEGER NOT NULL, audio_ms INTEGER, billed_ms INTEGER, input_tokens INTEGER,
            output_tokens INTEGER, cost_micros INTEGER, credits INTEGER, cost_source TEXT NOT NULL, price_version TEXT, maybe_paid INTEGER NOT NULL,
            warm INTEGER, backend TEXT, reused INTEGER)""")
        db.execSQL("CREATE INDEX calls_at ON calls(at)")
        db.execSQL("CREATE INDEX calls_connection_at ON calls(connection_id, at)")
        val counters = COUNTERS.joinToString(",") { "$it INTEGER NOT NULL DEFAULT 0" }
        db.execSQL("CREATE TABLE daily (day TEXT NOT NULL, connection_id TEXT NOT NULL, feature TEXT NOT NULL, $counters, PRIMARY KEY(day, connection_id, feature))")
        db.execSQL("CREATE TABLE monthly (month TEXT NOT NULL, connection_id TEXT NOT NULL, feature TEXT NOT NULL, $counters, PRIMARY KEY(month, connection_id, feature))")
        db.execSQL("CREATE TABLE balance (connection_id TEXT NOT NULL, fetched_at INTEGER NOT NULL, unit TEXT NOT NULL, used INTEGER, cap INTEGER, remaining INTEGER, resets_at INTEGER)")
        db.execSQL("CREATE INDEX balance_connection ON balance(connection_id, fetched_at)")
        db.execSQL("CREATE TABLE rate (connection_id TEXT NOT NULL, model TEXT NOT NULL, credits_per_audio_hour INTEGER NOT NULL, samples INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(connection_id, model))")
    }
    override fun onConfigure(db: SQLiteDatabase) {db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() }}
    /** Each schema change adds one step keyed by the version it produces. A gap fails loudly instead of leaving a half migrated file. */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (v in oldVersion + 1..newVersion) (MIGRATIONS[v] ?: error("No usage schema migration to $v")).invoke(db)
    }
    /** A newer build wrote this file. The record is a log, so start it again rather than crash an older build. */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        TABLES.forEach { db.execSQL("DROP TABLE IF EXISTS $it") }
        onCreate(db)
    }
    /** Closes and deletes the file. The helper creates a fresh empty one on next use. */
    fun wipe() {close(); context.deleteDatabase(databaseName)}
    companion object {
        const val NAME = "babbleflow-usage.db"
        const val VERSION = 3
        private val TABLES = listOf("calls", "daily", "monthly", "balance", "rate")
        /** Version 2 (onphone-speed S1b): whether the engine was warm, and which processor ran a polishing request. Old rows read null. */
        internal val MIGRATIONS = mapOf<Int, (SQLiteDatabase) -> Unit>(
            2 to { db -> db.execSQL("ALTER TABLE calls ADD COLUMN warm INTEGER"); db.execSQL("ALTER TABLE calls ADD COLUMN backend TEXT") },
            /** Version 3 (onphone-speed S3b): whether a polishing request started from saved instructions. Old rows read null. */
            3 to { db -> db.execSQL("ALTER TABLE calls ADD COLUMN reused INTEGER") },
        )
    }
}

/**
 * The local usage record (ADR-006 section 4). Rows are written once and never updated, so a reported cost is never replaced by an
 * estimate. A private call adds to `daily` only and writes no row; that rule is checked before anything is built, not filtered later.
 * [clock] and [fixedZone] are injectable so retention is testable. Callers swallow a failed write (ADR-006 section 5).
 */
class UsageLog(
    private val db: UsageDatabase, private val clock: () -> Long = System::currentTimeMillis, private val fixedZone: ZoneId? = null,
    private val maxCalls: Int = MAX_CALLS,
) {
    /** Read on every use: the process can outlive a change of time zone, and a day is a day on the phone's clock. */
    private val zone: ZoneId get() = fixedZone ?: ZoneId.systemDefault()

    /** One transaction: the `calls` row and its `daily` upsert both land or neither does. */
    @Synchronized fun record(call: UsageCall) = record(call, withRow = true)

    /** The call's totals without its row: a call that began before Clear history ran. */
    @Synchronized fun recordTotalsOnly(call: UsageCall) = record(call, withRow = false)

    private fun record(call: UsageCall, withRow: Boolean) {
        val at = clock()
        validate(call)
        val d = db.writableDatabase
        d.beginTransaction()
        try {
            if (withRow) check(d.insert("calls", null, row(call, at)) != -1L) {"Could not save usage"}
            upsertDaily(d, dayOf(at), call.connectionId, call.feature, call.status == "failed", call.audioMs, call.billedMs, call.inputTokens,
                call.outputTokens, call.costMicros, call.credits, call.costSource, call.maybePaid, private = false)
            d.setTransactionSuccessful()
        } finally {d.endTransaction()}
    }

    /** A private take: totals only. There is no code path here that touches `calls`. */
    @Synchronized fun recordPrivate(p: PrivateUsage) {
        val at = clock()
        require(p.feature in UsageSets.FEATURES) {"Unknown usage feature"}
        require(p.costSource in UsageSets.COST_SOURCES) {"Unknown cost source"}
        require(UsageSets.ID.matches(p.connectionId)) {"Usage ids must be plain ids"}
        upsertDaily(db.writableDatabase, dayOf(at), p.connectionId, p.feature, p.failed, p.audioMs, p.billedMs, p.inputTokens, p.outputTokens,
            p.costMicros, p.credits, p.costSource, p.maybePaid, private = true)
    }

    /** Counters per connection and feature for the last [days] days, today included. 1 is today, 7 and 30 are the card windows. */
    @Synchronized fun totals(days: Int): List<UsageTotal> {
        val since = dayOf(clock(), -(days - 1).toLong())
        return queryTotals("daily", "day", "day>=?", arrayOf(since), grouped = true)
    }
    @Synchronized fun dailyTotals(): List<UsageTotal> = queryTotals("daily", "day", null, null, grouped = false)
    @Synchronized fun monthlyTotals(): List<UsageTotal> = queryTotals("monthly", "month", null, null, grouped = false)

    /** The newest [limit] rows, newest first. */
    @Synchronized fun recent(limit: Int = 50): List<RecentCall> {
        val rows = mutableListOf<RecentCall>()
        db.readableDatabase.query("calls", null, null, null, null, null, "at DESC, id DESC", limit.toString()).use { c -> while (c.moveToNext()) rows += readCall(c) }
        return rows
    }

    /**
     * The rows of one dictation, oldest first, at most [limit]. A run id that is not a plain id matches nothing. A private take wrote no row,
     * so it has none. Read only: this adds no column and no field to the file.
     */
    @Synchronized fun callsForRun(runId: String, limit: Int = MAX_RUN_CALLS): List<RecentCall> {
        if (!UsageSets.ID.matches(runId)) return emptyList()
        val rows = mutableListOf<RecentCall>()
        db.readableDatabase.query("calls", null, "run_id=?", arrayOf(runId), null, null, "at, id", limit.coerceIn(1, MAX_RUN_CALLS).toString())
            .use { c -> while (c.moveToNext()) rows += readCall(c) }
        return rows
    }

    private fun readCall(c: android.database.Cursor): RecentCall {
        fun long(n: String) = c.getColumnIndexOrThrow(n).let { if (c.isNull(it)) null else c.getLong(it) }
        fun str(n: String) = c.getColumnIndexOrThrow(n).let { if (c.isNull(it)) null else c.getString(it) }
        return RecentCall(long("id")!!, long("at")!!, UsageCall(
            runId = str("run_id")!!, feature = str("feature")!!, connectionId = str("connection_id")!!, connectionKind = str("connection_kind")!!,
            route = str("route")!!, model = str("model")!!, status = str("status")!!, latencyMs = long("latency_ms")!!, failure = str("failure"),
            httpStatus = long("http_status")?.toInt(), audioMs = long("audio_ms"), billedMs = long("billed_ms"), inputTokens = long("input_tokens"),
            outputTokens = long("output_tokens"), costMicros = long("cost_micros"), credits = long("credits"), costSource = str("cost_source")!!,
            priceVersion = str("price_version"), maybePaid = long("maybe_paid") == 1L, warm = when (long("warm")) { 1L -> true; 0L -> false; else -> null }, backend = str("backend")?.takeIf { it in UsageSets.BACKENDS },
            reused = when (long("reused")) { 1L -> true; 0L -> false; else -> null }))
    }

    /** Median and 95th percentile (nearest rank) of `ok` call latency per connection and feature over the last [days] days. */
    @Synchronized fun latency(days: Int = 30): List<LatencyStat> {
        val since = startOfDay(dayOf(clock(), -(days - 1).toLong()))
        val out = mutableListOf<LatencyStat>()
        var key: Pair<String, String>? = null
        val values = mutableListOf<Long>()
        fun flush() {key?.let { out += stat(it.first, it.second, values) }; values.clear()}
        db.readableDatabase.rawQuery("SELECT connection_id, feature, latency_ms FROM calls WHERE at>=? AND status='ok' ORDER BY connection_id, feature, latency_ms",
            arrayOf(since.toString())).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0) to c.getString(1)
                if (k != key) {flush(); key = k}
                values += c.getLong(2)
            }
        }
        flush()
        return out
    }

    /**
     * The newest [limit] `ok` on phone polishing rows, as the median request time for the warm ones and for the cold ones. Null when there are none.
     * Read only, and from `calls` rows, so a private take (which has none) can never appear.
     */
    @Synchronized fun phonePolishLatency(limit: Int = PHONE_POLISH_WINDOW): PhonePolishLatency? {
        val warm = mutableListOf<Long>(); val cold = mutableListOf<Long>()
        db.readableDatabase.rawQuery("SELECT warm, latency_ms FROM calls WHERE feature='polish' AND route=? AND status='ok' AND warm IS NOT NULL ORDER BY at DESC, id DESC LIMIT ?",
            arrayOf(RouteType.ON_DEVICE.name, limit.toString())).use { c -> while (c.moveToNext()) (if (c.getLong(0) == 1L) warm else cold) += c.getLong(1) }
        if (warm.isEmpty() && cold.isEmpty()) return null
        fun median(v: List<Long>) = if (v.isEmpty()) null else stat("", "", v.sorted()).medianMs
        return PhonePolishLatency(median(warm), warm.size, median(cold), cold.size)
    }

    /** Retention (ADR-006 section 4): 90 days of rows and dailies, older dailies rolled into months, 13 months of rollups, then the row ceiling. */
    @Synchronized fun prune() {
        val dayCut = dayOf(clock(), -RETENTION_DAYS.toLong())
        val cutMillis = startOfDay(dayCut)
        val cols = COUNTERS.joinToString(",")
        val set = COUNTERS.joinToString(",") {"$it=$it+excluded.$it"}
        val d = db.writableDatabase
        d.beginTransaction()
        try {
            d.delete("calls", "at<?", arrayOf(cutMillis.toString()))
            d.execSQL("INSERT INTO monthly(month, connection_id, feature, $cols) SELECT substr(day,1,7), connection_id, feature, ${COUNTERS.joinToString(",") {"SUM($it)"}} " +
                "FROM daily WHERE day<? GROUP BY 1,2,3 ON CONFLICT(month, connection_id, feature) DO UPDATE SET $set", arrayOf(dayCut))
            d.delete("daily", "day<?", arrayOf(dayCut))
            d.delete("monthly", "month<?", arrayOf(YearMonth.from(Instant.ofEpochMilli(clock()).atZone(zone)).minusMonths(MONTHS_KEPT).toString()))
            d.execSQL("DELETE FROM balance WHERE fetched_at<? AND fetched_at<(SELECT MAX(b.fetched_at) FROM balance b WHERE b.connection_id=balance.connection_id)", arrayOf(cutMillis))
            d.execSQL("DELETE FROM calls WHERE id IN (SELECT id FROM calls ORDER BY at DESC, id DESC LIMIT -1 OFFSET ?)", arrayOf(maxCalls))
            d.setTransactionSuccessful()
        } finally {d.endTransaction()}
    }

    /** Clear history: the per call timeline goes, the daily and monthly totals stay so allowance maths keeps working. */
    @Synchronized fun clearCalls() {db.writableDatabase.delete("calls", null, null)}

    /** Clear usage record: the whole file. */
    @Synchronized fun wipe() = db.wipe()

    /** The connection kind each connection id was last logged with, for the label of a connection that no longer exists. Kinds only, never names. */
    @Synchronized fun kinds(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        db.readableDatabase.rawQuery("SELECT connection_id, connection_kind FROM calls ORDER BY at, id", null).use { c -> while (c.moveToNext()) out[c.getString(0)] = c.getString(1) }
        return out
    }

    /**
     * Per feature and route type over the last [days] days, from `calls` rows only (private takes have none): calls, failures by kind and the
     * latency of `ok` calls. Money, ids and models are not read, so nothing here can leak them into the diagnostics file.
     */
    @Synchronized fun diagnostics(days: Int = 30): List<UsageDiagnosticRow> {
        val since = startOfDay(dayOf(clock(), -(days - 1).toLong())).toString()
        val rows = linkedMapOf<Pair<String, String>, MutableList<Triple<String, String?, Long>>>()
        db.readableDatabase.rawQuery("SELECT feature, route, status, failure, latency_ms FROM calls WHERE at>=? ORDER BY feature, route", arrayOf(since)).use { c ->
            while (c.moveToNext()) rows.getOrPut(c.getString(0) to c.getString(1)) { mutableListOf() } += Triple(c.getString(2), c.getString(3), c.getLong(4))
        }
        return rows.map { (key, list) ->
            val ok = list.filter { it.first == "ok" }.map { it.third }.sorted()
            val failures = list.filter { it.first != "ok" }.groupingBy { it.second ?: "UNKNOWN" }.eachCount()
            UsageDiagnosticRow(key.first, key.second, list.size.toLong(), failures.toSortedMap(), ok.size, if (ok.isEmpty()) 0 else stat("", "", ok).medianMs, if (ok.isEmpty()) 0 else stat("", "", ok).p95Ms)
        }
    }

    /** Stores a balance snapshot and keeps the newest [BALANCE_KEPT] for that connection. */
    @Synchronized fun saveBalance(s: BalanceSnapshot) {
        val d = db.writableDatabase
        d.beginTransaction()
        try {
            d.insert("balance", null, ContentValues().apply {
                put("connection_id", s.connectionId); put("fetched_at", s.fetchedAt); put("unit", s.unit)
                put("used", s.used); put("cap", s.cap); put("remaining", s.remaining); put("resets_at", s.resetsAt)
            })
            d.execSQL("DELETE FROM balance WHERE connection_id=? AND rowid NOT IN (SELECT rowid FROM balance WHERE connection_id=? ORDER BY fetched_at DESC, rowid DESC LIMIT ?)",
                arrayOf<Any?>(s.connectionId, s.connectionId, BALANCE_KEPT))
            d.setTransactionSuccessful()
        } finally {d.endTransaction()}
    }

    /** Snapshots of one connection, oldest first. */
    @Synchronized fun balances(connectionId: String): List<BalanceSnapshot> = readBalances("WHERE connection_id=?", arrayOf(connectionId))

    /** The newest snapshot of every connection. */
    @Synchronized fun latestBalances(): Map<String, BalanceSnapshot> =
        readBalances("", null).groupBy { it.connectionId }.mapValues { (_, list) -> list.last() }

    private fun readBalances(where: String, args: Array<String>?): List<BalanceSnapshot> {
        val out = mutableListOf<BalanceSnapshot>()
        db.readableDatabase.rawQuery("SELECT connection_id, fetched_at, unit, used, cap, remaining, resets_at FROM balance $where ORDER BY fetched_at, rowid", args).use { c ->
            fun long(i: Int) = if (c.isNull(i)) null else c.getLong(i)
            while (c.moveToNext()) out += BalanceSnapshot(c.getString(0), c.getLong(1), c.getString(2), long(3), long(4), long(5), long(6))
        }
        return out
    }

    /** The calls logged in the window `(afterMillis, uptoMillis]`, from every connection, for the ElevenLabs rate calibration. */
    @Synchronized fun callsBetween(afterMillis: Long, uptoMillis: Long): List<CalibrationCall> {
        val out = mutableListOf<CalibrationCall>()
        db.readableDatabase.rawQuery("SELECT at, connection_id, connection_kind, feature, model, status, COALESCE(billed_ms, 0) FROM calls WHERE at>? AND at<=? ORDER BY at, id",
            arrayOf(afterMillis.toString(), uptoMillis.toString())).use { c ->
            while (c.moveToNext()) out += CalibrationCall(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))
        }
        return out
    }

    @Synchronized fun rates(): List<RateRow> {
        val out = mutableListOf<RateRow>()
        db.readableDatabase.rawQuery("SELECT connection_id, model, credits_per_audio_hour, samples, updated_at FROM rate ORDER BY connection_id, model", null).use { c ->
            while (c.moveToNext()) out += RateRow(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3), c.getLong(4))
        }
        return out
    }

    /** Re-derives the credit rate of [connectionId] from its stored snapshots (ADR-006 section 4). A model with no usable pair keeps its old rate. */
    @Synchronized fun recalibrate(connectionId: String) {
        val snapshots = balances(connectionId)
        if (snapshots.size < 2) return
        val calls = callsBetween(snapshots.first().fetchedAt, snapshots.last().fetchedAt)
        val now = clock()
        val d = db.writableDatabase
        for ((model, rate) in RateCalibration.rates(RateCalibration.samples(connectionId, snapshots, calls))) {
            d.insertWithOnConflict("rate", null, ContentValues().apply {
                put("connection_id", connectionId); put("model", model.take(UsageSets.MAX_MODEL)); put("credits_per_audio_hour", rate.creditsPerAudioHour)
                put("samples", rate.samples); put("updated_at", now)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun validate(c: UsageCall) {
        require(c.feature in UsageSets.FEATURES) {"Unknown usage feature"}
        require(c.route in UsageSets.ROUTES) {"Unknown usage route"}
        require(c.status in UsageSets.STATUSES) {"Unknown usage status"}
        require(c.costSource in UsageSets.COST_SOURCES) {"Unknown cost source"}
        require(UsageSets.ID.matches(c.connectionId) && UsageSets.ID.matches(c.runId)) {"Usage ids must be plain ids"}
        require(c.connectionKind.isNotBlank() && c.connectionKind.length <= UsageSets.MAX_SHORT) {"Invalid connection kind"}
        require(c.failure == null || c.failure.length <= UsageSets.MAX_SHORT) {"Failure must be a kind name"}
        require(c.latencyMs >= 0) {"Negative latency"}
        require(c.backend == null || c.backend in UsageSets.BACKENDS) {"Unknown backend"}
    }

    private fun row(c: UsageCall, at: Long) = ContentValues().apply {
        put("at", at); put("run_id", c.runId); put("feature", c.feature); put("connection_id", c.connectionId); put("connection_kind", c.connectionKind)
        put("route", c.route); put("model", c.model.take(UsageSets.MAX_MODEL)); put("status", c.status); put("failure", c.failure); put("http_status", c.httpStatus)
        put("latency_ms", c.latencyMs); put("audio_ms", c.audioMs); put("billed_ms", c.billedMs); put("input_tokens", c.inputTokens)
        put("output_tokens", c.outputTokens); put("cost_micros", c.costMicros); put("credits", c.credits); put("cost_source", c.costSource)
        put("price_version", c.priceVersion); put("maybe_paid", if (c.maybePaid) 1 else 0)
        put("warm", c.warm?.let { if (it) 1 else 0 }); put("backend", c.backend); put("reused", c.reused?.let { if (it) 1 else 0 })
    }

    /** A maybe paid failure counts only in `maybe_paid_micros`, never in the reported or estimated totals. */
    private fun upsertDaily(
        d: SQLiteDatabase, day: String, connectionId: String, feature: String, failed: Boolean, audioMs: Long?, billedMs: Long?, inputTokens: Long?,
        outputTokens: Long?, costMicros: Long?, credits: Long?, costSource: String, maybePaid: Boolean, private: Boolean,
    ) {
        val cost = costMicros ?: 0
        val delta = mapOf("calls" to 1L, "failures" to if (failed) 1L else 0L, "private_calls" to if (private) 1L else 0L,
            "audio_ms" to (audioMs ?: 0), "billed_ms" to (billedMs ?: 0), "input_tokens" to (inputTokens ?: 0), "output_tokens" to (outputTokens ?: 0),
            "reported_micros" to if (!maybePaid && costSource == "reported") cost else 0L,
            "estimated_micros" to if (!maybePaid && costSource == "estimated") cost else 0L,
            "credits" to (credits ?: 0), "maybe_paid_micros" to if (maybePaid) cost else 0L)
        val set = COUNTERS.joinToString(",") {"$it=$it+excluded.$it"}
        d.execSQL("INSERT INTO daily(day, connection_id, feature, ${COUNTERS.joinToString(",")}) VALUES(?,?,?,${COUNTERS.joinToString(",") {"?"}}) " +
            "ON CONFLICT(day, connection_id, feature) DO UPDATE SET $set", (listOf<Any?>(day, connectionId, feature) + COUNTERS.map {delta.getValue(it)}).toTypedArray())
    }

    private fun queryTotals(table: String, periodColumn: String, where: String?, args: Array<String>?, grouped: Boolean): List<UsageTotal> {
        val cols = COUNTERS.joinToString(",") {if (grouped) "SUM($it)" else it}
        val sql = "SELECT ${if (grouped) "''" else periodColumn}, connection_id, feature, $cols FROM $table ${where?.let {"WHERE $it"} ?: ""} " +
            if (grouped) "GROUP BY connection_id, feature ORDER BY connection_id, feature" else "ORDER BY $periodColumn, connection_id, feature"
        val out = mutableListOf<UsageTotal>()
        db.readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val n = LongArray(COUNTERS.size) {c.getLong(3 + it)}
                out += UsageTotal(c.getString(0), c.getString(1), c.getString(2), UsageCounters(n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7], n[8], n[9], n[10]))
            }
        }
        return out
    }

    private fun stat(connectionId: String, feature: String, sorted: List<Long>): LatencyStat {
        val n = sorted.size
        val median = if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2
        return LatencyStat(connectionId, feature, n, median, sorted[(kotlin.math.ceil(0.95 * n).toInt() - 1).coerceIn(0, n - 1)])
    }

    private fun dayOf(at: Long, plusDays: Long = 0): String = Instant.ofEpochMilli(at).atZone(zone).toLocalDate().plusDays(plusDays).toString()
    private fun startOfDay(day: String): Long = LocalDate.parse(day).atStartOfDay(zone).toInstant().toEpochMilli()

    companion object {
        const val RETENTION_DAYS = 90
        const val MAX_CALLS = 100_000
        /** More calls than one dictation can make: 64 speech rows, 16 polishing steps over many sections, a title. */
        const val MAX_RUN_CALLS = 500
        private const val MONTHS_KEPT = 13L
        const val BALANCE_KEPT = 20
        /** How many of the newest phone polishing rows the This phone card takes its median from. */
        const val PHONE_POLISH_WINDOW = 20
    }
}
