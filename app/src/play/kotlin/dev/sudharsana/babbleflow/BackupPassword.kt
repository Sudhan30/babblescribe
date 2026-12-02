package dev.sudharsana.babbleflow

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import com.nulabinc.zxcvbn.Zxcvbn
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.text.Normalizer

/** One Argon2id parameter set. A key file names its set and the app accepts only the sets in [BackupPassword.PARAMETER_SETS]. */
data class KdfParams(val id: Int, val memoryKiB: Int, val passes: Int, val parallelism: Int, val outputBytes: Int = 32)

/** What is wrong with a candidate backup password. The text for each is written by the screen, not here. */
enum class PasswordProblem {
    /** A lone surrogate: it has no UTF-8 form, and encoding it would turn two different passwords into the same bytes. */
    INVALID_CHARACTERS,
    TOO_SHORT, TOO_COMMON, REPEATED, SEQUENCE, CONTAINS_EMAIL,
    /** zxcvbn estimates fewer than [BackupPassword.MIN_GUESSES] guesses. */
    EASY_TO_GUESS,
}

/** Argon2id could not get its memory. Not a wrong password: the screen says to close other apps and try again. */
class PasswordKeyOutOfMemory(cause: Throwable) : IllegalStateException("Not enough memory to check the backup password", cause)

enum class PasswordStrength(val label: String) {
    INVALID("Not allowed"), TOO_SHORT("Too short"), TOO_COMMON("Too common"), OK("OK"), STRONG("Strong"),
}

/**
 * Backup password rules and key derivation (ADR-008 section 4).
 *
 * **Derivation.** Argon2id from BouncyCastle's lightweight API, called directly: no JCA provider is registered and
 * `Security.insertProviderAt` is never called. The password is NFKC normalised and UTF-8 encoded, never trimmed.
 * The derived key is the only thing the password produces. No hash, tag or other check value of the password exists
 * anywhere, so a guess costs one full Argon2id plus one GCM open of a key file and nothing cheaper.
 *
 * **Rules.** At least 15 characters (the only factor, and no server limits guesses), then a SecLists common password check,
 * repeats, straight sequences, the account name, and an estimate of at least 1e12 guesses from zxcvbn4j. zxcvbn loads its
 * dictionaries on first use, which can take a moment: call [problem] and [strength] off the main thread.
 *
 * **Memory.** The caller owns the [CharArray] it passes and wipes it. The key derivation path ([derive], [passwordBytes])
 * wipes every byte array it makes, and makes a `String` copy only when the password is not already NFKC (the normaliser
 * returns a `String`). The checks ([problem], [strength]) and [suggest] work on `String` values, which the JVM cannot wipe:
 * the typed text already sits in the text field's `String`, and [suggest] builds one more `String` of the draw to rate it. These
 * copies live until the garbage collector reclaims them, so the backup screen must not keep them longer than the dialog.
 */
object BackupPassword {
    /** Parameter set `A1`: 64 MiB, 3 passes, 1 lane, 32 byte output. */
    val A1 = KdfParams(id = 1, memoryKiB = 64 * 1024, passes = 3, parallelism = 1)
    /** Every set a key file may name. A file asking for more is refused before any work. */
    val PARAMETER_SETS: Map<Int, KdfParams> = mapOf(A1.id to A1)
    /** NIST SP 800-63B-4: 15 characters when the password is the only factor, as here (nothing on a server limits guesses). */
    const val MIN_LENGTH = 15
    /** The least estimated guesses (zxcvbn) a password may need: 1e12. */
    const val MIN_GUESSES = 1e12
    /** Estimated guesses at which the strength line says "Strong". */
    const val STRONG_GUESSES = 1e20
    /** zxcvbn gets at most this many characters, as its authors advise; longer input only costs time. */
    private const val ESTIMATE_CHARS = 100
    private const val SUGGESTED_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val SUGGESTED_CHARS = 20

    /** NFKC then UTF-8. The caller wipes the result. A lone surrogate is refused: it cannot be encoded, and a replacement character would let two passwords collide. */
    fun passwordBytes(password: CharArray): ByteArray {
        val view = CharBuffer.wrap(password)
        val normalized: CharSequence = if (Normalizer.isNormalized(view, Normalizer.Form.NFKC)) view else Normalizer.normalize(view, Normalizer.Form.NFKC)
        val encoded = try {
            Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(normalized))
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("The password contains a character that cannot be used")
        }
        val bytes = ByteArray(encoded.remaining())
        encoded.get(bytes)
        if (encoded.hasArray()) encoded.array().fill(0)
        return bytes
    }

    /** Derives the password key for [params] from the listed sets. Takes seconds; call it off the main thread. */
    fun derive(password: CharArray, salt: ByteArray, params: KdfParams): ByteArray {
        require(PARAMETER_SETS[params.id] == params) { "Unsupported key derivation" }
        val bytes = passwordBytes(password)
        try {
            return guardMemory { argon2id(bytes, salt, params.memoryKiB, params.passes, params.parallelism, params.outputBytes) }
        } finally {
            bytes.fill(0)
        }
    }

    /** Turns an [OutOfMemoryError] into [PasswordKeyOutOfMemory], so a phone short of memory does not look like a wrong password or crash the process. */
    internal fun <T> guardMemory(block: () -> T): T = try { block() } catch (e: OutOfMemoryError) { throw PasswordKeyOutOfMemory(e) }

    /** Raw Argon2id with any parameters. For the whitelisted path use [derive]; this exists so the RFC 9106 vector can run. */
    internal fun argon2id(
        password: ByteArray, salt: ByteArray, memoryKiB: Int, passes: Int, parallelism: Int, outputBytes: Int,
        secret: ByteArray? = null, additional: ByteArray? = null,
    ): ByteArray {
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memoryKiB).withIterations(passes).withParallelism(parallelism).withSalt(salt)
            .apply { secret?.let { withSecret(it) }; additional?.let { withAdditional(it) } }
            .build()
        val generator = Argon2BytesGenerator()
        generator.init(parameters)
        val out = ByteArray(outputBytes)
        generator.generateBytes(password, out)
        return out
    }

    // --- Rules ---

    private val commonPasswords: Set<String> by lazy {
        val stream = BackupPassword::class.java.classLoader!!.getResourceAsStream("gdbk/common-passwords.txt")
            ?: error("Bundled common password list is missing")
        stream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toHashSet() }
    }

    private val zxcvbn: Zxcvbn by lazy { Zxcvbn() }

    /**
     * The parts of an email name worth checking: each run of letters and digits of three or more characters ("jane.doe42"
     * gives "jane" and "doe42"), and the whole name with its separators removed ("janedoe42"). All lower case.
     */
    internal fun nameWords(emailName: String?): List<String> {
        val name = emailName?.lowercase()?.trim().orEmpty()
        if (name.isEmpty()) return emptyList()
        val parts = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
        val joined = name.filter { it.isLetterOrDigit() }.takeIf { it.length >= 3 }
        return (parts + listOfNotNull(joined)).distinct()
    }

    /** Estimated guesses for [text], with the parts of the account name counted as known words. */
    internal fun guesses(text: String, emailName: String? = null): Double =
        zxcvbn.measure(text.take(ESTIMATE_CHARS), nameWords(emailName)).guesses

    private fun hasLoneSurrogate(text: CharSequence): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) i += 2
            else if (Character.isSurrogate(c)) return true
            else i++
        }
        return false
    }

    /** The first rule [password] breaks, or null. [emailName] is the part of the account's email before the `@`. */
    fun problem(password: CharSequence, emailName: String? = null): PasswordProblem? {
        if (hasLoneSurrogate(password)) return PasswordProblem.INVALID_CHARACTERS
        val text = Normalizer.normalize(password, Normalizer.Form.NFKC)
        val points = text.codePoints().toArray()
        if (points.size < MIN_LENGTH) return PasswordProblem.TOO_SHORT
        if (isCommon(text)) return PasswordProblem.TOO_COMMON
        if (isRepeated(points)) return PasswordProblem.REPEATED
        if (isSequence(points)) return PasswordProblem.SEQUENCE
        val words = nameWords(emailName)
        val lower = text.lowercase()
        if (words.any { lower.contains(it) }) return PasswordProblem.CONTAINS_EMAIL
        if (guesses(text, emailName) < MIN_GUESSES) return PasswordProblem.EASY_TO_GUESS
        return null
    }

    /** The password, or the password without leading and trailing non-letters, is in the bundled list of common passwords. */
    private fun isCommon(text: String): Boolean {
        val lower = text.lowercase()
        if (lower in commonPasswords) return true
        val stem = lower.trim { !it.isLetter() }
        return stem.length >= 4 && stem in commonPasswords
    }

    /** One character, or a unit of up to three characters, repeated for the whole password. */
    private fun isRepeated(points: IntArray): Boolean = (1..3).any { unit ->
        points.size > unit && points.indices.all { points[it] == points[it % unit] }
    }

    /** Every step is +1, or every step is -1, in code points: "abcdefghijklmno", "zyxwvutsrqponml". */
    private fun isSequence(points: IntArray): Boolean {
        val up = (1 until points.size).all { points[it] - points[it - 1] == 1 }
        val down = (1 until points.size).all { points[it] - points[it - 1] == -1 }
        return up || down
    }

    fun strength(password: CharSequence, emailName: String? = null): PasswordStrength = when (problem(password, emailName)) {
        PasswordProblem.INVALID_CHARACTERS -> PasswordStrength.INVALID
        PasswordProblem.TOO_SHORT -> PasswordStrength.TOO_SHORT
        null -> if (guesses(Normalizer.normalize(password, Normalizer.Form.NFKC), emailName) >= STRONG_GUESSES) PasswordStrength.STRONG else PasswordStrength.OK
        else -> PasswordStrength.TOO_COMMON
    }

    /**
     * A strong password: 20 symbols from an unambiguous 32 symbol alphabet (100 bits), in groups of four joined by `-`
     * (24 characters). A draw that the rules refuse or that does not rate Strong is thrown away and drawn again; at 100 bits
     * that almost never happens, and it costs no measurable entropy. The caller shows it, copies it with the clipboard
     * marked sensitive, and wipes it.
     */
    fun suggest(random: SecureRandom = SecureRandom()): CharArray {
        repeat(20) {
            val candidate = draw(random)
            val text = String(candidate)
            if (problem(text) == null && strength(text) == PasswordStrength.STRONG) return candidate
            candidate.fill('\u0000')
        }
        error("Could not draw a strong password")
    }

    private fun draw(random: SecureRandom): CharArray {
        val raw = ByteArray(SUGGESTED_CHARS)
        random.nextBytes(raw)
        val out = CharArray(SUGGESTED_CHARS + SUGGESTED_CHARS / 4 - 1)
        var at = 0
        for (i in 0 until SUGGESTED_CHARS) {
            if (i > 0 && i % 4 == 0) out[at++] = '-'
            out[at++] = SUGGESTED_ALPHABET[raw[i].toInt() and 31]
        }
        raw.fill(0)
        return out
    }
}

/** The backup password dialog's rules, answered by [BackupPassword]. */
internal object BackupPasswordRules : PasswordRules {
    override fun strength(password: CharSequence, emailName: String?): String = BackupPassword.strength(password, emailName).label

    override fun problem(password: CharSequence, emailName: String?): String? = when (BackupPassword.problem(password, emailName)) {
        null -> null
        PasswordProblem.TOO_SHORT -> "Use at least ${BackupPassword.MIN_LENGTH} characters."
        PasswordProblem.TOO_COMMON, PasswordProblem.EASY_TO_GUESS -> "That password is too easy to guess."
        PasswordProblem.REPEATED -> "Avoid a repeated character or pattern."
        PasswordProblem.SEQUENCE -> "Avoid a simple sequence."
        PasswordProblem.CONTAINS_EMAIL -> "Do not use part of your email address."
        PasswordProblem.INVALID_CHARACTERS -> "That password has a character that cannot be used."
    }

    override fun suggest(): CharArray = BackupPassword.suggest()
}
