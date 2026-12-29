package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

@Implements(ClipboardManager::class)
class RefusingClipboard {
    @Implementation protected fun setPrimaryClip(clip: ClipData) { throw RuntimeException("android.os.TransactionTooLargeException") }
}

/** Text that goes to the clipboard, a share or an email is cleaned first, and a refusal for size is said plainly. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextLeavingAppTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private fun tag(s: String) = s.map { String(Character.toChars(0xE0000 + it.code)) }.joinToString("")
    private val hidden = "he" + tag("x") + "l\u200Blo\u0007"

    private fun started(): Intent = shadowOf(c).nextStartedActivity

    @Test fun `copy, share and email send cleaned text`() {
        TranscriptActions.copy(c, hidden)
        val clipboard = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("hello", clipboard.primaryClip!!.getItemAt(0).text.toString())

        val context = object : ContextWrapper(c) {
            override fun startActivity(intent: Intent) = c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        TranscriptActions.share(context, hidden, subject = hidden)
        @Suppress("DEPRECATION") val shared = started().getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("hello", shared.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("hello", shared.getStringExtra(Intent.EXTRA_SUBJECT))

        TranscriptRewrite.openEmail(context, "Subject: $hidden\n$hidden")
        val email = started()
        assertEquals("hello", email.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("hello", email.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun `a share or an email the system refuses is reported and does not crash`() {
        val context = object : ContextWrapper(c) {
            override fun startActivity(intent: Intent) { throw RuntimeException("android.os.TransactionTooLargeException") }
        }
        TranscriptActions.share(context, "a".repeat(600_000))
        assertEquals(c.getString(R.string.recordings_action_failed), ShadowToast.getTextOfLatestToast())
    }

    @Config(shadows = [RefusingClipboard::class])
    @Test fun `a copy the system refuses is reported and does not crash`() {
        TranscriptActions.copy(c, "a".repeat(600_000))
        assertEquals(c.getString(R.string.recordings_action_failed), ShadowToast.getTextOfLatestToast())
    }

    @Test fun `every invisible carrier goes and the marks that scripts need stay`() {
        val selector = String(Character.toChars(0xE0101))
        assertEquals("abcd", sanitizeInsertedText("a\u2060b\u2063c\u200B$selector" + "d"))
        assertEquals("one\ntwo\nthree", sanitizeInsertedText("one\u2028two\u2029three\u2028"))
        val kept = listOf(
            "க்‌ஷ தமிழ்", "क्‍ष हिन्दी", "می‌خواهم", "👨‍👩‍👧‍👦 ❤️ ☝︎",
            "🏴${tag("gbsct")}${String(Character.toChars(0xE007F))} 🇮🇳",
            // Thai and Khmer mark where a line may break with a zero width space.
            "ภาษา\u200Bไทย", "ភាសា\u200Bខ្មែរ",
        )
        for (text in kept) assertEquals(text, sanitizeInsertedText(text))
        assertEquals("a ภ b", sanitizeInsertedText("a ภ\u200B b"))
        val once = sanitizeInsertedText("ภ\u200B\u200B\u200Bไ a\u200B\u2060\u200Bb")
        assertEquals("ภ\u200Bไ ab", once)
        assertEquals(once, sanitizeInsertedText(once))
    }

    private val oldMerge = Regex("(?<=[0-9])[,. \\u00a0\\u2009\\u202f'](?=(?:[0-9]{2}[,. \\u00a0\\u2009\\u202f'])*[0-9]{3}(?![0-9]))")

    @Test fun `numbers are read the same way as before`() {
        val random = java.util.Random(7)
        val alphabet = "0123456789012345678,. '\u00a0a"
        repeat(20_000) {
            val text = String(CharArray(random.nextInt(24)) { alphabet[random.nextInt(alphabet.length)] })
            val expected = Regex("[0-9]+").findAll(oldMerge.replace(text, "")).map { m -> m.value }.toList()
            assertEquals(text, expected, PolishedIn.numbersIn(text))
        }
        assertEquals(listOf("100000", "5000", "2", "50"), PolishedIn.numbersIn("1,00,000 and 5 000 or 2.50"))
    }

    @Test(timeout = 60_000) fun `a long list of pairs is read quickly`() {
        val start = System.nanoTime()
        PolishedIn.numbersIn("12,".repeat(100_000))
        val took = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $took ms", took < 2_000)
    }

    @Test fun `the server screen keeps the reasons the app wrote`() {
        fun shown(message: String) = pairedProblem(c, IllegalArgumentException(message), R.string.l10n_srv_check_details)
        assertEquals(c.getString(R.string.step_err_language_code), shown("Enter a language code"))
        assertEquals(c.getString(R.string.step_err_choose_model), shown("Choose a model"))
        assertEquals(PrivateNetwork.HTTP_REFUSED, pairedProblem(c, java.io.IOException(PrivateNetwork.HTTP_REFUSED), R.string.l10n_srv_cannot_reach))
    }

    @Test fun `a failed or slow speech job says its own sentence`() {
        assertEquals(c.getString(R.string.l10n_st_sj_job_failed), jobProblem(c, JobNotDone(false, "Server says: private words")))
        assertEquals(c.getString(R.string.l10n_st_sj_job_slow), jobProblem(c, JobNotDone(true, "The server did not finish within 30 minutes")))
    }

    @Test fun `a take that cannot be stored records the app's words only`() {
        assertEquals("Microphone interrupted; the captured audio has been kept.", takeFailure(java.io.IOException("/data/private/path: broken"), 0, true))
        assertEquals(MeetingCapture.CANNOT_CONTINUE, takeFailure(IllegalStateException(MeetingCapture.CANNOT_CONTINUE), 0, true))
    }

    @Test fun `a player that cannot open audio reports a fixed sentence`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(File(c.cacheDir, "play-${UUID.randomUUID()}"), AesHistoryCipher { key })
        store.create("take", 16000); store.append("take", ByteArray(32_000) { 1 })
        val record = store.get("take")
        store.root.resolve("take").listFiles()!!.filter { it.name.startsWith("audio-") }.forEach { it.writeBytes(ByteArray(8) { 3 }) }
        val said = mutableListOf<String>()
        VoicePlayer(store, record).play { said += it }
        assertEquals(listOf(VoicePlayer.PLAY_FAILED_GENERIC), said)
    }
}
