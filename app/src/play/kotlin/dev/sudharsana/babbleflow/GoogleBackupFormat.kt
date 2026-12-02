package dev.sudharsana.babbleflow

/**
 * Frozen identifiers of the Google backup format family (ADR-008 section 4). Never change: every key file, manifest and blob
 * already in a user's Google account depends on these exact bytes.
 *
 * The family is separate from [LegacyFormat] on purpose. It reuses none of that file's magics or AAD strings, the `BFLOW1`
 * prefix or the `.babbleflow` extensions, so a key file can never be mistaken for a file backup and a later rename cannot
 * touch it. [GoogleBackupFormatTest] fails if any literal is edited.
 */
object GoogleBackupFormat {
    /** Eight ASCII bytes at the start of a key file. */
    const val KEY_MAGIC = "GDBKKEY1"
    /** Eight ASCII bytes at the start of a sealed manifest. */
    const val MANIFEST_MAGIC = "GDBKMAN1"
    /** Eight ASCII bytes at the start of a sealed blob. */
    const val BLOB_MAGIC = "GDBKBLB1"

    /** AAD and HKDF prefix of the whole family. */
    const val PREFIX = "gdbk-v1"
    /** HKDF info for the subkey that encrypts blobs. */
    const val SUBKEY_BLOB = "gdbk-v1 subkey blob"
    /** HKDF info for the subkey that names blobs (HMAC key). */
    const val SUBKEY_NAME = "gdbk-v1 subkey name"
    /** HKDF info for the subkey that encrypts manifests. */
    const val SUBKEY_MANIFEST = "gdbk-v1 subkey manifest"
    /** HKDF info for the subkey that authenticates the key file (HMAC key). */
    const val SUBKEY_KEY_AUTH = "gdbk-v1 subkey key auth"
    /** MAC input prefix of a key file seal. */
    const val KEY_AUTH_INFO = "gdbk-v1 key file seal"
    /** HKDF info for the public key id derived from the backup master key. */
    const val KEY_ID_INFO = "gdbk-v1 key id"
    /** HKDF info prefix of a per blob key; the blob name follows it. */
    const val BLOB_INFO = "gdbk-v1 blob"

    /** AAD of the sealed local `BackupIndex` (account email and run log), and the Keystore alias of the key that seals it. */
    const val INDEX_AAD = "gdbk-v1 index"
    const val KEYSTORE_ALIAS = "babblescribe_google_backup_v1"

    const val VERSION = 1
    /** KDF id written in a key file: Argon2id version 1.3. */
    const val KDF_ARGON2ID = 1

    /** Component ids written in a blob header. */
    const val COMPONENT_MANIFEST = 0
    const val COMPONENT_NOTES = 1
    const val COMPONENT_SETTINGS = 2
    const val COMPONENT_RECORDING_AUDIO = 3
    const val COMPONENT_RECORDING_DETAILS = 4
    /** Connections and flows without keys (G10). */
    const val COMPONENT_ROUTING = 5

    const val KEY_ID_BYTES = 16
    const val MASTER_KEY_BYTES = 32
    const val BLOB_SALT_BYTES = 32
    const val KDF_SALT_BYTES = 16
    /** Plaintext bytes per sealed chunk (1 MiB). */
    const val CHUNK_BYTES = 1 shl 20
    const val TAG_BYTES = 16
    /** Most chunks a blob may hold (16 GiB of plaintext). */
    const val MAX_CHUNKS = 16_384
    /** Small blobs and manifests are padded to a multiple of this many bytes (16 KiB). */
    const val PAD_BYTES = 16 * 1024
    /** A sealed manifest may hold at most this much JSON (1 MiB). */
    const val MAX_MANIFEST_BYTES = 1 shl 20
}
