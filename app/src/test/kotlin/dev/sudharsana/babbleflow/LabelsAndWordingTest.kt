package dev.sudharsana.babbleflow

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Neon walkthrough wording and label fixes: W-010 (a private connection is not "Cloud"), W-011 (a phone step never points at a key),
 * W-012 (text only providers are tagged), W-015 (local presets start with their two switches on), W-016 (one name per state),
 * W-025 (GPU server errors name the pairing token) and W-026 (recording limits).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LabelsAndWordingTest {
    private val c: Context get() = RuntimeEnvironment.getApplication()
    private val locales = listOf("es", "fr", "it", "ja", "pt-rBR", "ru", "tr", "zh-rCN")

    private fun conn(kind: ConnectionKind, url: String, id: String = "x") = Connection(id = id, name = "n", kind = kind, baseUrl = url)

    // W-010

    @Test fun `a connection on your own network is not called cloud`() {
        assertEquals(PreviewRoute.OWN_NETWORK, PreviewRoute.of(false, conn(ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:8000/v1")))
        assertEquals(PreviewRoute.OWN_NETWORK, PreviewRoute.of(false, conn(ConnectionKind.OPENAI_COMPATIBLE, "http://192.168.1.20:8000/v1")))
        assertEquals(PreviewRoute.GPU_SERVER, PreviewRoute.of(false, conn(ConnectionKind.PAIRED, "https://gpu.example", PAIRED_SERVER_ID)))
        assertEquals(PreviewRoute.CLOUD, PreviewRoute.of(false, conn(ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1")))
        assertEquals("a fixed provider stays cloud whatever its address says", PreviewRoute.CLOUD, PreviewRoute.of(false, conn(ConnectionKind.DEEPGRAM, "http://localhost:9/v1")))
        assertEquals(PreviewRoute.CLOUD, PreviewRoute.of(false, null))
        assertEquals(PreviewRoute.PHONE, PreviewRoute.of(true, null))
    }

    @Test fun `the route badge names the own server and only calls the rest of the internet cloud`() {
        assertEquals("Cloud", c.getString(routeBadgeText(PreviewRoute.CLOUD)))
        assertEquals("Your server", c.getString(routeBadgeText(PreviewRoute.OWN_NETWORK)))
        assertEquals("My GPU server", c.getString(routeBadgeText(PreviewRoute.GPU_SERVER)))
        assertEquals("On phone", c.getString(routeBadgeText(PreviewRoute.PHONE)))
    }

    @Test fun `the add to flow sheet drops Their terms apply for a private connection`() {
        val own = conn(ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:8000/v1")
        val cloud = conn(ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1")
        assertEquals(R.string.flowscr_join_body_private, joinBodyRes(own, first = false))
        assertEquals(R.string.flowscr_join_body, joinBodyRes(cloud, first = false))
        assertFalse(c.getString(joinBodyRes(own, first = false), "n", "localhost:8000").contains("terms", ignoreCase = true))
        assertTrue(c.getString(joinBodyRes(cloud, first = false), "n", "api.groq.com").contains("Their terms apply"))
    }

    @Test fun `a step that lands first reads When you dictate and a later one keeps the steps above wording`() {
        val own = conn(ConnectionKind.OPENAI_COMPATIBLE, "http://localhost:8000/v1")
        val cloud = conn(ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1")
        val gemini = conn(ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL)
        assertEquals(R.string.flowscr_join_body_first_private, joinBodyRes(own, first = true))
        assertEquals(R.string.flowscr_join_body_first, joinBodyRes(cloud, first = true))
        assertEquals(R.string.flowscr_join_body_first_gemini, joinBodyRes(gemini, first = true))
        assertEquals(R.string.flowscr_join_body_gemini, joinBodyRes(gemini, first = false))
        assertEquals("When you dictate, your audio goes to n (h), your own server.", c.getString(joinBodyRes(own, first = true), "n", "h"))
        assertEquals("When you dictate, your audio goes to n (h). Their terms apply.", c.getString(joinBodyRes(cloud, first = true), "n", "h"))
        assertEquals("When you dictate, your audio goes to n (h) with your own Google key. Their terms apply.", c.getString(joinBodyRes(gemini, first = true), "n", "h"))
        assertFalse(listOf(own, cloud, gemini).any { c.getString(joinBodyRes(it, first = true), "n", "h").contains("steps above") })
    }

    // W-011

    @Test fun `a phone step with no model points at Models and never at a key`() {
        val phone = SpeechStepRow(1, 1, "This phone", "", SpeechStepRow.SKIPPED, SpeechStepRow.SETUP_PHONE, null, 0, 0, false)
        val line = speechStepLine(c, phone)
        assertFalse(line, line.contains("key", ignoreCase = true))
        assertTrue(line, line.contains("Models on this phone"))
        val connection = SpeechStepRow(1, 1, "My server", "", SpeechStepRow.SKIPPED, "setup", null, 0, 0, false)
        assertTrue(speechStepLine(c, connection).contains("key"))
    }

    @Test fun `resolving a flow whose only step is a phone with no model records the phone reason`() {
        val run = FlowRun()
        val flow = SpeechFlow(steps = listOf(FlowStep(PHONE_TARGET, addedAt = 0)))
        runCatching { SpeechFlows.resolve(c, flow, run) }
        assertEquals(listOf(SpeechStepRow.SETUP_PHONE), run.trace().map { it.failure })
    }

    // W-012

    @Test fun `while First Run waits for a cloud key the speech providers come first and text only ones are tagged`() {
        val presets = offeredPresets
        val ordered = presetPickerOrder(presets, speechFirst = true)
        assertEquals(presets.toSet(), ordered.toSet())
        val firstTextOnly = ordered.indexOfFirst { it.textOnly }
        assertTrue(firstTextOnly > 0)
        assertTrue("every preset after the first text only one is text only", ordered.drop(firstTextOnly).all { it.textOnly })
        assertEquals(presets, presetPickerOrder(presets, speechFirst = false))
        val anthropic = CONNECTION_PRESETS.first { it.title == "Anthropic / Claude" }
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        assertEquals("Anthropic / Claude · Text only", presetPickerLabel(c, anthropic))
        assertEquals("Groq", presetPickerLabel(c, groq))
        assertTrue(CONNECTION_PRESETS.first { it.title == "Ollama / Local Llama" }.textOnly)
    }

    @Test fun `a text only connection saved while First Run waits is reported`() {
        val prefs = c.appPrefs()
        prefs.edit().clear().commit()
        val text = conn(ConnectionKind.ANTHROPIC, "https://api.anthropic.com/v1")
        assertFalse(savedTextOnlyWhileWaiting(prefs, text))
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        assertTrue(savedTextOnlyWhileWaiting(prefs, text))
        assertFalse(savedTextOnlyWhileWaiting(prefs, conn(ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1")))
    }

    // W-015

    @Test fun `the local presets start with private HTTP and keyless on, others do not`() {
        val whisper = CONNECTION_PRESETS.first { it.title == "Local Whisper server" }
        val ollama = CONNECTION_PRESETS.first { it.title == "Ollama / Local Llama" }
        val groq = CONNECTION_PRESETS.first { it.title == "Groq" }
        assertTrue(startsWithPrivateHttp(null, whisper, allowPlainHttp = true))
        assertTrue(startsKeyless(null, whisper))
        assertTrue(startsWithPrivateHttp(null, ollama, allowPlainHttp = true))
        assertFalse(startsWithPrivateHttp(null, groq, allowPlainHttp = true))
        assertFalse(startsKeyless(null, groq))
        assertFalse("a build that refuses plain HTTP never starts with it on", startsWithPrivateHttp(null, whisper, allowPlainHttp = false))
        val saved = Connection(name = "n", kind = ConnectionKind.OPENAI_COMPATIBLE, baseUrl = "http://localhost:8000/v1", allowHttp = false, allowNoKey = false)
        assertFalse("a saved choice wins over the preset", startsWithPrivateHttp(saved, whisper, allowPlainHttp = true))
        assertFalse(startsKeyless(saved, whisper))
    }

    @Test fun `a local preset passes its own validation as the editor starts`() {
        org.junit.Assume.assumeTrue("Play refuses plain HTTP, so it offers no local preset", Distribution.allowPlainHttp)
        val whisper = CONNECTION_PRESETS.first { it.title == "Local Whisper server" }
        val draft = Connection(name = "Local", kind = whisper.kind, baseUrl = whisper.baseUrl, allowHttp = startsWithPrivateHttp(null, whisper, true), allowNoKey = startsKeyless(null, whisper), preset = whisper.title)
        draft.validate("")
    }

    // W-025

    @Test fun `GPU server errors name the pairing token and never a key`() {
        val keyless = runCatching { ProviderProfile(PAIRED_SERVER_ID, "n", "speech", "transcription", "https://gpu.example/v1", "m").validate("") }.exceptionOrNull()!!
        val noKey = pairedProblem(c, keyless, R.string.l10n_srv_check_details)
        val unreachable = pairedProblem(c, java.io.IOException(COULD_NOT_CONNECT_MESSAGE), R.string.l10n_srv_cannot_reach)
        val http = pairedProblem(c, ModelListHttpException(401, "Connection returned HTTP 401; check the key and address"), R.string.l10n_srv_cannot_reach)
        listOf(noKey, unreachable, http).forEach { assertFalse(it, it.contains("key", ignoreCase = true)); assertFalse(it, it.contains("keyless", ignoreCase = true)) }
        listOf(noKey, unreachable, http).forEach { assertTrue(it, it.contains("token", ignoreCase = true)) }
        assertTrue(http.contains("401"))
        assertEquals("Another message passes through", "Choose a model", pairedProblem(c, IllegalArgumentException("Choose a model"), R.string.l10n_srv_check_details))
    }

    // W-026

    @Test fun `the README says both limits of a take locked by a tap, every locale cue names the silence limit and none claims there is no limit`() {
        val minutes = (SilenceStop.IDLE_CAP_MS / 60_000).toString()
        val seconds = (SilenceStop.LIMIT_MS / 1000).toString()
        // The 30 minute part lives in the README. The cue is a one line hint: it names the silence stop only.
        val readme = File("../README.md").readText()
        assertTrue("README names $seconds seconds of silence", readme.contains("$seconds seconds of silence"))
        assertTrue("README names $minutes minutes without a touch", readme.contains("$minutes minutes"))
        // Home's Record a thought locks without the rule, so the sentence must say the take starts on the bottom bar.
        assertTrue("README ties the rule to the bottom bar button", readme.contains("quick tap on the bottom bar's record button stops by itself after $seconds seconds of silence"))
        listOf("values") .plus(locales.map { "values-$it" }).forEach { dir ->
            val strings = readStrings(dir)
            val silence = strings.getValue("bar_mic_panel_locked_silence")
            assertTrue("$dir silence cue names $seconds s: $silence", Regex("(^|\\D)$seconds(\\D|$)").containsMatchIn(silence))
            assertFalse("$dir silence cue stays short and drops the $minutes minute part: $silence", silence.contains(minutes))
            val cue = strings.getValue("bar_mic_panel_locked")
            assertFalse("$dir plain locked cue has no number: $cue", cue.any { it.isDigit() })
        }
        assertFalse(readStrings("values").getValue("l10n_st_tap_to_start").contains("no time limit", ignoreCase = true))
        assertNotEquals(readStrings("values").getValue("l10n_st_tap_to_start"), "Tap to start. There is no time limit.")
    }

    // W-016 and the voice command wording

    private val sessionStem = mapOf("values" to "private session", "values-es" to "sesion", "values-fr" to "session", "values-it" to "session", "values-ja" to "セッション",
        "values-pt-rBR" to "sess", "values-ru" to "сеанс", "values-tr" to "oturum", "values-zh-rCN" to "会话")
    private val gpuStem = mapOf("values" to "GPU server", "values-es" to "servidor GPU", "values-fr" to "serveur GPU", "values-it" to "server GPU", "values-ja" to "GPUサーバー",
        "values-pt-rBR" to "servidor GPU", "values-ru" to "GPU", "values-tr" to "GPU sunucu", "values-zh-rCN" to "GPU 服务器")

    private fun dirs() = listOf("values") + locales.map { "values-$it" }

    private fun plain(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

    @Test fun `private sessions have one name in the flow screens and the trace`() {
        val keys = listOf("flowscr_skipped_private_note", "flowscr_use_for_private", "flowscr_skip_for_private", "flowscr_join_private_skip", "flowscr_join_private_use", "trace_skip_private_take")
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            val stem = sessionStem.getValue(dir)
            keys.forEach { k -> assertTrue("$dir/$k should say \"$stem\": ${strings.getValue(k)}", plain(strings.getValue(k)).contains(plain(stem))) }
        }
        listOf("private take", "private takes").forEach { old -> keys.forEach { k -> assertFalse(readStrings("values").getValue(k).contains(old, ignoreCase = true)) } }
    }

    @Test fun `the paired server has one name, GPU server, in the labels and in the voice command lines`() {
        val keys = listOf("settings_speech_choice_server", "tt_use_server", "tdy_needs_server", "l10n_set_cmd_uses_text_model", "l10n_set_cmd_reads", "l10n_set_cmd_learn", "settings_typing_commands_on")
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            keys.forEach { k ->
                assertTrue("$dir/$k should say ${gpuStem.getValue(dir)}: ${strings.getValue(k)}", strings.getValue(k).contains(gpuStem.getValue(dir)))
            }
        }
        val english = readStrings("values")
        listOf("paired server", "private server", "own server").forEach { old -> keys.forEach { k -> assertFalse("$k still says $old", english.getValue(k).contains(old, ignoreCase = true)) } }
    }

    @Test fun `the voice command lines use each locale's writing connection term`() {
        val term = mapOf("values" to "writing connection", "values-es" to "conexión de redacción", "values-fr" to "connexion de rédaction", "values-it" to "connessione di scrittura",
            "values-ja" to "文章作成の接続", "values-pt-rBR" to "conexão de escrita", "values-ru" to "для написания", "values-tr" to "yazma bağlantı", "values-zh-rCN" to "写作连接")
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            listOf("l10n_set_cmd_uses_text_model", "l10n_set_cmd_reads", "l10n_set_cmd_learn", "settings_typing_commands_on", "tdy_needs_server").forEach { k ->
                assertTrue("$dir/$k should say ${term.getValue(dir)}: ${strings.getValue(k)}", strings.getValue(k).lowercase().contains(term.getValue(dir)))
            }
        }
    }

    @Test fun `Tools quotes the Polishing switch by the name Settings shows, in every locale`() {
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            val label = strings.getValue("settings_polishing_switch_title")
            listOf("polish_style_off", "studio_polish_off").forEach { k -> assertTrue("$dir/$k should quote \"$label\": ${strings.getValue(k)}", strings.getValue(k).contains(label)) }
        }
    }

    @Test fun `the language chip on Home uses the same words as Settings`() {
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            assertEquals(dir, strings.getValue("settings_speech_languages_auto"), strings.getValue("home_chip_auto_language"))
        }
    }

    @Test fun `the phone trace line names the Models screen as each locale titles it`() {
        dirs().forEach { dir ->
            val strings = readStrings(dir)
            assertTrue(dir, strings.getValue("trace_skip_setup_phone").contains(strings.getValue("routes_title_models")))
        }
    }

    private fun readStrings(dir: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$dir/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i -> val e = nodes.item(i) as Element; e.getAttribute("name") to e.textContent.replace("\\'", "'") }
    }
}
