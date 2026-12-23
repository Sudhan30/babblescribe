package dev.sudharsana.babbleflow

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Stores API credentials encrypted with a non-exportable Android Keystore key. */
object SecureKeyStorage {
    private const val SECURE_PREFS = "babbleflow_secure"
    private const val KEY_ALIAS = "babbleflow_api_key_encryption"
    private const val GROQ_KEY = "groq_api_key"
    private const val CLEANUP_KEY = "cleanup_api_key"
    private const val LEGACY_GROQ_KEY = "api_key"
    private const val AES_GCM_TAG_BITS = 128
    private const val BACKUP_KEY = "backup_recovery_key"
    private val lock = Any()

    fun groqApiKey(context: Context): String = synchronized(lock) {
        val legacyPrefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val encrypted = securePrefs(context).getString(GROQ_KEY, null)
        if (encrypted != null) {
            val decrypted = decrypt(encrypted) ?: return@synchronized ""
            if (legacyPrefs.contains(LEGACY_GROQ_KEY) &&
                !legacyPrefs.edit().remove(LEGACY_GROQ_KEY).commit()
            ) return@synchronized ""
            return@synchronized decrypted
        }

        val legacyKey = legacyPrefs.getString(LEGACY_GROQ_KEY, null)
        if (legacyKey.isNullOrBlank()) return@synchronized ""

        try {
            check(securePrefs(context).edit().putString(GROQ_KEY, encrypt(legacyKey)).commit())
            check(context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit()
                .remove(LEGACY_GROQ_KEY).commit())
            legacyKey
        } catch (_: Exception) {
            ""
        }
    }

    fun cleanupApiKey(context: Context): String = synchronized(lock) {
        securePrefs(context).getString(CLEANUP_KEY, null)?.let { decrypt(it) } ?: ""
    }

    fun saveGroqApiKey(context: Context, value: String) = save(context, GROQ_KEY, value)

    fun saveCleanupApiKey(context: Context, value: String) = save(context, CLEANUP_KEY, value)

    fun profileApiKey(context: Context, id: String): String = synchronized(lock) {
        securePrefs(context).getString("profile_" + id, null)?.let { decrypt(it) } ?: ""
    }
    fun saveProfileApiKey(context: Context, id: String, value: String) = save(context, "profile_" + id, value)

    /** [profileApiKey], but throws for a stored key that cannot be read right now (see [openBackupSlot]), so it is never taken for no key. */
    internal fun readableProfileApiKey(context: Context, id: String): String = synchronized(lock) {
        checkNotNull(openBackupSlot(securePrefs(context).getString("profile_" + id, null)) {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(KEY_ALIAS, null) as? SecretKey
        })
    }

    /**
     * One profile key slot exactly as stored: the encrypted text, or null for an empty slot. A slot the Keystore cannot decrypt is still
     * a stored slot, which [profileApiKey] cannot tell from an empty one. The text never leaves this class's callers: [toString] hides it.
     */
    internal class KeySlot internal constructor(internal val raw: String?) {
        override fun toString(): String = javaClass.simpleName
    }

    /** The slot as stored. Needs no Keystore, so it works when the Keystore does not. */
    internal fun profileSlot(context: Context, id: String): KeySlot = synchronized(lock) { KeySlot(securePrefs(context).getString("profile_" + id, null)) }

    /** Puts [slot] back as it was, byte for byte, with no Keystore. True when the commit succeeded. */
    internal fun restoreProfileSlot(context: Context, id: String, slot: KeySlot): Boolean = synchronized(lock) {
        val editor = securePrefs(context).edit()
        if (slot.raw == null) editor.remove("profile_" + id) else editor.putString("profile_" + id, slot.raw)
        editor.commit()
    }

    fun serverApiKey(context: Context): String = synchronized(lock) {
        securePrefs(context).getString("server_api_key", null)?.let { decrypt(it) } ?: ""
    }

    fun saveServerApiKey(context: Context, value: String) = save(context, "server_api_key", value)

    fun backupRecoveryKey(context:Context):String = storedBackupKey(context).orEmpty()

    /** The backup recovery key, "" when a new one may be stored, or null when a key is stored that cannot be read right now. Never throws. */
    fun storedBackupKey(context:Context):String? = synchronized(lock) {
        openBackupSlot(securePrefs(context).getString(BACKUP_KEY,null)) {
            // getKey answers null only when there is no entry and throws for anything else; containsAlias also says false when the lookup fails.
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(KEY_ALIAS, null) as? SecretKey
        }
    }

    /** Refuses, by throwing, to write over a stored key that cannot be read right now. */
    fun saveBackupRecoveryKey(context:Context,value:String) = synchronized(lock) {
        check(storedBackupKey(context) != null)
        save(context,BACKUP_KEY,value)
    }

    /**
     * What [raw] holds. "" only when there is nothing to lose: an empty slot, or a certain loss (the Keystore entry is gone, the tag does not match
     * that entry, or the text is not one this app wrote). Any other failure is null, because the Keystore may answer next time. A Keystore that
     * fails for good cannot encrypt either, so refusing here takes away no key that could have been written.
     */
    internal fun openBackupSlot(raw: String?, key: () -> SecretKey?): String? {
        if (raw == null) return ""
        val encoded = runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrNull() ?: return ""
        if (encoded.size <= 12) return ""
        return try {
            val secret = key() ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(AES_GCM_TAG_BITS, encoded.copyOfRange(0, 12)))
            String(cipher.doFinal(encoded.copyOfRange(12, encoded.size)), Charsets.UTF_8)
        } catch (_: AEADBadTagException) {
            ""
        } catch (_: Exception) {
            null
        }
    }

    private fun save(context: Context, preferenceKey: String, value: String) = synchronized(lock) {
        val editor = securePrefs(context).edit()
        if (value.isBlank()) editor.remove(preferenceKey)
        else editor.putString(preferenceKey, encrypt(value))
        check(editor.commit())
        if (preferenceKey == GROQ_KEY) {
            check(context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit()
                .remove(LEGACY_GROQ_KEY).commit())
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val encoded = cipher.iv + encrypted
        return Base64.encodeToString(encoded, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String? {
        return try {
            val encoded = Base64.decode(value, Base64.NO_WRAP)
            if (encoded.size <= 12) return null
            val iv = encoded.copyOfRange(0, 12)
            val encrypted = encoded.copyOfRange(12, encoded.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(AES_GCM_TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    private fun securePrefs(context: Context) =
        context.getSharedPreferences(SECURE_PREFS, Context.MODE_PRIVATE)
}
