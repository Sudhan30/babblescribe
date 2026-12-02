package dev.sudharsana.babbleflow

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What loading found. [unreadable] is true when a file exists but could not be decrypted or parsed: the set is then empty and the file is left alone. */
class SnippetLoad(val set: SnippetSet, val unreadable: Boolean)

/**
 * ADR-010 BW-006: the user's snippets in one encrypted file. AES-GCM through the history key with its own AAD (`snippets-v1\u0000`), so a snippet
 * blob can never be opened as a note, a label or a version, and none of those as snippets. The plaintext is `{v:1, cue, items}`, at most
 * [SnippetRules.FILE_MAX_BYTES]. Written atomically (temporary file, then rename). Not tied to the history epoch: snippets are settings, so
 * Clear history keeps them. A file that fails to decrypt or parse loads as empty with `unreadable = true` and is never rewritten until the user saves.
 * Nothing here logs.
 */
class SnippetStore(private val file: File, private val cipher: HistoryCipher) {
    /** Reads the file. Never writes. A missing file is an empty set; a damaged, oversized, foreign or tampered one is empty and unreadable. */
    @Synchronized fun load(): SnippetLoad {
        if (!file.exists()) return SnippetLoad(SnippetSet(), false)
        return try {
            val blob = file.readBytes()
            require(blob.size <= SnippetRules.FILE_MAX_BYTES + OVERHEAD)
            SnippetLoad(decode(cipher.decrypt(blob, AAD)), false)
        } catch (e: Exception) { SnippetLoad(SnippetSet(), true) }
    }

    /**
     * Replaces the file with [set]. Refuses (and leaves the file as it was) a set that breaks a rule, is over [SnippetRules.MAX_SNIPPETS], or encodes
     * to more than [SnippetRules.FILE_MAX_BYTES]. [command] is the voice command phrase when voice commands are on.
     */
    @Synchronized fun save(given: SnippetSet, command: String? = null) {
        // Stored as NFC, exactly as typed otherwise.
        val set = SnippetSet(SnippetRules.stored(given.cue), given.items.map { it.copy(trigger = SnippetRules.stored(it.trigger), expansion = SnippetRules.stored(it.expansion)) })
        require(SnippetRules.checkCue(set.cue, set.items, command).ok) { "Bad cue" }
        require(set.items.size <= SnippetRules.MAX_SNIPPETS) { "Too many snippets" }
        val (accepted, refused) = SnippetRules.revalidate(set.items, set.cue, command)
        require(refused.isEmpty() && accepted.size == set.items.size) { "A snippet breaks a rule" }
        val bytes = encode(set)
        require(bytes.size <= SnippetRules.FILE_MAX_BYTES) { "Your snippets are too large" }
        val blob = cipher.encrypt(bytes, AAD)
        cached = null
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".part")
        temporary.writeBytes(blob)
        check(temporary.renameTo(file) || (file.delete() && temporary.renameTo(file))) { "Could not save snippets" }
    }

    /** Deletes the file and any half written one. */
    @Synchronized fun wipe() {
        cached = null
        file.delete(); File(file.parentFile, file.name + ".part").delete()
    }

    // The prepared index of the last file read, kept while the file is unchanged, so a take costs a stat and not a decrypt.
    private class Cached(val modified: Long, val length: Long, val command: String?, val index: SnippetIndex)
    private var cached: Cached? = null

    /**
     * The snippets prepared for a take ([command] is the voice command phrase while voice commands are on). An unreadable or missing file is an empty index.
     * The command check and the tokenising of every trigger happen here, once per change of the file, not per take.
     */
    @Synchronized fun index(command: String?): SnippetIndex {
        if (!file.exists()) { cached = null; return SnippetIndex.EMPTY }
        val modified = file.lastModified(); val length = file.length()
        cached?.takeIf { it.modified == modified && it.length == length && it.command == command }?.let { return it.index }
        val index = SnippetIndex.build(load().set, command)
        cached = Cached(modified, length, command, index)
        return index
    }

    companion object {
        const val FILE_NAME = "user-snippets.bin"
        const val VERSION = 1
        /** A domain tag followed by a NUL: no note ("$id:$created"), label, version or other AAD can equal it. */
        val AAD = "snippets-v1\u0000".toByteArray()
        /** The IV and the GCM tag around the plaintext. */
        private const val OVERHEAD = 28

        @Volatile private var instance: SnippetStore? = null
        /** One store for the process, so its lock is the only lock on the file. */
        fun get(c: Context): SnippetStore = instance ?: synchronized(this) {
            instance ?: SnippetStore(File(c.noBackupFilesDir, FILE_NAME), AesHistoryCipher.android()).also { instance = it }
        }

        internal fun encode(set: SnippetSet): ByteArray = JSONObject().put("v", VERSION).put("cue", set.cue).put("items", JSONArray().apply {
            set.items.forEach { put(JSONObject().put("id", it.id).put("trigger", it.trigger).put("expansion", it.expansion).put("created_at", it.createdAt).put("updated_at", it.updatedAt)) }
        }).toString().toByteArray(Charsets.UTF_8)

        /** Strict: a wrong version, a bad id, a value that breaks a rule, a duplicate or a collision makes the whole file unreadable rather than repaired. */
        internal fun decode(bytes: ByteArray): SnippetSet {
            val j = JsonGuard.objectValue(String(bytes, Charsets.UTF_8))
            require(j.getInt("v") == VERSION)
            val cue = j.getString("cue")
            val array = j.getJSONArray("items")
            require(array.length() <= SnippetRules.MAX_SNIPPETS)
            val items = (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                Snippet(o.getString("id"), o.getString("trigger"), o.getString("expansion"), o.getLong("created_at"), o.getLong("updated_at"))
            }
            require(SnippetRules.checkCue(cue, items, null).ok)
            require(items.all { ID.matches(it.id) && it.createdAt >= 0 && it.updatedAt >= 0 && it.trigger == SnippetRules.stored(it.trigger) && it.expansion == SnippetRules.stored(it.expansion) })
            val (accepted, refused) = SnippetRules.revalidate(items, cue, null)
            require(refused.isEmpty() && accepted.size == items.size)
            return SnippetSet(cue, items)
        }
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
