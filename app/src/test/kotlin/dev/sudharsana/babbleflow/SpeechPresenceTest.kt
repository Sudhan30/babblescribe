package dev.sudharsana.babbleflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPresenceTest {
    @Test fun `digital silence is not speech`() = assertFalse(SpeechPresence.hasSpeech(TestPcm.silence(5000)))
    @Test fun `low white noise is not speech`() = assertFalse(SpeechPresence.hasSpeech(TestPcm.noise(5000, -60.0)))
    @Test fun `a steady hum is not speech`() = assertFalse(SpeechPresence.hasSpeech(TestPcm.hum(5000, -40.0)))
    @Test fun `tone bursts totaling half a second inside noise are speech`() =
        assertTrue(SpeechPresence.hasSpeech(TestPcm.speechLike(5000, -60.0, -25.0, 125, 4)))
    @Test fun `quiet bursts at minus 40 dBFS are speech`() =
        assertTrue(SpeechPresence.hasSpeech(TestPcm.speechLike(5000, -65.0, -40.0, 125, 4)))
    @Test fun `a single 30 ms click is not speech`() =
        assertFalse(SpeechPresence.hasSpeech(TestPcm.speechLike(5000, -60.0, -15.0, 30, 1)))
    @Test fun `empty and tiny input is not speech`() {
        assertFalse(SpeechPresence.hasSpeech(ByteArray(0)))
        assertFalse(SpeechPresence.hasSpeech(ByteArray(1)))
        assertFalse(SpeechPresence.hasSpeech(ByteArray(101)))
    }
    @Test fun `odd length input still works`() {
        val speech = TestPcm.speechLike(5000, -60.0, -25.0, 125, 4)
        assertTrue(SpeechPresence.hasSpeech(speech.copyOf(speech.size - 1)))
    }
    @Test fun `loud steady noise with bursts only 5 dB above it fails open`() =
        assertTrue(SpeechPresence.hasSpeech(TestPcm.speechLike(5000, -30.0, -25.0, 125, 4)))
    @Test fun `loud steady noise alone also fails open`() = assertTrue(SpeechPresence.hasSpeech(TestPcm.noise(5000, -30.0)))
    @Test fun `quiet noise alone at minus 50 dBFS is still not speech`() = assertFalse(SpeechPresence.hasSpeech(TestPcm.noise(5000, -50.0)))
}
