package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom
import java.text.Normalizer

class BackupPasswordTest {
    @Test fun `rules table`() {
        val cases = listOf(
            Triple("short1!", null, PasswordProblem.TOO_SHORT),
            Triple("fourteenchars!", null, PasswordProblem.TOO_SHORT),
            Triple("", null, PasswordProblem.TOO_SHORT),
            Triple("password1234567", null, PasswordProblem.TOO_COMMON),
            Triple("Password1234567", null, PasswordProblem.TOO_COMMON),
            Triple("!!!!letmein!!!!", null, PasswordProblem.TOO_COMMON),
            Triple("aaaaaaaaaaaaaaaa", null, PasswordProblem.REPEATED),
            Triple("abababababababa", null, PasswordProblem.REPEATED),
            Triple("abcabcabcabcabcabc", null, PasswordProblem.REPEATED),
            Triple("abcdefghijklmnop", null, PasswordProblem.SEQUENCE),
            Triple("zyxwvutsrqponmlk", null, PasswordProblem.SEQUENCE),
            Triple("sudhan-fox-lamp-tent-quartz", "sudhan", PasswordProblem.CONTAINS_EMAIL),
            Triple("SUDHAN-fox-lamp-tent-quartz", "sudhan", PasswordProblem.CONTAINS_EMAIL),
        )
        for ((password, email, expected) in cases) assertEquals(password, expected, BackupPassword.problem(password, email))
        for (ok in listOf("correct horse battery staple", "Zebra-lamp-42-quartz-tent", "வணக்கம் உலகம் மீண்டும் வருக", "x7Kp2mQ9vL4tRw8Z")) {
            assertNull(ok, BackupPassword.problem(ok, "sudhan"))
        }
        assertNull("a short email name is not checked", BackupPassword.problem("ab-fox-lamp-tent-quartz", "ab"))
        assertNull(BackupPassword.problem("fox-lamp-tent-quartz-ember", null))
    }
    @Test fun `an email name is checked part by part`() {
        assertEquals(listOf("jane", "doe42", "janedoe42"), BackupPassword.nameWords("jane.doe42"))
        assertEquals(PasswordProblem.CONTAINS_EMAIL, BackupPassword.problem("janedoe422024!!", "jane.doe42"))
        assertEquals(PasswordProblem.CONTAINS_EMAIL, BackupPassword.problem("Xq-jane-lamp-fox-tent", "jane.doe42"))
        assertEquals(PasswordProblem.CONTAINS_EMAIL, BackupPassword.problem("tent-DOE42-lamp-fox-quartz-yodel", "jane.doe42"))
        assertEquals(PasswordProblem.CONTAINS_EMAIL, BackupPassword.problem("Xq-john_smith99-lamp-fox", "john_smith99"))
        assertEquals(PasswordProblem.CONTAINS_EMAIL, BackupPassword.problem("tent-smith-lamp-fox-quartz", "john+smith"))
        assertEquals("a part under three characters is not checked", emptyList<String>(), BackupPassword.nameWords("a.b"))
        assertNull(BackupPassword.problem("fox-lamp-tent-quartz-ember", "jane.doe42"))
        assertNull(BackupPassword.problem("fox-lamp-tent-quartz-ember", null))
        assertNull(BackupPassword.problem("fox-lamp-tent-quartz-ember", ""))
    }
    @Test fun `every weak example from the audit is refused`() {
        val weak = listOf(
            "123456789012", "111111111112", "passwordpassword", "monkeymonkey", "qwertyqwerty", "1qaz2wsx3edc",
            "P@ssw0rd2024", "!!password!!", "01011990!!!!",
            // The same ideas stretched past 15 characters.
            "123456789012345", "1234567890123456", "1111111111111112", "passwordpasswordpassword", "monkeymonkeymonkey",
            "qwertyqwertyqwerty", "1qaz2wsx3edc4rfv", "1qaz2wsx3edc4rfv5tgb", "P@ssw0rd2024!!!!", "P@ssw0rd2024P@ssw0rd2024",
            "!!!!password!!!!", "!!!!!!password!!!!!!", "01011990!!!!!!!", "01011990010119900101",
            "iloveyouiloveyou", "letmeinletmein1", "Summer2024Summer2024", "Welcome12345678", "Qwerty123456789!", "abc123abc123abc123",
        )
        for (password in weak) assertNotNull("$password should be refused", BackupPassword.problem(password, "sudhan"))
    }
    @Test fun `the guess estimate is what refuses an easy password`() {
        // Not common, not repeated, not a sequence, not the account name: only the estimate stops these.
        for (easy in listOf("Summer2024Summer2024", "Welcome12345678", "Qwerty123456789!")) {
            assertTrue(easy, BackupPassword.guesses(easy) < BackupPassword.MIN_GUESSES)
        }
        assertTrue(BackupPassword.guesses("Zebra-lamp-42-quartz-tent") >= BackupPassword.MIN_GUESSES)
    }
    @Test fun `length counts characters after normalisation and leaves spaces alone`() {
        // Spaces count as characters and are never trimmed: 13 and 14 characters are short, a space at either end counts.
        assertEquals(PasswordProblem.TOO_SHORT, BackupPassword.problem("x7Kp2mQ9vL4t "))
        assertEquals(PasswordProblem.TOO_SHORT, BackupPassword.problem(" x7Kp2mQ9vL4t "))
        assertNull(BackupPassword.problem(" x7Kp2mQ9vL4tRw "))
        // Fifteen full-width letters normalise to fifteen ASCII letters.
        assertEquals(PasswordProblem.TOO_SHORT, BackupPassword.problem("ｑｕａｒｔｚｌａｍｐｆｏｘ"))
        assertNull(BackupPassword.problem("ｑｕａｒｔｚｌａｍｐｆｏｘｅｍｂｅｒ"))
    }
    @Test fun `a lone surrogate is refused as a password and as key material`() {
        val lone = "valid prefix words \uD800 and more words"
        assertEquals(PasswordProblem.INVALID_CHARACTERS, BackupPassword.problem(lone))
        assertEquals(PasswordStrength.INVALID, BackupPassword.strength(lone))
        assertEquals(PasswordProblem.INVALID_CHARACTERS, BackupPassword.problem("valid prefix words \uDC00 and more words"))
        assertThrows(IllegalArgumentException::class.java) { BackupPassword.passwordBytes(lone.toCharArray()) }
        // Two different lone surrogates must never reach the KDF as the same bytes.
        assertThrows(IllegalArgumentException::class.java) { BackupPassword.derive("abc\uD800".toCharArray(), ByteArray(16), BackupPassword.A1) }
        // A real pair is fine.
        assertNull(BackupPassword.problem("emoji \uD83D\uDE00 fox lamp tent quartz"))
        assertEquals(4, BackupPassword.passwordBytes("\uD83D\uDE00".toCharArray()).size)
    }
    @Test fun `strength line`() {
        assertEquals("Too short", BackupPassword.strength("abc").label)
        assertEquals("Too common", BackupPassword.strength("password1234567").label)
        assertEquals("Too common", BackupPassword.strength("aaaaaaaaaaaaaaaa").label)
        assertEquals("Too common", BackupPassword.strength("Welcome12345678").label)
        assertEquals("OK", BackupPassword.strength("correct horse battery").label)
        assertEquals("Strong", BackupPassword.strength("Zebra-lamp-42-quartz-tent-ember-yodel").label)
    }
    @Test fun `the common password list is bundled and strips both ends`() {
        assertEquals(PasswordProblem.TOO_COMMON, BackupPassword.problem("iloveyou123456789"))
        assertEquals(PasswordProblem.TOO_COMMON, BackupPassword.problem("QWERTYUIOP1234567"))
        assertEquals(PasswordProblem.TOO_COMMON, BackupPassword.problem("!!!!!!!!letmein!!!!!!!!"))
        assertEquals(PasswordProblem.TOO_COMMON, BackupPassword.problem("0000dragon00000000000"))
    }
    @Test fun `memory exhaustion is a clear error and never a wrong password`() {
        val error = assertThrows(PasswordKeyOutOfMemory::class.java) { BackupPassword.guardMemory<Unit> { throw OutOfMemoryError("test") } }
        assertTrue(IllegalStateException::class.java.isInstance(error) && !IllegalArgumentException::class.java.isInstance(error))
        assertEquals("Not enough memory to check the backup password", error.message)
        assertEquals(7, BackupPassword.guardMemory { 7 })
    }
    @Test fun `suggested passwords have 100 bits in groups of four and pass every rule`() {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val seen = mutableSetOf<String>()
        repeat(500) {
            val suggestion = String(BackupPassword.suggest())
            assertTrue(seen.add(suggestion))
            assertEquals(24, suggestion.length)
            val groups = suggestion.split('-')
            assertEquals(5, groups.size)
            groups.forEach { group -> assertEquals(4, group.length); assertTrue(group.all { it in alphabet }) }
            assertNull(suggestion, BackupPassword.problem(suggestion, "sudhan"))
            assertEquals(suggestion, PasswordStrength.STRONG, BackupPassword.strength(suggestion, "sudhan"))
        }
        assertEquals(32, alphabet.toSet().size)
        assertTrue("no look-alikes", alphabet.none { it in "IO01" })
    }
    @Test fun `suggest uses the supplied random source and all symbols can appear`() {
        val all = StringBuilder()
        repeat(100) { all.append(String(BackupPassword.suggest(SecureRandom()))) }
        assertEquals(32, all.filter { it != '-' }.toSet().size)
    }
    @Test fun `the password becomes NFKC UTF-8 bytes without trimming`() {
        val composed = "café pass"
        val decomposed = Normalizer.normalize(composed, Normalizer.Form.NFD)
        assertNotEquals(composed, decomposed)
        assertArrayEquals(BackupPassword.passwordBytes(composed.toCharArray()), BackupPassword.passwordBytes(decomposed.toCharArray()))
        assertArrayEquals("abc".toByteArray(), BackupPassword.passwordBytes("ａｂｃ".toCharArray()))
        assertArrayEquals(" abc ".toByteArray(), BackupPassword.passwordBytes(" abc ".toCharArray()))
        assertArrayEquals("வணக்கம்".toByteArray(Charsets.UTF_8), BackupPassword.passwordBytes("வணக்கம்".toCharArray()))
    }
    @Test fun `derive accepts only whitelisted parameter sets`() {
        val salt = ByteArray(16)
        for (bad in listOf(BackupPassword.A1.copy(memoryKiB = Int.MAX_VALUE), BackupPassword.A1.copy(passes = 1_000_000_000),
            BackupPassword.A1.copy(parallelism = 255), BackupPassword.A1.copy(id = 2), BackupPassword.A1.copy(memoryKiB = 65_535), BackupPassword.A1.copy(outputBytes = 64))) {
            // CPU time of this thread after one untimed refusal: a derivation that ran would cost seconds of CPU here, a busy runner costs none.
            val (_, ms) = cpuMillisOf { try { BackupPassword.derive("x".toCharArray(), salt, bad); fail("$bad") } catch (_: IllegalArgumentException) { } }
            assertTrue("refused before any work, took $ms ms of CPU", ms < 200)
        }
    }
    @Test fun `the derived key depends on password and salt and does not echo the password`() {
        val salt = ByteArray(16) { it.toByte() }
        val p = BackupPassword.A1.copy(memoryKiB = 65_536)
        val one = BackupPassword.derive("correct horse".toCharArray(), salt, p)
        assertEquals(32, one.size)
        assertArrayEquals(one, BackupPassword.derive("correct horse".toCharArray(), salt, p))
        assertFalse(one.contentEquals(BackupPassword.derive("correct horsf".toCharArray(), salt, p)))
        assertFalse(one.contentEquals(BackupPassword.derive("correct horse".toCharArray(), ByteArray(16) { 1 }, p)))
    }
}
