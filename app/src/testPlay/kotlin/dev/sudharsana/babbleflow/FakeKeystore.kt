package dev.sudharsana.babbleflow

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * A Keystore that behaves like the real one in the way that matters here: a cipher loads its key on first use and keeps it,
 * and once the key is deleted a cipher that still holds the old one fails. A plain in-memory key would keep working after
 * "deletion" and hide the bug.
 */
internal class FakeKeystore {
    private var key: SecretKey? = null
    private var generation = 0
    var deletes = 0
        private set

    fun delete() { key = null; generation++; deletes++ }

    /** A new cipher, like `AesHistoryCipher.android(alias)`: it takes the key (making one if there is none) on first use and holds it. */
    fun cipher(): HistoryCipher = object : HistoryCipher {
        private var held: SecretKey? = null
        private var heldGeneration = -1
        private val inner = AesHistoryCipher { load() }
        private fun load(): SecretKey {
            if (held == null) {
                val current = key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it; generation++ }
                held = current; heldGeneration = generation
            }
            return held!!
        }
        private fun check() { load(); check(heldGeneration == generation && key != null) { "The Keystore key was deleted" } }
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { check(); return inner.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray { check(); return inner.decrypt(bytes, aad) }
    }
}
