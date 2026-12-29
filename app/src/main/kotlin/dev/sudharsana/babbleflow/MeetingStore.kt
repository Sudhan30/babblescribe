package dev.sudharsana.babbleflow

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** Why the store refused a write. [CONTRACT]: a field is outside its bounds; [TOO_LARGE]: the encoded payload is over the size bound. */
enum class MeetingRefusal { CONTRACT, TOO_LARGE }

/** The outcome of a write, so callers (rename, summary) can show a message instead of catching an exception. Storage failures still throw. */
sealed interface MeetingWrite {
    object Saved : MeetingWrite
    data class Refused(val reason: MeetingRefusal) : MeetingWrite
}

/** Lifecycle of a meeting recording (ADR-011 section 3, "Data model"). */
object MeetingStatus {
    const val RECORDING = "recording"
    const val RECORDED = "recorded"
    const val FINDING = "finding"
    const val READY = "ready"
    const val FAILED = "failed"
    const val INTERRUPTED = "interrupted"
    val ALL = setOf(RECORDING, RECORDED, FINDING, READY, FAILED, INTERRUPTED)

    /**
     * The status machine of ADR-011 section 3 ("Meeting status"), as one function every writer calls. [from] null is a meeting that does not exist
     * yet. Every pair not listed is refused: `finding`, `ready` and `failed` never go back to `recording` or `interrupted` (the audio is closed once
     * End has happened), and `recorded` never goes straight to `ready`. A `finding` to `finding` move is the killed pass (nothing is written).
     * `putMeeting` itself still accepts any valid record: it validates fields, not history.
     */
    fun canMove(from: String?, to: String): Boolean = when (from) {
        null -> to == RECORDING
        RECORDING -> to == RECORDED || to == INTERRUPTED
        INTERRUPTED -> to == RECORDING || to == RECORDED
        RECORDED -> to == FINDING
        FINDING -> to == FINDING || to == READY || to == FAILED
        READY -> to == FINDING
        FAILED -> to == FINDING
        else -> false
    }
}

/** How a pass found its speakers and words. */
object PassMode {
    const val ALL_IN_ONE = "all_in_one"
    const val PHONE_WORDS = "phone_words"
    const val PHONE_SEGMENTS = "phone_segments"
    const val PHONE_TURNS = "phone_turns"
    val ALL = setOf(ALL_IN_ONE, PHONE_WORDS, PHONE_SEGMENTS, PHONE_TURNS)
}

/** Recording was paused or lost for [lengthMs] at [atMs] on the meeting clock and then continued. */
data class MeetingGap(val atMs: Long, val lengthMs: Long)

/**
 * Where a killed speaker pass resumes: the flow step reached, attempts so far and the last failure. Holds no key, URL or transcript text.
 * [maybeBilled] is set the moment an upload to a billed step starts and is never cleared by a retry, a failure or a new pass started from a failed or ready
 * meeting: only a saved result clears `pending`. While the meeting is `finding` and it is true, nothing resends by itself (ADR-011 section 3, "How the
 * pass runs"); only the user's tap does. Absent in storage means false.
 */
data class MeetingPending(
    val step: String, val attempts: Int = 0, val failure: String? = null, val maybeBilled: Boolean = false,
    /**
     * The flow the user saw when the pass started: the speaker steps and the speech steps it may use, as one short text ([MeetingPassFlow.key]). A pass
     * sends audio only to the steps named here, and a resume whose flow no longer matches asks the user again. Absent in older records.
     */
    val flow: String? = null,
    /**
     * Set while a plain pass holds parts written under an earlier flow: the key name of that flow's first speech step, empty when it is not known. It
     * stays across resumes, so the note is never called a phone note because the latest run was on the phone. Absent in older records.
     */
    val otherWriter: String? = null,
)

/** The stored meeting summary (ADR-011 section 5). Belongs to the pass [passId]. */
data class MeetingSummaryRecord(val text: String, val model: String, val route: String?, val prompt: String, val passId: String)

/** What the meeting is, apart from its speaker passes. [names] maps a pass id to `{speaker key: display name}`. */
data class MeetingRecord(
    val noteId: String, val status: String, val updatedAt: Long = 0, val gaps: List<MeetingGap> = emptyList(), val speakerCount: Int? = null,
    val pending: MeetingPending? = null, val names: Map<String, Map<String, String>> = emptyMap(), val summary: MeetingSummaryRecord? = null,
) {
    fun json(): JSONObject = JSONObject().put("v", 1).put("status", status).put("updated_at", updatedAt).apply {
        put("gaps", JSONArray().apply { gaps.forEach { put(JSONObject().put("at", it.atMs).put("len", it.lengthMs)) } })
        speakerCount?.let { put("speaker_count", it) }
        pending?.let { p -> put("pending", JSONObject().put("step", p.step).put("attempts", p.attempts).apply { p.failure?.let { put("failure", it) }; if (p.maybeBilled) put("maybe_billed", true); p.flow?.let { put("flow", it) }; p.otherWriter?.let { put("other_writer", it) } }) }
        put("names", JSONObject().apply { names.forEach { (pass, m) -> put(pass, JSONObject().apply { m.forEach { (k, n) -> put(k, n) } }) } })
        summary?.let { s -> put("summary", JSONObject().put("text", s.text).put("model", s.model).put("prompt", s.prompt).put("pass_id", s.passId).apply { s.route?.let { put("route", it) } }) }
    }
}

/** How a pass's speaker step ran. Display names are copied, as versions do, so a later rename of a connection changes nothing here. */
data class SpeakerStepInfo(val route: String? = null, val connectionKind: String? = null, val provider: String = "", val model: String = "")

/**
 * One speaker pass over a meeting: the speakers, the aligned segments, and the user's edits on top ([moves] and [merges]). [merges] maps a
 * merged-away key to the key it joined (`{"D": "B"}`). Every segment refers to a speaker key, so renaming changes every line at once.
 */
data class SpeakerPass(
    val id: String, val createdAt: Long, val versionId: String? = null, val mode: String = PassMode.ALL_IN_ONE, val speakerStep: SpeakerStepInfo = SpeakerStepInfo(),
    val speechSteps: List<SpeechStepRow> = emptyList(), val estimatedParts: List<Int> = emptyList(), val language: String? = null, val audioMs: Long = 0,
    val speakers: List<SpeakerInfo> = emptyList(), val segments: List<SpeakerSegment> = emptyList(), val moves: List<SpeakerMove> = emptyList(),
    val merges: Map<String, String> = emptyMap(),
    /** True when the builder dropped segments to stay under [MeetingPassBuilder.MAX_BYTES]: the recording is complete, the transcript is cut (ADR-011 section 3). */
    val truncated: Boolean = false,
) {
    fun json(): JSONObject = JSONObject().put("v", 1).put("created_at", createdAt).put("mode", mode).put("audio_ms", audioMs).apply {
        if (truncated) put("truncated", true)
        versionId?.let { put("version_id", it) }; language?.let { put("language", it) }
        put("speaker_step", JSONObject().put("provider", speakerStep.provider).put("model", speakerStep.model).apply {
            speakerStep.route?.let { put("route", it) }; speakerStep.connectionKind?.let { put("connection_kind", it) }
        })
        if (speechSteps.isNotEmpty()) put("speech_steps", SpeechStepRow.listToJson(speechSteps))
        put("estimated_parts", JSONArray().apply { estimatedParts.forEach { put(it) } })
        put("speakers", JSONArray().apply { speakers.forEach { put(JSONObject().put("key", it.key).put("source_id", it.sourceId).put("talk_ms", it.talkMs)) } })
        put("segments", JSONArray().apply { segments.forEach { put(JSONObject().put("k", it.key).put("s", it.startMs).put("e", it.endMs).put("t", it.text)) } })
        put("moves", JSONArray().apply { moves.forEach { put(JSONObject().put("i", it.index).put("k", it.key)) } })
        put("merges", JSONObject().apply { merges.forEach { (from, to) -> put(from, to) } })
    }
}

/** Shared by the store and, later, backup restore. Anything outside the contract is rejected, never repaired. */
object MeetingValidator {
    const val MAX_NAME = 100
    const val MAX_TEXT = 1_000
    const val MAX_CODE = 64
    const val MAX_SUMMARY = 30_000
    const val MAX_SEGMENT_TEXT = 10_000
    const val MAX_SEGMENTS = 20_000
    const val MAX_MOVES = 5_000
    const val MAX_GAPS = 1_000
    const val MAX_PARTS = 10_000
    const val MAX_PASSES_NAMED = 20
    const val MAX_ATTEMPTS = 1_000
    /** The 32 lettered speakers plus the `OTHERS` key. */
    const val MAX_KEYS = SpeakerSegments.MAX_SPEAKERS + 1
    /** 4 hours is the hard stop; the rest is slack for gaps and clock drift. */
    const val MAX_MS = 8L * 3_600_000
    const val MAX_TIME = 4_102_444_800_000L

    private fun optional(j: JSONObject, key: String): String? = if (j.isNull(key)) null else j.optString(key).takeIf { it.isNotEmpty() }
    private fun route(raw: String?) = raw == null || raw in UsageSets.ROUTES
    /** An optional boolean: absent is false, a real boolean is itself, anything else (a string, a number) is outside the contract and gives null. */
    private fun strictFlag(j: JSONObject, key: String): Boolean? = if (!j.has(key) || j.isNull(key)) false else j.opt(key) as? Boolean
    /** Characters that look like nothing but are letters, so `isBlank` misses them: Hangul fillers, Braille blank, Khmer inherent vowels, grapheme joiner. */
    private val FILLERS = "\u115F\u1160\u3164\uFFA0\u2800\u17B4\u17B5\u034F"
    /** True when [s] shows nothing: empty, or only spaces, joiners (U+200C, U+200D: they join nothing when no visible character stands beside them) (including the non-breaking U+00A0, U+2007 and U+202F, which `isWhitespace` leaves out), [FILLERS], and marks (variation selectors, combining marks) that have no base to attach to. */
    internal fun blankName(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val type = Character.getType(cp).toByte()
            if (!(Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x200C || cp == 0x200D || cp < 0x10000 && s[i] in FILLERS || type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /** True when the first code point is a combining mark (nonspacing, spacing or enclosing): nothing for it to attach to. */
    private fun startsWithMark(s: String): Boolean {
        if (s.isEmpty()) return false
        val type = Character.getType(s.codePointAt(0)).toByte()
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK
    }

    /**
     * True when [s] is safe to show as a name: no control characters, no format characters (category Cf: bidirectional overrides and
     * isolates, zero width joiners, the byte order mark and the like, which can reorder or hide text), no line or paragraph separator, no
     * private use or unassigned code point (including noncharacters such as U+FFFE: nothing can render them, so they only make a name
     * look empty or spoofed), and no unpaired surrogate (it would be stored as `?`). A code point this runtime does not know yet counts
     * as unassigned, so a very new character may be refused until the platform learns it.
     *
     * One exception to the format character rule: a zero width joiner (U+200D) or non-joiner (U+200C) is part of how Sinhala, Persian and
     * emoji sequences are spelled, so it is allowed when the code point before it and the one after it are each a letter, a mark, or an
     * emoji style symbol (category So or Sk). A joiner that starts or ends the name, follows a space or another joiner, or stands alone
     * is refused. It hides nothing: it sits between two visible characters.
     */
    internal fun cleanName(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (Character.isSurrogate(s[i]) && !Character.isSupplementaryCodePoint(cp)) return false
            if ((cp == 0x200C || cp == 0x200D) && i > 0 && i + 1 < s.length && joinable(s.codePointBefore(i)) && joinable(s.codePointAt(i + 1))) { i += 1; continue }
            when (Character.getType(cp).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.PRIVATE_USE, Character.UNASSIGNED -> return false
            }
            i += Character.charCount(cp)
        }
        return true
    }

    /** True for a letter, a mark, or an emoji style symbol that shows something: what may sit on either side of a joiner. The [FILLERS] look like letters or symbols but show nothing, so they never count. */
    private fun joinable(cp: Int) = !(cp < 0x10000 && cp.toChar() in FILLERS) && when (Character.getType(cp).toByte()) {
        Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER, Character.MODIFIER_LETTER, Character.OTHER_LETTER,
        Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK, Character.OTHER_SYMBOL, Character.MODIFIER_SYMBOL -> true
        else -> false
    }

    /** Rebuilds a record from its payload, or null when anything is outside the contract. Used on every write and read. */
    fun record(noteId: String, j: JSONObject): MeetingRecord? = runCatching {
        if (!NoteLabels.ID.matches(noteId) || j.optInt("v") != 1) return null
        val status = j.getString("status").takeIf { it in MeetingStatus.ALL } ?: return null
        val updated = j.getLong("updated_at"); if (updated !in 0..MAX_TIME) return null
        val gapsJson = j.getJSONArray("gaps"); if (gapsJson.length() > MAX_GAPS) return null
        val gaps = List(gapsJson.length()) { val g = gapsJson.getJSONObject(it); MeetingGap(g.getLong("at"), g.getLong("len")) }
        if (gaps.any { it.atMs !in 0..MAX_MS || it.lengthMs !in 0..MAX_MS }) return null
        val count = if (j.has("speaker_count") && !j.isNull("speaker_count")) j.getInt("speaker_count") else null
        if (count != null && count !in 1..SpeakerSegments.MAX_SPEAKERS) return null
        val pending = j.optJSONObject("pending")?.let { p ->
            val step = p.getString("step"); val attempts = p.getInt("attempts"); val failure = optional(p, "failure")
            if (step.length > MAX_CODE || attempts !in 0..MAX_ATTEMPTS || (failure?.length ?: 0) > MAX_TEXT) return null
            val billed = strictFlag(p, "maybe_billed") ?: return null
            val flow = optional(p, "flow"); if ((flow?.length ?: 0) > MAX_TEXT) return null
            // Empty means "another writer, not known which", so it is kept and not read as absent.
            val other = if (p.isNull("other_writer")) null else p.optString("other_writer"); if ((other?.length ?: 0) > MAX_TEXT) return null
            MeetingPending(step, attempts, failure, billed, flow, other)
        }
        val namesJson = j.getJSONObject("names"); if (namesJson.length() > MAX_PASSES_NAMED) return null
        val names = LinkedHashMap<String, Map<String, String>>()
        for (pass in namesJson.keys()) {
            if (!NoteVersions.VERSION_ID.matches(pass)) return null
            val m = namesJson.getJSONObject(pass); if (m.length() > MAX_KEYS) return null
            val inner = LinkedHashMap<String, String>()
            for (k in m.keys()) {
                val name = m.getString(k)
                if (!SpeakerSegments.KEY.matches(k) || blankName(name) || startsWithMark(name) || name.length > MAX_NAME || !cleanName(name)) return null
                inner[k] = name
            }
            names[pass] = inner
        }
        val summary = j.optJSONObject("summary")?.let { s ->
            val text = s.getString("text"); val model = s.optString("model"); val prompt = s.optString("prompt"); val pass = s.getString("pass_id")
            val route = optional(s, "route")
            if (text.isBlank() || text.length > MAX_SUMMARY || model.length > MAX_TEXT || prompt.length > MAX_CODE || !route(route) ||
                !NoteVersions.VERSION_ID.matches(pass)) return null
            MeetingSummaryRecord(text, model, route, prompt, pass)
        }
        MeetingRecord(noteId, status, updated, gaps, count, pending, names, summary)
    }.getOrNull()

    /** Rebuilds a pass, or null when anything is outside the contract, including a segment, move or merge that names an unknown speaker. */
    fun pass(noteId: String, id: String, j: JSONObject): SpeakerPass? = runCatching {
        if (!NoteLabels.ID.matches(noteId) || !NoteVersions.VERSION_ID.matches(id) || j.optInt("v") != 1) return null
        val created = j.getLong("created_at"); if (created !in 0..MAX_TIME) return null
        val versionId = optional(j, "version_id"); if (versionId != null && !NoteVersions.VERSION_ID.matches(versionId)) return null
        val mode = j.getString("mode").takeIf { it in PassMode.ALL } ?: return null
        val audioMs = j.getLong("audio_ms"); if (audioMs !in 0..MAX_MS) return null
        val language = optional(j, "language"); if ((language?.length ?: 0) > MAX_CODE) return null
        val stepJson = j.getJSONObject("speaker_step")
        val stepRoute = optional(stepJson, "route"); val kind = optional(stepJson, "connection_kind")
        val provider = stepJson.optString("provider"); val model = stepJson.optString("model")
        if (!route(stepRoute) || (kind?.length ?: 0) > MAX_TEXT || provider.length > MAX_TEXT || model.length > MAX_TEXT) return null
        val speechSteps = j.optJSONArray("speech_steps")?.let { if (it.length() > SpeechStepRow.MAX_ROWS) return null else SpeechStepRow.listFromJson(it) }.orEmpty()
        if (!speechSteps.all(VersionValidator::step)) return null
        val partsJson = j.getJSONArray("estimated_parts"); if (partsJson.length() > MAX_PARTS) return null
        val parts = List(partsJson.length()) { partsJson.getInt(it) }; if (parts.any { it !in 0 until MAX_PARTS }) return null
        val speakersJson = j.getJSONArray("speakers"); if (speakersJson.length() > MAX_KEYS) return null
        val speakers = List(speakersJson.length()) {
            val s = speakersJson.getJSONObject(it); SpeakerInfo(s.getString("key"), s.getString("source_id"), s.getLong("talk_ms"))
        }
        val keys = speakers.map { it.key }.toSet()
        if (keys.size != speakers.size || speakers.any { !SpeakerSegments.KEY.matches(it.key) || it.sourceId.length > MAX_TEXT || it.talkMs !in 0..MAX_MS }) return null
        val segmentsJson = j.getJSONArray("segments"); if (segmentsJson.length() > MAX_SEGMENTS) return null
        val segments = List(segmentsJson.length()) {
            val s = segmentsJson.getJSONObject(it); SpeakerSegment(s.getString("k"), s.getLong("s"), s.getLong("e"), s.getString("t"))
        }
        if (segments.any {
                it.key !in keys ||
                    it.startMs < 0 ||
                    it.endMs !in it.startMs..MAX_MS ||
                    it.text.isBlank() ||
                    it.text.length > MAX_SEGMENT_TEXT
            }) return null
        val movesJson = j.getJSONArray("moves"); if (movesJson.length() > MAX_MOVES) return null
        val moves = List(movesJson.length()) { val m = movesJson.getJSONObject(it); SpeakerMove(m.getInt("i"), m.getString("k")) }
        if (moves.any { it.index !in segments.indices || it.key !in keys }) return null
        val mergesJson = j.getJSONObject("merges"); if (mergesJson.length() > MAX_KEYS) return null
        val merges = LinkedHashMap<String, String>()
        for (from in mergesJson.keys()) {
            val to = mergesJson.getString(from)
            if (from !in keys || to !in keys || from == to) return null
            merges[from] = to
        }
        if (merges.values.any { it in merges }) return null   // one hop only: a chain or a cycle has no single answer
        SpeakerPass(id, created, versionId, mode, SpeakerStepInfo(stepRoute, kind, provider, model), speechSteps, parts, language, audioMs, speakers, segments, moves, merges, strictFlag(j, "truncated") ?: return null)
    }.getOrNull()
}

class MeetingDatabase(private val context: Context, name: String = NAME) : SQLiteOpenHelper(context, name, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE meetings (note_id TEXT PRIMARY KEY, epoch INTEGER NOT NULL, updated_at INTEGER NOT NULL, payload BLOB NOT NULL)")
        db.execSQL("CREATE TABLE passes (note_id TEXT NOT NULL, id TEXT NOT NULL, epoch INTEGER NOT NULL, created_at INTEGER NOT NULL, " +
            "payload BLOB NOT NULL, PRIMARY KEY(note_id, id))")
    }
    override fun onConfigure(db: SQLiteDatabase) { db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() } }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unsupported meetings schema")
    /** Closes and deletes the file. The helper creates a fresh empty one on next use. */
    fun wipe() { close(); context.deleteDatabase(databaseName) }
    /** A new file with the current product prefix, apart from the older databases whose names the brand check freezes. */
    companion object { const val NAME = "babblescribe-meetings.db" }
}

/**
 * Encrypted meeting records and speaker passes in their own database, under the history key but a different AAD prefix and a table name
 * inside the AAD, so a meeting blob never opens as a note, version or label, as a pass, or under another note, id or epoch. Not wired into
 * any flow yet.
 */
class MeetingStore(private val db: MeetingDatabase, private val cipher: HistoryCipher) {
    /**
     * Writes [record] for [epoch], replacing the note's meeting row. Returns [MeetingWrite.Refused] (nothing written) when it breaks the
     * contract or its payload passes [MAX_RECORD]: field bounds alone allow more bytes than that, so a rename or a summary can hit it.
     */
    @Synchronized fun putMeeting(record: MeetingRecord, epoch: Long): MeetingWrite {
        if (MeetingValidator.record(record.noteId, record.json()) == null) return MeetingWrite.Refused(MeetingRefusal.CONTRACT)
        val bytes = record.json().toString().toByteArray()
        if (bytes.size > MAX_RECORD) return MeetingWrite.Refused(MeetingRefusal.TOO_LARGE)
        val values = ContentValues().apply {
            put("note_id", record.noteId); put("epoch", epoch); put("updated_at", record.updatedAt)
            put("payload", cipher.encrypt(bytes, aadFor(MEETINGS, record.noteId, "", epoch)))
        }
        check(db.writableDatabase.insertWithOnConflict(MEETINGS, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "Could not save meeting" }
        return MeetingWrite.Saved
    }

    /** Whether any meeting row names this note, whatever its epoch or state. Reads no payload, so it never fails on an unreadable row. */
    @Synchronized fun hasMeetingRow(noteId: String): Boolean =
        db.readableDatabase.query(MEETINGS, arrayOf("note_id"), "note_id=?", arrayOf(noteId), null, null, null, "1").use { it.moveToFirst() }

    /** The note's meeting for [epoch], or null when there is none or it is oversize, will not decrypt or breaks the contract. */
    @Synchronized fun getMeeting(noteId: String, epoch: Long): MeetingRecord? {
        if (!NoteLabels.ID.matches(noteId)) return null
        db.readableDatabase.query(MEETINGS, arrayOf(BOUNDED), "note_id=? AND epoch=?", arrayOf(noteId, epoch.toString()), null, null, null).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return null
            val blob = c.getBlob(0)
            return runCatching {
                MeetingValidator.record(noteId, JsonGuard.objectValue(String(cipher.decrypt(blob, aadFor(MEETINGS, noteId, "", epoch)), Charsets.UTF_8)))
            }.getOrNull()
        }
    }

    /**
     * Writes [pass] and evicts the note's oldest passes down to [MAX_PASSES_PER_NOTE] in one transaction, never [protectedIds] (the passes
     * a version or the summary still points at) and never [pass] itself. Returns [MeetingWrite.Refused] (nothing written) when the pass
     * breaks the contract or passes [MAX_PASS].
     */
    @Synchronized fun putPass(noteId: String, pass: SpeakerPass, epoch: Long, protectedIds: Set<String>, evict: Boolean = true): MeetingWrite {
        if (MeetingValidator.pass(noteId, pass.id, pass.json()) == null) return MeetingWrite.Refused(MeetingRefusal.CONTRACT)
        val bytes = pass.json().toString().toByteArray()
        if (bytes.size > MAX_PASS) return MeetingWrite.Refused(MeetingRefusal.TOO_LARGE)
        val values = ContentValues().apply {
            put("note_id", noteId); put("id", pass.id); put("epoch", epoch); put("created_at", pass.createdAt)
            put("payload", cipher.encrypt(bytes, aadFor(PASSES, noteId, pass.id, epoch)))
        }
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            check(database.insertWithOnConflict(PASSES, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "Could not save pass" }
            val where = "note_id=? AND epoch=?"; val args = arrayOf(noteId, epoch.toString())
            var excess = DatabaseUtils.queryNumEntries(database, PASSES, where, args).toInt() - MAX_PASSES_PER_NOTE
            if (evict && excess > 0) database.query(PASSES, arrayOf("id"), where, args, null, null, "created_at, id").use { c ->
                val ids = mutableListOf<String>(); while (c.moveToNext()) ids += c.getString(0)
                for (id in ids) {
                    if (excess <= 0) break
                    if (id in protectedIds || id == pass.id) continue
                    database.delete(PASSES, "note_id=? AND id=?", arrayOf(noteId, id)); excess--
                }
            }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
        return MeetingWrite.Saved
    }

    /** Removes one pass (the rollback of a note that could not be saved after its pass was written). */
    @Synchronized fun deletePass(noteId: String, id: String) { db.writableDatabase.delete(PASSES, "note_id=? AND id=?", arrayOf(noteId, id)) }

    /** One pass of the note for [epoch], or null as for [getMeeting]. Reads and decrypts only that row. */
    @Synchronized fun getPass(noteId: String, id: String, epoch: Long): SpeakerPass? =
        if (NoteLabels.ID.matches(noteId) && NoteVersions.VERSION_ID.matches(id)) readPasses(noteId, epoch, id).firstOrNull() else null

    /** The note's passes for [epoch], oldest first. Rows that are oversize, will not decrypt or break the contract are left out. */
    @Synchronized fun listPasses(noteId: String, epoch: Long): List<SpeakerPass> =
        if (NoteLabels.ID.matches(noteId)) readPasses(noteId, epoch, null) else emptyList()

    private fun readPasses(noteId: String, epoch: Long, onlyId: String?): List<SpeakerPass> {
        val result = mutableListOf<SpeakerPass>()
        val where = if (onlyId == null) "note_id=? AND epoch=?" else "note_id=? AND epoch=? AND id=?"
        val args = if (onlyId == null) arrayOf(noteId, epoch.toString()) else arrayOf(noteId, epoch.toString(), onlyId)
        db.readableDatabase.query(PASSES, arrayOf("id", BOUNDED), where, args, null, null, "created_at, id").use { c ->
            while (c.moveToNext()) {
                if (c.isNull(1)) continue   // oversize: never read into memory
                val id = c.getString(0); val blob = c.getBlob(1)
                runCatching {
                    MeetingValidator.pass(noteId, id, JsonGuard.objectValue(String(cipher.decrypt(blob, aadFor(PASSES, noteId, id, epoch)), Charsets.UTF_8)))
                }.getOrNull()?.let { result += it }
            }
        }
        return result
    }

    /** Deletes the note's meeting row and every pass. */
    @Synchronized fun delete(noteId: String) {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            database.delete(MEETINGS, "note_id=?", arrayOf(noteId)); database.delete(PASSES, "note_id=?", arrayOf(noteId))
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
    }

    /**
     * Deletes rows whose epoch is not [epoch], and rows whose id is in neither [existingNoteIds] nor [existingRecordingIds]. A meeting has a
     * record before it has a note, so a row whose recording exists is kept. Reads only the plain columns, so nothing is decrypted.
     */
    @Synchronized fun sweep(existingNoteIds: Set<String>, existingRecordingIds: Set<String>, epoch: Long): Int {
        val keep = existingNoteIds + existingRecordingIds
        val database = db.writableDatabase
        var removed = 0
        database.beginTransaction()
        try {
            for ((table, idColumn) in listOf(MEETINGS to null, PASSES to "id")) {
                val stale = mutableListOf<Pair<String, String?>>()
                database.query(table, listOfNotNull("note_id", idColumn, "epoch").toTypedArray(), null, null, null, null, null).use { c ->
                    while (c.moveToNext()) {
                        val note = c.getString(0); val rowEpoch = c.getLong(c.columnCount - 1)
                        if (note !in keep || rowEpoch != epoch) stale += note to idColumn?.let { c.getString(1) }
                    }
                }
                for ((note, id) in stale) {
                    removed += if (id == null) database.delete(table, "note_id=?", arrayOf(note)) else database.delete(table, "note_id=? AND id=?", arrayOf(note, id))
                }
            }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
        return removed
    }

    /** Note ids that have a meeting row for [epoch]. Reads only the plain columns, so nothing is decrypted. */
    @Synchronized fun noteIds(epoch: Long): List<String> {
        val ids = mutableListOf<String>()
        db.readableDatabase.query(MEETINGS, arrayOf("note_id"), "epoch=?", arrayOf(epoch.toString()), null, null, null).use { while (it.moveToNext()) ids += it.getString(0) }
        return ids
    }

    @Synchronized fun wipe() = db.wipe()

    companion object {
        const val MEETINGS = "meetings"
        const val PASSES = "passes"
        /** NUL separators, a domain tag no other store's AAD can start with, and the table name, so no meeting blob opens as a pass. */
        const val AAD_PREFIX = "meetings-v1"
        fun aadFor(table: String, noteId: String, id: String, epoch: Long) = "$AAD_PREFIX\u0000$table\u0000$noteId\u0000$id\u0000$epoch".toByteArray()
        const val MAX_PASSES_PER_NOTE = 10
        /** Plaintext bounds on write; a stored blob above [MAX_BLOB] is ignored on read. */
        const val MAX_RECORD = 200_000
        const val MAX_PASS = 2_000_000
        const val MAX_BLOB = 3_000_000
        /** The payload, or NULL when it is oversize, so an oversize blob is never read into memory. Inlined: a bound parameter would compare as text. */
        private const val BOUNDED = "CASE WHEN length(payload)<=$MAX_BLOB THEN payload END"
    }
}
