package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The line under the chips, one test per row of ADR-011 section 3 (D4). The sentences are the table's, word for word. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingPassLineTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val phone = LineStep(phone = true, provider = "This phone", host = "", costMicros = null)
    private val eleven = LineStep(phone = false, provider = "ElevenLabs", host = "api.elevenlabs.io", costMicros = 190_000)
    private val hour = 3_600_000L
    private fun line(speakers: List<LineStep>, speech: LineSpeech?, plan: PassPlan, audioMs: Long = hour, phoneMs: Long = 1_500_000) =
        MeetingPassLine.build(c, audioMs, speakers, speech, plan, phoneMs)

    @Test fun `time is rounded up to five minutes and says about`() {
        assertEquals("about 5 min", MeetingPassLine.time(c, 1))
        assertEquals("about 25 min", MeetingPassLine.time(c, 1_500_000))
        assertEquals("about 30 min", MeetingPassLine.time(c, 1_500_001))
        assertEquals("about 1 h 10 min", MeetingPassLine.time(c, 70 * 60_000L))
        assertEquals("about 2 h", MeetingPassLine.time(c, 2 * hour))
    }

    @Test fun `the phone finds speakers and the phone writes the words`() {
        assertEquals("Stays on this phone · about 25 min, plus writing the words", line(listOf(phone), LineSpeech(SpeechWhere.PHONE, "This phone", "", null), PassPlan.WORDS))
    }

    @Test fun `the phone finds speakers and a cloud speech step writes the words`() {
        assertEquals(
            "Speakers are found on this phone · about 25 min, plus writing the words. Then 60 min of audio goes to Groq (api.groq.com) to write the words. Their terms apply. About ${'$'}0.12",
            line(listOf(phone), LineSpeech(SpeechWhere.CLOUD, "Groq", "api.groq.com", 120_000), PassPlan.WORDS),
        )
        assertFalse("without an estimate there is no About price", line(listOf(phone), LineSpeech(SpeechWhere.CLOUD, "Groq", "api.groq.com", null), PassPlan.WORDS).contains("About \$"))
    }

    @Test fun `the phone finds speakers and the paired server writes the words`() {
        assertEquals(
            "Speakers are found on this phone · about 25 min, plus writing the words. Then 60 min of audio goes to your server (gpu.example) to write the words.",
            line(listOf(phone), LineSpeech(SpeechWhere.SERVER, "Server", "gpu.example", null), PassPlan.WORDS),
        )
    }

    @Test fun `a cloud speaker step`() {
        assertEquals("Sends 60 min of audio to ElevenLabs (api.elevenlabs.io). Their terms apply. About ${'$'}0.19", line(listOf(eleven), null, PassPlan.WORDS))
    }

    @Test fun `a step that can fail and another that follows`() {
        val text = line(listOf(eleven, phone), null, PassPlan.WORDS)
        assertTrue(text.startsWith("Sends 60 min of audio to ElevenLabs"))
        assertTrue(text.endsWith("If this does not finish, This phone is tried next. It stays on this phone."))
        val back = line(listOf(phone, eleven), LineSpeech(SpeechWhere.PHONE, "This phone", "", null), PassPlan.WORDS)
        assertTrue(back.endsWith("If this does not finish, ElevenLabs (api.elevenlabs.io) is tried next. It gets the whole recording. Their terms apply."))
    }

    @Test fun `turn mode names the request bound and where the requests go`() {
        assertEquals(
            "Writes the words in short parts, one for each turn: up to 2500 requests to this phone. No charge per request. about 25 min, plus writing the words",
            line(listOf(phone), LineSpeech(SpeechWhere.PHONE, "This phone", "", null), PassPlan.TURNS).replace(Regex("\\d,?\\d{3} requests"), "2500 requests"),
        )
        val server = line(listOf(phone), LineSpeech(SpeechWhere.SERVER, "Server", "gpu.example", null), PassPlan.TURNS)
        assertTrue(server.contains("requests to your server (gpu.example). No charge per request."))
        assertEquals("one request per 1.5 s of audio plus 100", 2_500L, MeetingPassLine.requestCap(hour))
    }

    @Test fun `no speakers still says where the words would go`() {
        assertEquals("Get the transcript without speakers. Stays on this phone.", line(emptyList(), LineSpeech(SpeechWhere.PHONE, "This phone", "", null), PassPlan.NONE))
        assertEquals("Get the transcript without speakers. Goes to your server (gpu.example).", line(emptyList(), LineSpeech(SpeechWhere.SERVER, "Server", "gpu.example", null), PassPlan.NONE))
        assertEquals(
            "Get the transcript without speakers. Sends 60 min of audio to Groq (api.groq.com). Their terms apply. About ${'$'}0.12",
            line(listOf(phone), LineSpeech(SpeechWhere.CLOUD, "Groq", "api.groq.com", 120_000), PassPlan.NONE),
        )
    }

    @Test fun `the minutes are rounded up and never zero`() {
        assertEquals(1, MeetingPassLine.minutes(1)); assertEquals(60, MeetingPassLine.minutes(hour)); assertEquals(61, MeetingPassLine.minutes(hour + 1))
    }

    @Test fun `the measured phone speed replaces the default and short passes are not recorded`() {
        val prefs = c.getSharedPreferences("rtf-test", 0).also { it.edit().clear().commit() }
        assertEquals(MeetingEstimate.DEFAULT_RTF, MeetingEstimate.rtf(prefs), 0f)
        MeetingEstimate.recordRtf(prefs, 60_000, 4 * 60_000L); assertEquals("under 5 minutes of audio says too little", MeetingEstimate.DEFAULT_RTF, MeetingEstimate.rtf(prefs), 0f)
        MeetingEstimate.recordRtf(prefs, 600_000, 30 * 60_000L); assertEquals(0.333f, MeetingEstimate.rtf(prefs), 0.001f)
        MeetingEstimate.recordRtf(prefs, 1, 30 * 60_000L); assertEquals("clamped to 0.02", 0.02f, MeetingEstimate.rtf(prefs), 0f)
        MeetingEstimate.recordRtf(prefs, 900 * 60_000L, 30 * 60_000L); assertEquals("clamped to 3.0", 3.0f, MeetingEstimate.rtf(prefs), 0f)
        assertEquals(1_080_000L, MeetingEstimate.phoneMs(hour, 0.3f))
    }

    @Test fun `later speech steps that a part may reach are named`() {
        val speech = LineSpeech(SpeechWhere.PHONE, "This phone", "", null, later = listOf(LineStep(false, "Groq", "api.groq.com", null), LineStep(true, "Other model", "", null)))
        val text = line(listOf(phone), speech, PassPlan.WORDS)
        assertTrue(text.endsWith("If this does not finish, Groq (api.groq.com) is tried next. It gets the whole recording. Their terms apply. If this does not finish, This phone is tried next. It stays on this phone."))
    }

    @Test fun `when no speech step can run the line says so instead of staying on the phone`() {
        val text = line(listOf(phone), null, PassPlan.NONE)
        assertEquals("Get the transcript without speakers. No speech step can run right now. Check your speech flow.", text)
        assertFalse(line(listOf(phone), null, PassPlan.WORDS).contains("Stays on this phone"))
    }

    @Test fun `the plain transcript line names every step its flow allows, with host and terms for a cloud one`() {
        val infos = listOf(SpeechStepInfo("My server", "w", EngineNetwork.PRIVATE, false, "gpu.example"), SpeechStepInfo("Groq", "g", EngineNetwork.CLOUD, false, "api.groq.com"))
        val speech = LineSpeech(SpeechWhere.SERVER, "My server", "gpu.example", null, later = listOf(LineStep(false, "Groq", "api.groq.com", null, terms = true)))
        val text = line(emptyList(), speech, PassPlan.NONE)
        assertEquals(infos.size, MeetingPassFlow.speechNames(MeetingPassFlow.forPlain(infos)).size)
        for (info in infos) assertTrue("${info.host} in: $text", text.contains(info.host))
        assertTrue(text.contains("Groq (api.groq.com) is tried next. It gets the whole recording. Their terms apply."))
    }

    @Test fun `a later step on the user's own server names its host and no terms`() {
        val text = line(listOf(phone), LineSpeech(SpeechWhere.PHONE, "This phone", "", null, later = listOf(LineStep(false, "My server", "gpu.example", null, terms = false))), PassPlan.WORDS)
        assertTrue(text.endsWith("If this does not finish, My server (gpu.example) is tried next. It gets the whole recording."))
    }

    @Test fun `editing a step's address or kind changes the flow key`() {
        val a = SpeechStepInfo("Groq", "g", EngineNetwork.CLOUD, true, "api.groq.com")
        assertNotEquals(MeetingPassFlow.forPlain(listOf(a)), MeetingPassFlow.forPlain(listOf(SpeechStepInfo("Groq", "g", EngineNetwork.CLOUD, true, "evil.example"))))
        assertNotEquals(MeetingPassFlow.forPlain(listOf(a)), MeetingPassFlow.forPlain(listOf(SpeechStepInfo("Groq", "g", EngineNetwork.PRIVATE, true, "api.groq.com"))))
    }

    @Test fun `the line and the key are built with the recording's language, as the pass is`() {
        val store = MeetingTestSupport.library()
        store.create("lang1", 16_000); store.setLanguage("lang1", "ta"); store.create("plain1", 16_000)
        assertEquals("ta", MeetingPassPlanner.languageOf(c, "lang1") { store })
        assertNull(MeetingPassPlanner.languageOf(c, "plain1") { store })
        assertNull(MeetingPassPlanner.languageOf(c, "missing") { store })
        // The planner accepts it and answers (a flow that cannot be read gives the no speakers line, never a crash).
        assertTrue(MeetingPassPlanner.describe(c, 60_000, "ta").line.isNotBlank())
    }

    // ---- what the sheet shows when nothing can find speakers ----

    private fun detail(name: String, network: EngineNetwork, host: String, times: Boolean = false) = SpeechDetail(SpeechStepInfo(name, "m-$name", network, times, host), null)
    private fun view(speech: List<SpeechDetail>?, speakers: List<SpeakerLine> = emptyList()) = MeetingPassPlanner.planView(c, hour, speakers, speech, packReady = false, phoneMs = 1_500_000)

    @Test fun `with no speaker step the line shown on the plain button names every step the plain flow may send to`() {
        val cases = listOf(
            listOf(detail("My server", EngineNetwork.PRIVATE, "gpu.example"), detail("Groq", EngineNetwork.CLOUD, "api.groq.com")),
            listOf(detail("This phone", EngineNetwork.NONE, "", times = true), detail("Gemini", EngineNetwork.CLOUD, "generativelanguage.googleapis.com")),
        )
        for (speech in cases) {
            val v = view(speech)
            assertFalse(v.hasSpeakerStep)
            for (d in speech) assertTrue("${d.info.name} in: ${v.shownLine}", v.shownLine.contains(if (d.info.host.isBlank()) "this phone" else d.info.host, ignoreCase = true))
            assertEquals("the line shown is the line the plain button is held to", v.plainLine, v.shownLine)
            assertEquals(speech.size, MeetingPassFlow.speechNames(v.plainFlow).size)
            assertTrue(v.shownLine.contains("Their terms apply."))
        }
    }

    @Test fun `with a speaker step the speaker line is shown and the plain line still names its own steps`() {
        val speech = listOf(detail("This phone", EngineNetwork.NONE, "", times = true), detail("Groq", EngineNetwork.CLOUD, "api.groq.com", times = true))
        val v = view(speech, listOf(SpeakerLine("phone-speakers@", phone)))
        assertTrue(v.hasSpeakerStep); assertEquals(v.line, v.shownLine)
        assertTrue(v.plainLine.contains("Groq (api.groq.com)"))
    }

    @Test fun `the flow in the view is the flow the runner would key, whatever the language`() {
        val speech = listOf(detail("This phone", EngineNetwork.NONE, "", times = true), detail("Groq", EngineNetwork.CLOUD, "api.groq.com", times = true))
        val v = view(speech, listOf(SpeakerLine("phone-speakers@", phone)))
        assertEquals(MeetingPassFlow.forPlan(listOf("phone-speakers@"), speech.map { it.info }, PassModeChoice.choose(speech.map { it.info })), v.flow)
        assertEquals(MeetingPassFlow.forPlain(speech.map { it.info }), v.plainFlow)
        assertEquals("no route captured gives no speakers, not a phone line", PassPlan.NONE, view(null).plan)
    }

    @Test fun `equal inputs give equal views so the sheet does not re-emit for nothing`() {
        val speech = listOf(detail("This phone", EngineNetwork.NONE, "", times = true), detail("Groq", EngineNetwork.CLOUD, "api.groq.com", times = true))
        val speakers = listOf(SpeakerLine("phone-speakers@", phone))
        assertEquals(view(speech, speakers), view(speech, speakers))
        assertEquals(view(null), view(null))
        assertNotEquals(view(speech, speakers), view(speech))
    }
}
