package dev.sudharsana.babbleflow

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Private session is not saved, but its audio still reaches a speech step that does not skip it. No text may promise otherwise. */
class PrivateSessionWordingTest {
    /** Per locale: the retired promise, and the words that now say the service or server still gets the audio. */
    private val locales = mapOf(
        "values" to ("uploaded" to "still gets the audio"),
        "values-es" to ("ni se suben" to "siguen recibiendo el audio"),
        "values-fr" to ("ni envoyées" to "reçoivent quand même l\\'audio"),
        "values-it" to ("né caricate" to "ricevono comunque l\\'audio"),
        "values-ja" to ("アップロード" to "音声は送られます"),
        "values-pt-rBR" to ("nem enviadas" to "ainda recebem o áudio"),
        "values-ru" to ("не загружаются" to "всё равно получают аудио"),
        "values-tr" to ("yüklenmez" to "sesi yine de alır"),
        "values-zh-rCN" to ("上传" to "仍会收到音频"),
    )

    private fun line(folder: String) = File("src/main/res/$folder/strings.xml").readLines().single { "name=\"studio_private_temporary\"" in it }

    @Test fun `the Recorder says the audio still reaches the speech service in every language`() {
        for ((folder, words) in locales) {
            val (retired, sent) = words
            val line = line(folder)
            assertFalse("$folder still promises no upload: $line", retired in line)
            assertTrue("$folder does not say the audio is sent: $line", sent in line)
        }
    }

    @Test fun `the privacy policy and the glossary say the same`() {
        val bullet = File("../PRIVACY.md").readLines().single { it.startsWith("* Turn on **Private session**") }
        assertTrue(bullet, "still receives that take's audio" in bullet)
        val row = File("../docs/GLOSSARY.md").readLines().single { it.startsWith("| private session | A take") }
        assertFalse(row, "uploaded" in row)
    }
}
