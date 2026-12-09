package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PriceTableTest {
    private val table get()=PriceTable.load(RuntimeEnvironment.getApplication())

    @Test fun `the bundled asset parses and every entry cites a source and a check date`() {
        val t=table
        assertEquals("2026-12-09",t.version);assertEquals(11,t.size)
        listOf("OpenAI" to "whisper-1","OpenAI" to "gpt-4o-transcribe","Groq" to "whisper-large-v3-turbo","Groq" to "whisper-large-v3","ElevenLabs" to "scribe_v2").forEach {(p,m)->
            val e=t.lookup(p,m,PriceTable.AUDIO_HOUR)!!
            assertTrue("$p $m source",e.source.startsWith("https://"));assertEquals("2026-10-30",e.checked)
        }
        listOf("saaras:v4","saaras:v3").forEach {m->
            val e=t.lookup("Sarvam",m,PriceTable.AUDIO_HOUR)!!
            assertTrue("Sarvam $m source",e.source.startsWith("https://docs.sarvam.ai/"));assertEquals("2026-11-08",e.checked);assertEquals(312_000,e.amountMicros)
        }
        t.lookup("Deepgram","nova-3",PriceTable.AUDIO_HOUR)!!.let {e->
            assertEquals("https://deepgram.com/pricing",e.source);assertEquals("2026-11-08",e.checked);assertEquals(258_000,e.amountMicros)
        }
    }

    @Test fun `lookup returns the listed rates and the Groq minimum`() {
        val t=table
        assertEquals(360_000,t.lookup("OpenAI","whisper-1",PriceTable.AUDIO_HOUR)!!.amountMicros)
        assertEquals(40_000,t.lookup("Groq","whisper-large-v3-turbo",PriceTable.AUDIO_HOUR)!!.amountMicros)
        assertEquals(111_000,t.lookup("Groq","whisper-large-v3",PriceTable.AUDIO_HOUR)!!.amountMicros)
        assertEquals(10,t.lookup("Groq","whisper-large-v3",PriceTable.AUDIO_HOUR)!!.minBilledSeconds)
        assertEquals(220_000,t.lookup("ElevenLabs","scribe_v2",PriceTable.AUDIO_HOUR)!!.amountMicros)
    }

    @Test fun `a missing model or preset gives no estimate`() {
        val t=table
        assertNull(t.lookup("OpenAI","gpt-5-unknown",PriceTable.AUDIO_HOUR))
        assertNull(t.estimateAudio("OpenAI","gpt-5-unknown",60_000))
        assertNull(t.estimateAudio("My GPU / compatible speech server","whisper-large-v3",60_000))
        assertNull(t.estimateAudio(null,"whisper-1",60_000))
        assertNull(t.estimateTokens("OpenAI","whisper-1",1000,500))      // no token price listed, so no guess
    }

    @Test fun `Gemini 2_5 Flash is not priced because Google retired it, and Gemini 3_5 Flash-Lite is`() {
        val t=table
        assertNull(t.lookup("Google Gemini","gemini-2.5-flash",PriceTable.INPUT_MTOK))
        assertNull(t.lookup("Google Gemini","gemini-2.5-flash",PriceTable.OUTPUT_MTOK))
        assertNull(t.estimateTokens("Google Gemini","gemini-2.5-flash",120,15))
        assertEquals(74L,t.estimateTokens("Google Gemini","gemini-3.5-flash-lite",120,15)!!.micros)
    }

    @Test fun `audio estimates apply the rate and the minimum billed seconds`() {
        val t=table
        assertEquals(360_000L,t.estimateAudio("OpenAI","whisper-1",3_600_000)!!.micros)
        assertEquals(6_000L,t.estimateAudio("OpenAI","whisper-1",60_000)!!.micros)      // $0.006 a minute
        assertEquals("2026-12-09",t.estimateAudio("OpenAI","whisper-1",60_000)!!.version)
        assertEquals(5_200L,t.estimateAudio("Sarvam","saaras:v4",60_000)!!.micros)      // about $0.0052 a minute
        assertEquals(4_300L,t.estimateAudio("Deepgram","nova-3",60_000)!!.micros);assertEquals(5_200L,t.estimateAudio("Deepgram multilingual","nova-3",60_000)!!.micros)      // $0.0043 a minute
        assertEquals(308L,t.estimateAudio("Groq","whisper-large-v3",3_000)!!.micros)       // 3 s billed as 10 s: 111000*10/3600
        assertEquals(925L,t.estimateAudio("Groq","whisper-large-v3",30_000)!!.micros)
    }

    @Test fun `token estimates need a price for each side that has tokens`() {
        val t=PriceTable.parse("""{"version":"v","entries":[
            {"preset":"P","model":"m","unit":"input_mtok","amount_micros":150000},{"preset":"P","model":"m","unit":"output_mtok","amount_micros":600000},
            {"preset":"P","model":"in-only","unit":"input_mtok","amount_micros":100000}]}""")
        assertEquals(150_000L+300_000L,t.estimateTokens("P","m",1_000_000,500_000)!!.micros)
        assertEquals(10_000L,t.estimateTokens("P","in-only",100_000,0)!!.micros)
        assertNull(t.estimateTokens("P","in-only",100_000,10))
        assertNull(t.estimateTokens("P","m",0,0))
    }

    @Test fun `a malformed table is refused`() {
        assertThrows(Exception::class.java) {PriceTable.parse("""{"version":"v","entries":[{"preset":"P","model":"m","unit":"per_banana","amount_micros":1}]}""")}
        assertThrows(Exception::class.java) {PriceTable.parse("""{"version":"v","entries":[{"preset":"P","model":"m","unit":"audio_hour","amount_micros":-1}]}""")}
        assertThrows(Exception::class.java) {PriceTable.parse("not json")}
    }
}
