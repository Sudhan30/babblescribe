package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Neon E-005: the helpers and fixed messages that used to hold English in Kotlin now read from string resources. In English every message reads as
 * it always did; in Japanese (a script that cannot be mistaken for the English source) none of them does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalisedLeftoversTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val connection = Connection("or", "OpenRouter", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1")

    private fun notEnglish(label: String, text: String) = assertTrue("$label is still English: $text", text.any { it.code > 0x2FF })

    private val messages = listOf(
        PolishSample.CLOUD_OFF_GATE, PolishSample.CLOUD_OFF_PRIVATE, PolishSample.EMPTY_SAMPLE, PolishSample.TOO_BIG, PolishSample.TOO_SLOW, PolishFlows.HELD,
        RouteRefused.CLOUD_OFF, RouteRefused.PHONE_ONLY, RouteRefused.NEEDS_CONSENT,
        MEETING_WAIT_DICTATING, MEETING_WAIT_FINISHING, MeetingCapture.CANNOT_CONTINUE,
        MeetingGate.NOT_VISIBLE, MeetingGate.NO_MICROPHONE, MeetingGate.PRIVATE_SESSION, MeetingGate.HISTORY_OFF, MeetingGate.BUSY, MeetingGate.DICTATION,
        MeetingGate.NO_STORE, MeetingLimits.LIMIT_MESSAGE, MeetingLimits.PAUSE_LIMIT_MESSAGE,
        VoicePlayer.TOO_LONG, VoicePlayer.PLAY_FAILED, VoicePlayer.PLAY_FAILED_GENERIC,
        "Sends this sample to Groq (api.groq.com). Their terms apply. May be charged.", "Sends this sample to NAS (box.ts.net). It stays on your own network.",
    )

    @Test fun `in English the fixed messages read as they always did`() {
        messages.filter { it != PolishSample.CLOUD_OFF_PRIVATE && it != PolishFlows.HELD }.forEach { assertEquals(it, userText(c, it)) }
        assertTrue(!userText(c, PolishSample.CLOUD_OFF_PRIVATE).contains("private take")) // the stored key stays, its words follow the glossary
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the fixed messages change and the name in a sentence survives`() {
        messages.forEach { notEnglish(it, userText(c, it)) }
        assertTrue(userText(c, "Sends this sample to Groq (api.groq.com). Their terms apply. May be charged.").contains("Groq (api.groq.com)"))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the Polishing style helpers read in the phone's language`() {
        listOf(
            PolishStyleCopy.pairedNoPolished(c), PolishStyleCopy.pairedNoCustom(c), PolishStyleCopy.customAttention(c), PolishStyleCopy.sendsNote(c),
            PolishStyleCopy.emptyPrompt(c), PolishStyleCopy.presetNote(c), PolishStyleCopy.fillersOnPhone(c),
            PolishStyleCopy.needsConnection(c, PolishStyles.POLISHED), PolishStyleCopy.counter(c, "abc"), PolishStyleCopy.hiddenNotice(c, 2),
            PolishStyleCopy.problem(c, "a‮b").orEmpty(), PolishStyleCopy.problem(c, "x".repeat(CustomPrompt.MAX_CODE_POINTS + 1)).orEmpty(),
            PolishStyleCopy.problem(c, CustomPrompt.START_MARKER).orEmpty(),
        ).forEach { notEnglish("a Polishing style line", it) }
        PolishStyles.IDS.forEach { notEnglish("the $it description", PolishStyleCopy.description(c, it)) }
        assertTrue(PolishStyleCopy.counter(c, "abc").contains("3") && PolishStyleCopy.counter(c, "abc").contains("4,000"))
    }

    @Test @Config(qualifiers = "ru") fun `in Russian the hidden character count takes the right plural`() {
        assertNotEquals(PolishStyleCopy.hiddenNotice(c, 1), PolishStyleCopy.hiddenNotice(c, 2))
        assertNotEquals(PolishStyleCopy.hiddenNotice(c, 2), PolishStyleCopy.hiddenNotice(c, 5))
    }

    @Test fun `in English the Transcribe again helpers read as they always did`() {
        assertEquals("45 s", TranscribeAgainPlan.audioLabel(c, 45_000))
        assertEquals("5 min", TranscribeAgainPlan.audioLabel(c, 300_000))
        assertEquals("4 min 30 s", TranscribeAgainPlan.audioLabel(c, 270_000))
        assertEquals("Send to OpenRouter and Groq", TranscribeAgainPlan.confirmLabel(c, listOf(connection, connection.copy(name = "Groq"))))
        assertEquals("Your audio goes to OpenRouter (openrouter.ai) for this run only. Their terms apply. It is not added to your flow.", TranscribeAgainPlan.consentCopy(c, connection, audio = true, words = false))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the Transcribe again helpers read in the phone's language`() {
        listOf(
            TranscribeAgainPlan.historyOff(c), TranscribeAgainPlan.polishNow(c), TranscribeAgainPlan.polishOff(c), TranscribeAgainPlan.staysOnPhone(c),
            TranscribeAgainPlan.goesToServer(c), TranscribeAgainPlan.audioLabel(c, 270_000), TranscribeAgainPlan.fillersNote(c),
            TranscribeAgainPlan.confirmLabel(c, listOf(connection)), TranscribeAgainPlan.consentCopy(c, connection, audio = true, words = true),
            TranscribeAgainPlan.consentCopy(c, connection, audio = false, words = true), TranscribeAgainPlan.consentCopy(c, connection, audio = true, words = false),
        ).forEach { notEnglish("a Transcribe again line", it) }
        assertTrue(TranscribeAgainPlan.consentCopy(c, connection, audio = true, words = true).let { it.contains("OpenRouter") && it.contains("openrouter.ai") })
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the connection list, snippet restore and recording lines read in the phone's language`() {
        notEnglish("serves", ConnectionKind.GEMINI.servesLabel(c))
        notEnglish("summary", connectionSummary(c, connection, listOf("audio", "writing", "polishing", "speaker labels", "paired server")))
        notEnglish("needs https", needsHttpsSuffix(c))
        val merged = SnippetBackup.Merged(SnippetSet(), added = 2, kept = 1, refused = 1)
        notEnglish("describe", SnippetBackup.describe(c, merged))
        listOf(SnippetBackup.Outcome.Dropped, SnippetBackup.Outcome.Unreadable).forEach {
            notEnglish("file line", SnippetBackup.fileLine(c, it)); notEnglish("google line", SnippetBackup.googleLine(c, it))
        }
        val base = VoiceRecording("a", 0, 16000, chunks = 3, frames = 16000L * 84, status = "complete")
        listOf(base, base.copy(syncedChunks = 1), base.copy(syncedChunks = 3), base.copy(status = "recording"), base.copy(status = "interrupted"))
            .forEach { notEnglish("recording state", recordingStateLabel(c, it)) }
    }

    @Test fun `in English the connection list and snippet lines read as they always did`() {
        assertEquals("Speech and text · openrouter.ai · In use for audio, polishing", connectionSummary(c, connection.copy(kind = ConnectionKind.GEMINI), listOf("audio", "polishing")))
        assertEquals("2 snippets added · 1 kept as on this phone · 1 not restored", SnippetBackup.describe(c, SnippetBackup.Merged(SnippetSet(), added = 2, kept = 1, refused = 1)))
        assertEquals("1 snippet added", SnippetBackup.describe(c, SnippetBackup.Merged(SnippetSet(), added = 1, kept = 0, refused = 0)))
    }
}
