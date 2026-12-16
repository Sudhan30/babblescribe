package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserTextTest {
    private val c get() = RuntimeEnvironment.getApplication()

    @Test fun `in English every known message reads as it always did and an unknown one passes through`() {
        listOf(
            TidyRun.PLAN_FAILED, RewriteRun.NEEDS_ROUTE, TranscriptRewrite.SERVER_CANNOT,
            PhoneOnly.REWRITE_PAUSED, PolishSample.ON_PHONE, VersionKeepException.MESSAGE, PhoneOnly.RELATIONSHIP, "Accepted",
            "Goes to your server (a.example).", "Sends this note to Groq (api.groq.com). Their terms apply. May be charged.",
            "Where this goes changed. Goes to your server (a.example). Tap again to continue.", "Accepted · this phone ran Polished instead",
            "Stopped early · Accepted", "A provider said no",
        ).forEach { assertEquals(it, userText(c, it)) }
    }

    /** The stored English keys (code constants) stay, and each still displays, now in the polish words. */
    @Test fun `saved tidy messages still display, in the polish words`() {
        assertEquals("This note is too long to polish at once", userText(c, TidyRun.TOO_BIG))
        assertEquals("Nothing to polish", userText(c, TidyRun.NOTHING_TO_TIDY))
        assertEquals("Already polished · nothing to change", userText(c, TidyRun.UNCHANGED))
        assertEquals("2 of 5 parts polished · the rest kept as it was", userText(c, "2 of 5 parts tidied · the rest kept as it was"))
        assertEquals("Accepted · your GPU server ran X instead", userText(c, "Accepted · your paired server ran X instead"))
    }

    @Test @Config(qualifiers = "es") fun `in Spanish the known messages change and the host and counts survive`() {
        assertNotEquals(TidyRun.NOTHING_TO_TIDY, userText(c, TidyRun.NOTHING_TO_TIDY))
        assertNotEquals(VersionKeepException.MESSAGE, userText(c, VersionKeepException.MESSAGE))
        assertNotEquals(PhoneOnly.RELATIONSHIP, userText(c, PhoneOnly.RELATIONSHIP))
        assert(userText(c, "Goes to your server (a.example).").contains("a.example"))
        assert(userText(c, "Where this goes changed. Goes to your server (a.example). Tap again to continue.").contains("a.example"))
        assert(userText(c, "2 of 5 parts tidied · the rest kept as it was").let { it.contains("2") && it.contains("5") && !it.contains("parts") })
        assertEquals("A provider said no", userText(c, "A provider said no"))
    }

    /** Every reason a TitleButtonRoute.Unavailable carries: the three it owns, the paused one it borrows, and the private session one it borrows from UserText. */
    private val titleReasons = listOf(TitleButtonRoute.NOTHING_CHOSEN, TitleButtonRoute.CLOUD_OFF, TitleButtonRoute.PHONE_ONLY, PhoneOnly.TITLE_PAUSED, UserText.CLOUD_OFF_PRIVATE)

    @Test fun `in English every Suggest title reason reads as it always did`() {
        titleReasons.filter { it != UserText.CLOUD_OFF_PRIVATE }.forEach { assertEquals(it, userText(c, it)) }
        assertEquals("Cloud writing is off while a Private session is on. Finish or discard the recording, or turn the switch off on the Recorder, or choose a writing connection on your own network.", userText(c, UserText.CLOUD_OFF_PRIVATE))
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese every Suggest title reason is in the phone's language`() {
        titleReasons.forEach { reason -> assertTrue("still English: $reason", userText(c, reason).any { it.code > 0x2FF }) }
    }

    @Test fun `in English the studio, step and polishing messages read as they always did`() {
        listOf(
            StudioController.PRIVATE_RECOVER_MESSAGE, StudioController.RERUN_KEEP_MESSAGE, StudioController.RERUN_SAVED_MESSAGE,
            StudioController.RERUN_SAME_MESSAGE, StudioController.RERUN_SWITCHED_MESSAGE, UserText.POLISH_CHOICE_NEEDED, MODEL_LIST_HINT,
            "Could not load models", "Choose a model", "Enter a language code", AndroidDictationCleaner.LONG_CUSTOM_NOTICE,
            "3 of 5 polished · 2 kept as spoken",
            "3 of 5 polished · 2 kept as spoken · your style ran on each part separately",
            StudioController.NOTHING_TO_TRANSCRIBE, StudioController.NOTHING_TO_TRANSCRIBE + " " + c.getString(R.string.studio_nothing_kept),
        ).forEach { assertEquals(it, userText(c, it)) }
    }

    @Test @Config(qualifiers = "es") fun `in Spanish those messages change and the counts survive`() {
        listOf(
            StudioController.RERUN_SAVED_MESSAGE, UserText.POLISH_CHOICE_NEEDED, MODEL_LIST_HINT, "Choose a model", StudioController.PRIVATE_RECOVER_MESSAGE,
            AndroidDictationCleaner.LONG_CUSTOM_NOTICE, PolishNotices.SETUP_NEEDED,
        ).forEach { assertNotEquals(it, userText(c, it)) }
        val partial = userText(c, "3 of 5 polished · 2 kept as spoken")
        assertTrue(partial, partial.contains("3") && partial.contains("5") && partial.contains("2") && !partial.contains("polished"))
        val none = userText(c, StudioController.NOTHING_TO_TRANSCRIBE + " tail")
        assertTrue(none, none.endsWith(" tail") && !none.startsWith("Nothing"))
    }

    @Test fun `in English the cleanup notices read as they always did`() {
        listOf(CleanupRouting.CLOUD_OFF_NOTICE, CleanupRouting.PHONE_ONLY_NOTICE).forEach { assertEquals(it, userText(c, it)) }
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese the cleanup notices, the tidy and rewrite blocks and the refusals are localised`() {
        listOf(CleanupRouting.CLOUD_OFF_NOTICE, CleanupRouting.PHONE_ONLY_NOTICE, RewriteRun.NEEDS_ROUTE, RewriteRun.NEEDS_SERVER, RewriteRun.SERVER_CANNOT_POLISH)
            .forEach { assertNotEquals(it, userText(c, it)) }
        val ready = null
        assertNotEquals(RewriteRun.NEEDS_ROUTE, rewriteBlock(c, "Saved", "Saved", RewritePlan.Refused(RewriteRun.NEEDS_ROUTE)))
        assertNotEquals(TidyRun.NOTHING_TO_TIDY, rewriteBlock(c, " ", " ", ready))
        assertNotEquals(TidyRun.NOTHING_TO_TIDY, tidyBlock(c, " ", " ", ready))
        assertNotEquals(TidyRun.TOO_BIG, tidyBlock(c, "x".repeat(TidyRun.MAX_CHARS + 5), "x".repeat(TidyRun.MAX_CHARS + 5), ready))
        assertNotEquals(PolishSample.CLOUD_OFF_GATE, tidyBlock(c, "Saved", "Saved", SamplePlan.Refused(PolishSample.CLOUD_OFF_GATE)))
    }

    @Test fun `in English the phone model load notes read as they always did`() {
        listOf(PhoneEngine.NOT_ENOUGH_MEMORY, PhoneEngine.COULD_NOT_LOAD).forEach { assertEquals(it, userText(c, it)) }
        assertEquals(c.getString(R.string.speech_model_out_of_memory), PhoneEngine.NOT_ENOUGH_MEMORY)
        assertEquals(c.getString(R.string.speech_model_files_unusable), PhoneEngine.COULD_NOT_LOAD)
    }

    @Test @Config(qualifiers = "es") fun `in Spanish the phone model load notes of a meeting pass are localised`() {
        listOf(PhoneEngine.NOT_ENOUGH_MEMORY, PhoneEngine.COULD_NOT_LOAD).forEach { assertNotEquals(it, userText(c, it)) }
    }

    @Test @Config(qualifiers = "es") fun `in Spanish the note a meeting keeps for a speech library that did not start is localised`() {
        assertNotEquals(RecordingMessages.TRANSCRIPTION_FAILED_KEPT, userText(c, RecordingMessages.TRANSCRIPTION_FAILED_KEPT))
    }
}
