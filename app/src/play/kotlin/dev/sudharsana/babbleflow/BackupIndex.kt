package dev.sudharsana.babbleflow

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore

/** One string value store. The app keeps it in a private SharedPreferences file; the tests keep it in memory. */
internal interface IndexStore {
    fun get(): String?
    fun put(value: String): Boolean
    fun clear(): Boolean
}

internal class PrefsIndexStore(context: Context, file: String = "babbleflow_google_backup") : IndexStore {
    private val prefs = context.applicationContext.getSharedPreferences(file, Context.MODE_PRIVATE)
    override fun get(): String? = prefs.getString(KEY, null)
    override fun put(value: String) = prefs.edit().putString(KEY, value).commit()
    override fun clear() = prefs.edit().clear().commit()
    private companion object { const val KEY = "index" }
}

/** One backup run in the log. [code] is a result code such as `OK`, `AUTH`, `QUOTA`, `NETWORK`: never a name, a path or an error text. */
internal data class BackupRun(val atMillis: Long, val code: String, val bytes: Long = 0, val durationMs: Long = 0)

/**
 * The local state of the Google account backup (ADR-008 sections 2 and 7): the connected account's email and the last 20 runs.
 *
 * It is one JSON document sealed with AES-GCM under a non exportable Keystore key, with [GoogleBackupFormat.INDEX_AAD] as the
 * associated data, so the email is never in the clear on disk, in the diagnostics, the usage log or any backup. The access
 * token is never stored here or anywhere: Google Play services holds the grant. An index that cannot be opened (the Keystore
 * key was lost, the value was changed) reads as empty, which the screen shows as not connected.
 */
internal class BackupIndex(
    private val store: IndexStore,
    /**
     * A cipher for ONE operation. It is asked for again on every read and write, never kept: [AesHistoryCipher] loads its Keystore
     * key once and keeps it, so a cipher held across a [wipe] would go on using a key that the wipe deleted and every later write
     * would fail.
     */
    private val cipherFor: () -> HistoryCipher,
    private val deleteKey: () -> Unit = ::deleteKeystoreKey,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(PrefsIndexStore(context), KEYSTORE_CIPHER)

    private val lock = Any()

    /** The email to show for the connected account, or null. */
    fun email(): String? = synchronized(lock) { read()?.optString("email", "")?.ifEmpty { null } }

    /**
     * The account name Google's account picker returned, used for every background request. It can differ from the Drive email
     * (`googlemail.com` and `gmail.com`), so it is kept on its own. Falls back to the email.
     */
    fun account(): String? = synchronized(lock) { read()?.let { it.optString("account", "").ifEmpty { it.optString("email", "") }.ifEmpty { null } } }

    /**
     * Starts a fresh record for a new connection: [email] to show and [account] for Google. Anything from an earlier connection,
     * the run log included, is dropped. Returns false when the record could not be sealed or written; it never throws for that.
     */
    fun connect(email: String, account: String = email): Boolean = synchronized(lock) {
        require(email.isNotBlank() && email.length <= 320 && account.isNotBlank() && account.length <= 320)
        try {
            write(JSONObject().put("v", 1).put("email", email).put("account", account).put("runs", JSONArray()))
        } catch (_: Exception) {
            false
        }
    }

    /** Adds a run to the log, newest last, and keeps only the last [MAX_RUNS]. */
    fun recordRun(code: String, bytes: Long = 0, durationMs: Long = 0): Boolean = synchronized(lock) {
        require(CODE.matches(code))
        // No record means not connected (or wiped meanwhile): a run that outlives a disconnect must not bring the record back.
        val document = read() ?: return false
        val runs = document.optJSONArray("runs") ?: JSONArray()
        val kept = JSONArray()
        val from = maxOf(0, runs.length() - (MAX_RUNS - 1))
        for (i in from until runs.length()) kept.put(runs.get(i))
        kept.put(JSONObject().put("t", clock()).put("code", code).put("bytes", bytes).put("ms", durationMs))
        write(document.put("runs", kept))
    }

    /** The log, oldest first. */
    fun runs(): List<BackupRun> = synchronized(lock) {
        val runs = read()?.optJSONArray("runs") ?: return emptyList()
        (0 until runs.length()).mapNotNull { i ->
            val run = runs.optJSONObject(i) ?: return@mapNotNull null
            BackupRun(run.optLong("t"), run.optString("code", ""), run.optLong("bytes"), run.optLong("ms")).takeIf { CODE.matches(it.code) }
        }
    }

    fun lastRun(): BackupRun? = runs().lastOrNull()

    /** Reads the sealed document with [block]. Null when there is no document (not connected) or it cannot be opened. */
    fun <T> inspect(block: (JSONObject) -> T): T? = synchronized(lock) { read()?.let(block) }

    /**
     * Read, change and write the whole document under the lock. False when there is no document (not connected, or wiped meanwhile:
     * a run that outlives a disconnect cannot bring the record back) or the write fails.
     */
    fun update(block: (JSONObject) -> Unit): Boolean = synchronized(lock) {
        val document = read() ?: return false
        block(document)
        write(document)
    }

    /** Forgets everything and deletes the Keystore key. */
    fun wipe(): Boolean = synchronized(lock) {
        val cleared = store.clear()
        runCatching { deleteKey() }
        cleared
    }

    private fun read(): JSONObject? {
        val encoded = store.get() ?: return null
        return try {
            val plain = cipherFor().decrypt(Base64.decode(encoded, Base64.NO_WRAP), AAD)
            try { JsonGuard.objectValue(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
        } catch (_: Exception) {
            null
        }
    }

    private fun write(document: JSONObject): Boolean {
        val plain = document.toString().toByteArray(Charsets.UTF_8)
        try {
            return store.put(Base64.encodeToString(cipherFor().encrypt(plain, AAD), Base64.NO_WRAP))
        } catch (_: Exception) {
            return false // a lost or unusable Keystore key: the caller treats it as "not saved"
        } finally {
            plain.fill(0)
        }
    }

    companion object {
        const val MAX_RUNS = 20

        /** A NEW Keystore backed cipher on every call, never one that is kept: see [cipherFor]. */
        internal val KEYSTORE_CIPHER: () -> HistoryCipher = { AesHistoryCipher.android(GoogleBackupFormat.KEYSTORE_ALIAS) }
        private val AAD = GoogleBackupFormat.INDEX_AAD.toByteArray(Charsets.UTF_8)
        private val CODE = Regex("[A-Z_]{2,24}")

        private fun deleteKeystoreKey() {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(GoogleBackupFormat.KEYSTORE_ALIAS)
        }
    }
}
