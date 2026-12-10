package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier

/**
 * ADR-018: the "On this phone only" messages and the model download messages are frozen English keys that code compares, and [UserText] and
 * [DownloadMessages] are the one place that turns them into the phone's language. These tests read the constants by reflection, so a message
 * added without a mapping fails here instead of reaching a person in English.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneOnlyMessagesTest {
    private val c get() = RuntimeEnvironment.getApplication()

    /** Constants of [PhoneOnly] that are not sentences a person reads from [userText]: a preference key, and English anchors whose screens read resources. */
    private val notMessages = setOf("KEY", "LABEL", "NOTHING_LEAVES", "STAYS", "BACKUP_STILL_RUNS", "NO_MODEL_BUTTON")

    private fun stringConstants(type: Class<*>) = type.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) && it.type == String::class.java }
        .onEach { it.isAccessible = true }
        .associate { it.name to it.get(null) as String }

    private fun phoneOnlyMessages() = stringConstants(PhoneOnly::class.java).filterKeys { it !in notMessages }

    private fun notEnglish(label: String, text: String) = assertTrue("$label is still English: $text", text.any { it.code > 0x2FF })

    @Test fun `the list of constants that are not messages names constants that exist`() {
        assertEquals(emptySet<String>(), notMessages - stringConstants(PhoneOnly::class.java).keys)
    }

    @Test fun `the PhoneOnly message constants are the ones the app writes`() {
        // A guard on the guard: the reflection must find the nine sentences, or the test below proves nothing.
        assertEquals(
            setOf("RELATIONSHIP", "NO_MODEL", "POLISH_PAUSED_NOTICE", "REWRITE_PAUSED", "TITLE_PAUSED", "COMMAND_PAUSED", "ROUTE_PAUSED", "SYNC_PAUSED", "REFUSED"),
            phoneOnlyMessages().keys,
        )
    }

    @Test fun `in English every PhoneOnly message reads as it always did`() {
        phoneOnlyMessages().forEach { (name, text) -> assertEquals(name, text, userText(c, text)) }
    }

    @Test @Config(qualifiers = "tr") fun `in Turkish every PhoneOnly message maps to a resource`() {
        phoneOnlyMessages().forEach { (name, text) -> assertNotEquals("PhoneOnly.$name has no mapping in UserText", text, userText(c, text)) }
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese every PhoneOnly message is in the phone's language`() {
        phoneOnlyMessages().forEach { (name, text) -> notEnglish("PhoneOnly.$name", userText(c, text)) }
    }

    @Test @Config(qualifiers = "ja") fun `the refusal an exception carries reads in the phone's language`() {
        notEnglish("PhoneOnlyRefused", userText(c, PhoneOnlyRefused().message.orEmpty()))
    }

    /**
     * The model list lookup of a step (StepSheet) and of the connection editor goes through [ModelDiscovery], whose client refuses with [PhoneOnlyRefused]
     * while On this phone only is on. The screens show that failure through [connectionProblem], so the English refusal sentence never reaches them.
     */
    @Test @Config(qualifiers = "ja") fun `a refused model list lookup is shown from its kind and never as the English refusal`() {
        val shown = PhoneOnlyRefused().connectionProblem(c, "Acme")
        assertNotEquals(PhoneOnly.REFUSED, shown)
        notEnglish("refused model list lookup", shown)
    }

    @Test @Config(qualifiers = "tr") fun `the HTTPS only line maps to a resource`() {
        assertNotEquals(Distribution.HTTPS_ONLY, userText(c, Distribution.HTTPS_ONLY))
        assertEquals(c.getString(R.string.cm_https_only), userText(c, Distribution.HTTPS_ONLY))
    }

    /** One rule, one sentence: the screens and the connection note both read cm_https_only, so the frozen English constant is not the text a person sees. */
    @Test @Config(qualifiers = "tr") fun `the HTTPS only resource is the phone's language and not the English constant`() {
        assertNotEquals(Distribution.HTTPS_ONLY, c.getString(R.string.cm_https_only))
    }

    // Downloads

    private val statusLine = "${DownloadMessages.HTTP_PREFIX}503"

    @Test fun `every fixed download message is in the table and the table holds nothing else`() {
        val written = stringConstants(DownloadMessages::class.java).filterKeys { it != "HTTP_PREFIX" }.values.toSet()
        assertEquals("a message constant is missing from DownloadMessages.known, or the table has a stray key", written, DownloadMessages.known)
    }

    @Test @Config(qualifiers = "tr") fun `in Turkish every download error message the downloaders write maps to a resource`() {
        (DownloadMessages.known + statusLine + HttpFailure(404).message.orEmpty()).forEach { message ->
            val shown = DownloadMessages.text(c, DownloadState.Error(message))
            assertNotEquals("no resource for: $message", message, shown)
        }
    }

    @Test @Config(qualifiers = "ja") fun `in Japanese every download error message is in the phone's language`() {
        (DownloadMessages.known + statusLine).forEach { message -> notEnglish(message, DownloadMessages.text(c, DownloadState.Error(message))) }
    }

    @Test fun `a message the table does not know is never shown as written`() {
        val raw = "Unable to resolve host secret.example"
        assertEquals(c.getString(R.string.phone_model_failed_network), DownloadMessages.text(c, DownloadState.Error(raw, DownloadFailure.NETWORK)))
        assertEquals(c.getString(R.string.phone_model_notice_storage), DownloadMessages.text(c, DownloadState.Error(raw, DownloadFailure.STORAGE)))
        assertEquals(c.getString(R.string.l10n_su_g_fail_checksum), DownloadMessages.text(c, DownloadState.Error(raw, DownloadFailure.CHECKSUM)))
        assertEquals(c.getString(R.string.download_failed), DownloadMessages.text(c, DownloadState.Error(raw, DownloadFailure.OTHER)))
        assertEquals(c.getString(R.string.download_cancelled), DownloadMessages.text(c, DownloadState.Error(raw, DownloadFailure.CANCELLED)))
        assertEquals(c.getString(R.string.download_failed), DownloadMessages.text(c, DownloadState.Error("HTTP 404")))
    }

    /** One sentence for one meaning: a fixed download message that says what an older string already says reads through that string. */
    @Test fun `a download message that repeats an older sentence reads through the older string`() {
        fun shown(message: String) = DownloadMessages.text(c, DownloadState.Error(message))
        assertEquals(c.getString(R.string.phone_model_notice_storage), shown(DownloadMessages.NO_SPACE))
        assertEquals(c.getString(R.string.phone_model_notice_storage), shown(DownloadMessages.POLISH_STORAGE))
        assertEquals(c.getString(R.string.phone_model_failed_network), shown(DownloadMessages.POLISH_NETWORK))
        assertEquals(c.getString(R.string.l10n_su_g_fail_checksum), shown(DownloadMessages.CHECKSUM))
        assertEquals(c.getString(R.string.l10n_su_g_fail_checksum), shown(DownloadMessages.POLISH_CHECKSUM))
        assertEquals(c.getString(R.string.meeting_find_pack_failed), shown(DownloadMessages.INCOMPLETE))
        assertEquals(c.getString(R.string.meeting_find_pack_failed), shown(DownloadMessages.FILES_INCOMPLETE))
        assertEquals(c.getString(R.string.download_failed), shown(DownloadMessages.POLISH_OTHER))
    }

    @Test fun `an HTTP status line is shown from its failure kind, as ADR-018 rule 1 says`() {
        val shown = DownloadMessages.text(c, DownloadState.Error(HttpFailure(404).message.orEmpty(), DownloadFailure.NETWORK))
        assertEquals(c.getString(R.string.phone_model_failed_network), shown)
        assertFalse(shown.contains("404"))
        assertEquals(c.getString(R.string.download_failed), DownloadMessages.text(c, DownloadState.Error("${DownloadMessages.HTTP_PREFIX}404 secret.example")))
    }
}
