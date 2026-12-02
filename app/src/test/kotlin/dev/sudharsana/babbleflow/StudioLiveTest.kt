package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Optional operator acceptance. Paths and credentials are supplied outside the repository. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class StudioLiveTest {
    @Test fun `real configured HTTPS server transcribes public sample through the studio pipeline`()=runBlocking {
        val pairing=System.getenv("BABBLESCRIBE_LIVE_PAIRING_FILE")
        val pcm=System.getenv("BABBLESCRIBE_LIVE_PCM_FILE")
        assumeTrue(!pairing.isNullOrBlank() && !pcm.isNullOrBlank())
        val (config,key)=ServerConfig.fromJson(File(pairing!!).readText())
        require(config.baseUrl.startsWith("https://"))
        val bytes=File(pcm!!).readBytes();require(bytes.size in 3200..16000*2*120)
        val app=RuntimeEnvironment.getApplication();app.appPrefs().edit().putBoolean("use_post_processing",false).commit()
        val result=RoutedSpeech(app).transcribe(CapturedAudio(bytes),StudioRoute(false,config.model,"Acceptance server",config.copy(language="en"),key))
        assertTrue(result.text.isNotBlank());assertEquals(result.original,result.text)
        assertEquals("en",result.language);assertNull(DictationOverlayService.instance)
    }
}
