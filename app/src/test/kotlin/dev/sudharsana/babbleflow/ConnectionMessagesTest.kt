package dev.sudharsana.babbleflow

import android.content.Context
import android.content.res.Configuration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * The messages of the connection test, the key check and the connection save (ADR 0018, rules 1, 2 and 7): code decides WHICH note applies, one renderer
 * turns it into the phone's language, and no HTTP code, answer body or exception message reaches the words.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionMessagesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val marker = "ZEBRAMARKER"

    @Before fun setUp() {
        FakeAndroidKeyStore.install()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
    }

    @After fun tearDown() { FakeAndroidKeyStore.remove() }

    private fun inLocale(tag: String): Context {
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return app.createConfigurationContext(config)
    }

    private fun conn(
        name: String = "My server", kind: ConnectionKind = ConnectionKind.OPENAI_COMPATIBLE, url: String = "https://speech.example.com/v1",
        allowNoKey: Boolean = false,
    ) = Connection("c1", name, kind, url, allowHttp = false, allowNoKey = allowNoKey)

    private fun problemOf(block: () -> Unit): ConnectionProblem = try { block(); fail("expected a ConnectionProblem"); error("unreachable") } catch (e: ConnectionProblem) { e }

    // One renderer, every note, every locale.

    @Test fun `every note has words in every locale and none is the English text`() {
        val english = inLocale("en")
        for (note in ConnectionNote.entries) {
            val en = english.connectionNote(note, "Acme")
            assertTrue("$note english", en.isNotBlank())
            assertFalse("$note english leaves a placeholder", en.contains("%1\$s") || en.contains("%s"))
            for (tag in listOf("es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")) {
                val text = inLocale(tag).connectionNote(note, "Acme")
                assertTrue("$note $tag", text.isNotBlank())
                assertNotEquals("$note is still English under $tag", en, text)
                assertFalse("$note $tag leaves a placeholder", text.contains("%1\$s") || text.contains("%s"))
            }
        }
    }

    @Test fun `each note picks its own resource, and a resource is shared only where the sentence is the same`() {
        val a = "Acme"
        val expected: Map<ConnectionNote, String> = mapOf(
            ConnectionNote.NAME_NEEDED to app.getString(R.string.cm_name_needed),
            ConnectionNote.NAME_TAKEN to app.getString(R.string.cm_name_taken, a),
            ConnectionNote.KEY_NEEDED to app.getString(R.string.cm_key_needed),
            ConnectionNote.KEY_NEEDED_FOR to app.getString(R.string.cm_key_needed_for, a),
            ConnectionNote.KEY_CHARACTERS to app.getString(R.string.cm_key_characters),
            ConnectionNote.KEY_CLEARED to app.getString(R.string.connection_key_cleared_note),
            ConnectionNote.ADDRESS_INVALID to app.getString(R.string.cm_address_invalid),
            ConnectionNote.ADDRESS_EXTRAS to app.getString(R.string.cm_address_extras),
            ConnectionNote.HTTPS_ONLY to app.getString(R.string.cm_https_only),
            ConnectionNote.HTTP_OFF to app.getString(R.string.cm_http_off),
            ConnectionNote.HTTP_NOT_PRIVATE to app.getString(R.string.cm_http_not_private),
            ConnectionNote.NOT_SAVED to app.getString(R.string.cm_not_saved),
            ConnectionNote.GONE to app.getString(R.string.cm_gone),
            ConnectionNote.MODEL_NEEDED to app.getString(R.string.cm_model_needed),
            ConnectionNote.NO_SPEECH to app.getString(R.string.cm_no_speech),
            ConnectionNote.KEY_CHECK_INCONCLUSIVE to app.getString(R.string.key_check_could_not),
            ConnectionNote.KEY_NOT_SENT_ADDRESS to app.getString(R.string.cm_key_not_sent_address),
            ConnectionNote.WORKS to app.getString(R.string.cm_works),
            ConnectionNote.WORKS_SILENT to app.getString(R.string.cm_works_silent),
            ConnectionNote.KEY_NOT_ACCEPTED to app.getString(R.string.cm_key_not_accepted, a),
            ConnectionNote.TOKEN_NOT_ACCEPTED to app.getString(R.string.cm_token_not_accepted),
            ConnectionNote.OUT_OF_CREDIT to app.getString(R.string.cm_out_of_credit, a),
            ConnectionNote.BUSY to app.getString(R.string.cm_busy),
            ConnectionNote.WRONG_ADDRESS to app.getString(R.string.cm_wrong_address),
            ConnectionNote.MODEL_NOT_ACCEPTED to app.getString(R.string.cm_model_not_accepted),
            ConnectionNote.CANNOT_REACH to app.getString(R.string.cm_cannot_reach),
            ConnectionNote.TOOK_TOO_LONG to app.getString(R.string.cm_took_too_long),
            ConnectionNote.SERVICE_PROBLEM to app.getString(R.string.cm_service_problem),
            ConnectionNote.NOT_ACCEPTED to app.getString(R.string.cm_not_accepted),
            ConnectionNote.UNUSUAL_ANSWER to app.getString(R.string.cm_unusual_answer),
            ConnectionNote.DID_NOT_GO_THROUGH to app.getString(R.string.cm_did_not_go_through),
            ConnectionNote.NOT_SENT_ADDRESS to app.getString(R.string.cm_not_sent_address),
            ConnectionNote.NOT_SENT_PHONE_ONLY to app.getString(R.string.cm_not_sent_phone_only),
            ConnectionNote.NOT_SENT_THIS_PHONE_ONLY to app.getString(R.string.cm_not_sent_this_phone_only),
            ConnectionNote.NETWORK_DENIED to app.getString(R.string.l10n_fin_c_net_denied),
            ConnectionNote.NO_MODEL_LIST to app.getString(R.string.step_no_model_list),
            ConnectionNote.MODEL_LIST_UNUSUAL to app.getString(R.string.cm_model_list_unusual),
            ConnectionNote.MODEL_LIST_EMPTY to app.getString(R.string.cm_model_list_empty),
            ConnectionNote.COULD_NOT_CONNECT to app.getString(R.string.prv_could_not_connect),
            ConnectionNote.CHECK_CONNECTION to app.getString(R.string.prv_check_connection),
        )
        assertEquals("a note with no row here has no checked resource", ConnectionNote.entries.toSet(), expected.keys)
        for ((note, text) in expected) assertEquals("$note", text, app.connectionNote(note, a))
        assertEquals("two notes that show one sentence are one note", expected.size, expected.values.toSet().size)
    }

    @Test fun `the connection's own name goes into the sentences that name the service, and a blank name says this service`() {
        val c = inLocale("en")
        assertTrue(c.connectionNote(ConnectionNote.KEY_NOT_ACCEPTED, "Together").contains("Together"))
        assertTrue(c.connectionNote(ConnectionNote.OUT_OF_CREDIT, "Together").contains("Together"))
        assertTrue(c.connectionNote(ConnectionNote.NAME_TAKEN, "Together").contains("Together"))
        assertTrue(c.connectionNote(ConnectionNote.KEY_NEEDED_FOR, "Together").contains("Together"))
        assertTrue(c.connectionNote(ConnectionNote.KEY_NOT_ACCEPTED, "  ").contains("this service"))
        assertEquals(c.connectionNote(ConnectionNote.KEY_NOT_ACCEPTED, "x".repeat(90)), c.connectionNote(ConnectionNote.KEY_NOT_ACCEPTED, "x".repeat(40)))
    }

    @Test fun `new sentences keep the words the simple screens hide out of them`() {
        // flow, step, provider, Model ID, endpoint and fallback stay behind Advanced. Only sentences written new in this task are checked: the older key check ones are reused as they were.
        val reused = setOf(ConnectionNote.KEY_CHECK_INCONCLUSIVE, ConnectionNote.KEY_CLEARED, ConnectionNote.NETWORK_DENIED,
            ConnectionNote.NO_MODEL_LIST, ConnectionNote.COULD_NOT_CONNECT, ConnectionNote.CHECK_CONNECTION)
        val hidden = Regex("""\b(flow|step|provider|model id|endpoint|fallback)s?\b""", RegexOption.IGNORE_CASE)
        for (note in ConnectionNote.entries - reused) {
            val text = inLocale("en").connectionNote(note, "Acme")
            assertNull("$note: $text", hidden.find(text))
        }
    }

    @Test fun `an address problem gives no advice that is wrong for an address that already starts with https`() {
        // ADDRESS_INVALID also stands for a right scheme with the wrong host or port, so it must not tell the person to type https://.
        for (tag in listOf("en", "es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN"))
            assertFalse(tag, inLocale(tag).connectionNote(ConnectionNote.ADDRESS_INVALID).contains("https"))
    }

    @Test fun `the sentences that quote a setting or the paired server use that name exactly, in every locale`() {
        for (tag in listOf("en", "es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")) {
            val c = inLocale(tag)
            val phoneAndServer = c.getString(R.string.flowscr_phone_only_title)
            val thisPhone = c.getString(R.string.vk_phone_only)
            val gpuServer = c.getString(R.string.settings_more_server_title)
            assertTrue("$tag not sent phone only", c.connectionNote(ConnectionNote.NOT_SENT_PHONE_ONLY).contains(phoneAndServer))
            assertTrue("$tag not sent address, phone and server", c.connectionNote(ConnectionNote.NOT_SENT_ADDRESS).contains(phoneAndServer))
            assertTrue("$tag not sent address, this phone", c.connectionNote(ConnectionNote.NOT_SENT_ADDRESS).contains(thisPhone))
            assertTrue("$tag not sent this phone only", c.connectionNote(ConnectionNote.NOT_SENT_THIS_PHONE_ONLY).contains(thisPhone))
            assertTrue("$tag pairing token names My GPU server", c.connectionNote(ConnectionNote.TOKEN_NOT_ACCEPTED).startsWith(gpuServer))
        }
    }

    // One test per validation rule: the typed problem, and the resource its note picks.

    @Test fun `a blank or long name is NAME_NEEDED`() {
        for (name in listOf("", "   ", "x".repeat(81))) {
            val p = problemOf { conn(name = name).validate("key") }
            assertEquals(ConnectionNote.NAME_NEEDED, p.note)
            assertEquals(app.getString(R.string.cm_name_needed), p.userProblem(app))
        }
    }

    @Test fun `an address that is not an address is ADDRESS_INVALID`() {
        for (url in listOf("not an address", "", "ftp://x.example.com/v1")) {
            val p = problemOf { conn(url = url).validate("key") }
            assertEquals(url, ConnectionNote.ADDRESS_INVALID, p.note)
            assertEquals(app.getString(R.string.cm_address_invalid), p.userProblem(app))
        }
    }

    @Test fun `credentials, a query or a fragment in the address are ADDRESS_EXTRAS`() {
        for (url in listOf("https://user:pw@speech.example.com/v1", "https://speech.example.com/v1?key=1", "https://speech.example.com/v1#top")) {
            val p = problemOf { conn(url = url).validate("key") }
            assertEquals(url, ConnectionNote.ADDRESS_EXTRAS, p.note)
            assertEquals(app.getString(R.string.cm_address_extras), p.userProblem(app))
        }
    }

    @Test fun `a fixed service with no key says which connection needs one`() {
        for (kind in listOf(ConnectionKind.ELEVENLABS, ConnectionKind.SARVAM, ConnectionKind.DEEPGRAM)) {
            val url = CONNECTION_PRESETS.first { it.kind == kind }.baseUrl
            val p = problemOf { conn(name = "Work $kind", kind = kind, url = url, allowNoKey = true).validate("") }
            assertEquals(kind.name, ConnectionNote.KEY_NEEDED_FOR, p.note)
            assertEquals("Work $kind", p.name)
            assertEquals(app.getString(R.string.cm_key_needed_for, "Work $kind"), p.userProblem(app))
        }
    }

    @Test fun `no key and no keyless switch is KEY_NEEDED, and the switch lets it pass`() {
        val p = problemOf { conn().validate("") }
        assertEquals(ConnectionNote.KEY_NEEDED, p.note)
        assertEquals(app.getString(R.string.cm_key_needed), p.userProblem(app))
        conn(allowNoKey = true).validate("")
    }

    @Test fun `a key with a space or a line break is KEY_CHARACTERS`() {
        for (key in listOf("bad key", "bad\nkey", "bad\tkey")) {
            val p = problemOf { conn().validate(key) }
            assertEquals(ConnectionNote.KEY_CHARACTERS, p.note)
            assertEquals(app.getString(R.string.cm_key_characters), p.userProblem(app))
        }
    }

    @Test fun `the profile built from a connection states its key rules by note, as the model form needs`() {
        // The model form validates the profile, not the connection. Its key rules must give the same notes, so no English words reach the screen.
        val keyless = conn().asProfile(Task.SPEECH, "m")
        assertEquals(ConnectionNote.KEY_NEEDED, problemOf { keyless.validate("") }.note)
        assertEquals(ConnectionNote.KEY_CHARACTERS, problemOf { keyless.validate("bad key") }.note)
        for (kind in listOf(ConnectionKind.ELEVENLABS, ConnectionKind.SARVAM, ConnectionKind.DEEPGRAM)) {
            val fixed = conn(name = "Work $kind", kind = kind, url = CONNECTION_PRESETS.first { it.kind == kind }.baseUrl, allowNoKey = true)
            val model = when (kind) { ConnectionKind.SARVAM -> SarvamSpeechEngine.DEFAULT_MODEL; ConnectionKind.DEEPGRAM -> DeepgramSpeechEngine.DEFAULT_MODEL; else -> "scribe_v1" }
            val p = problemOf { fixed.asProfile(Task.SPEECH, model).validate("") }
            assertEquals(kind.name, ConnectionNote.KEY_NEEDED_FOR, p.note)
            assertEquals(kind.name, "Work $kind", p.name)
        }
        // The English message is kept for the paired server screen, which compares it.
        assertEquals(NO_KEY_MESSAGE, problemOf { keyless.validate("") }.message)
    }

    @Test fun `a name another connection already uses is NAME_TAKEN, with the name`() {
        Connections.save(app, conn(name = "Home GPU", allowNoKey = true), "")
        val other = conn(name = " home gpu ", allowNoKey = true).copy(id = "c2")
        val p = problemOf { Connections.requireName(app, other) }
        assertEquals(ConnectionNote.NAME_TAKEN, p.note)
        assertEquals("home gpu", p.name)
        assertEquals(app.getString(R.string.cm_name_taken, "home gpu"), p.userProblem(app))
        assertEquals("save stops on the same problem", ConnectionNote.NAME_TAKEN, problemOf { Connections.save(app, other, "") }.note)
    }

    @Test fun `renaming to nothing or a connection that is gone is typed`() {
        Connections.save(app, conn(name = "Home GPU", allowNoKey = true), "")
        assertEquals(ConnectionNote.NAME_NEEDED, problemOf { Connections.rename(app, "c1", "  ") }.note)
        assertEquals(ConnectionNote.NAME_NEEDED, problemOf { Connections.rename(app, "c1", "x".repeat(81)) }.note)
        val gone = problemOf { Connections.rename(app, "missing", "New name") }
        assertEquals(ConnectionNote.GONE, gone.note)
        assertEquals(app.getString(R.string.cm_gone), gone.userProblem(app))
    }

    @Test fun `the polishing config states its address rules as typed problems too`() {
        fun cfg(url: String) = CleanupProviderConfig(CleanupProviderConfig.Provider.OPENAI_COMPATIBLE, url, "m")
        assertEquals(ConnectionNote.ADDRESS_INVALID, problemOf { cfg("not an address").endpoint() }.note)
        assertEquals(ConnectionNote.ADDRESS_EXTRAS, problemOf { cfg("https://user:pw@x.example.com/v1").endpoint() }.note)
        assertEquals(ConnectionNote.ADDRESS_EXTRAS, problemOf { cfg("https://x.example.com/v1?q=1").endpoint() }.note)
        assertEquals(ConnectionNote.KEY_NEEDED, problemOf { textModelRequest("s", "u", "", cfg("https://x.example.com/v1")) }.note)
    }

    // The words are the same in the messages that older code and tests read.

    @Test fun `the typed problems keep their English message for tests and for the GPU server screen`() {
        assertEquals("Enter a connection name", problemOf { conn(name = "").validate("k") }.message)
        assertEquals(NO_KEY_MESSAGE, problemOf { conn().validate("") }.message)
        assertEquals("Invalid API key characters", problemOf { conn().validate("a b") }.message)
        assertThrows(IllegalArgumentException::class.java) { conn().copy(baseUrl = "nonsense").validate("k") }
    }

    // What an exception or an answer can carry never reaches the words.

    @Test fun `no exception message reaches the status line`() {
        val errors = listOf<Throwable>(
            RuntimeException("$marker boom"), IllegalStateException(marker), IllegalArgumentException("Expected URL scheme 'http' or 'https' but no scheme was found for $marker"),
            java.io.IOException("$marker connection reset"), java.security.GeneralSecurityException(marker),
        )
        for (e in errors) {
            for (fallback in listOf(R.string.prv_could_not_connect, R.string.prv_check_connection)) {
                val text = e.connectionProblem(app, "Acme", fallback)
                assertFalse("$e -> $text", text.contains(marker))
            }
        }
        assertEquals(app.getString(R.string.prv_could_not_connect), RuntimeException(marker).connectionProblem(app, "Acme"))
        assertEquals(app.getString(R.string.prv_check_connection), RuntimeException(marker).connectionProblem(app, "Acme", R.string.prv_check_connection))
        assertEquals(app.getString(R.string.cm_cannot_reach), java.io.IOException(marker).connectionProblem(app, "Acme"))
    }

    @Test fun `a model list answer is worded by its closed kind, with no code and none of its words`() {
        fun say(code: Int) = ModelListHttpException(code, "$marker Connection returned HTTP $code; check the key and address").connectionProblem(app, "Acme")
        assertEquals(app.getString(R.string.cm_key_not_accepted, "Acme"), say(401))
        assertEquals(app.getString(R.string.cm_key_not_accepted, "Acme"), say(403))
        assertEquals(app.getString(R.string.step_no_model_list), say(404))
        assertEquals(app.getString(R.string.step_no_model_list), say(405))
        assertEquals(app.getString(R.string.step_no_model_list), say(501))
        assertEquals(app.getString(R.string.cm_busy), say(429))
        assertEquals(app.getString(R.string.cm_out_of_credit, "Acme"), say(402))
        assertEquals(app.getString(R.string.cm_service_problem), say(500))
        assertEquals(app.getString(R.string.cm_service_problem), say(503))
        assertEquals(app.getString(R.string.prv_could_not_connect), say(400))
        for (code in listOf(400, 401, 402, 403, 404, 405, 429, 500, 501, 503)) {
            val text = say(code)
            assertFalse("$code: $text", text.contains(marker) || text.contains("$code") || text.contains("HTTP "))
        }
    }

    @Test fun `a ConnectionProblem is worded by its note even when its message holds other words`() {
        val p = ConnectionProblem(ConnectionNote.KEY_CHARACTERS, "$marker raw words")
        assertEquals(app.getString(R.string.cm_key_characters), p.connectionProblem(app, "Acme"))
        assertEquals(app.getString(R.string.cm_key_characters), p.userProblem(app))
        assertFalse(p.userProblem(app).contains(marker))
    }
}
