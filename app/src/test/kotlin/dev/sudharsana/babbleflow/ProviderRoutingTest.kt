package dev.sudharsana.babbleflow

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ProviderRoutingTest {
    @Test fun `speech and text routes persist independently when switching providers`() {
        val c=RuntimeEnvironment.getApplication()
        val p=c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        p.edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val first=ProviderProfile(name="GPU A",role="speech",protocol="transcription",baseUrl="https://asr-a.example.com",model="model-a",allowNoKey=true)
        val second=first.copy(id="second",name="GPU B",baseUrl="https://asr-b.example.com",model="model-b",language="ta")
        val text=ProviderProfile(name="Local text",role="text",protocol="chat",baseUrl="https://text.example.com/v1",model="cleanup",allowNoKey=true)
        listOf(first,second,text).forEach { c.saveConnection(it,"") }
        c.activateSpeech(first)
        c.activateText(text,true)
        assertEquals(first.id,SpeechFlows.primaryProfile(c)?.id)
        c.activateSpeech(second)
        assertEquals("https://asr-b.example.com/v1/audio/transcriptions",ServerConfig.load(c).endpoint())
        assertEquals("model-b",ServerConfig.load(c).model)
        assertEquals("ta",ServerConfig.load(c).language)
        assertEquals(text.id,WritingChoices.profile(c)?.id)
        assertEquals("cleanup",CleanupProviderConfig.load(c).requestModel())
        assertTrue(p.getBoolean("use_post_processing",false))
        c.activateText(text,false)
        assertFalse(p.getBoolean("use_post_processing",true))
        assertEquals(second.id,SpeechFlows.primaryProfile(c)?.id)
        c.removeConnection(second)
        assertTrue(p.getBoolean("use_local",false))
        assertFalse(Connections.all(c).any { it.id==second.id })
        assertTrue(Connections.all(c).any { it.id==first.id })
        assertEquals(text.id,WritingChoices.profile(c)?.id)
    }
    @Test fun `one connection serves speech polishing and writing with a model on each use`() {
        val c=RuntimeEnvironment.getApplication()
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        val router=Connection("or","OpenRouter",ConnectionKind.OPENAI_COMPATIBLE,"https://openrouter.ai/api/v1",allowNoKey=true)
        Connections.save(c,router,"")
        SpeechFlows.activate(c,router,"openai/whisper-large-v3")
        PolishFlows.choose(c,true,"or","google/gemma-4")
        WritingChoices.save(c,WritingChoice(1,"or","meta-llama/llama-3.3-70b-instruct"))
        assertEquals("openai/whisper-large-v3",ServerConfig.load(c).model)
        assertEquals("google/gemma-4",CleanupRouting.capture(c)!!.model)
        assertEquals("meta-llama/llama-3.3-70b-instruct",CleanupProviderConfig.load(c).requestModel())
        assertEquals(listOf("audio","polishing","writing"),connectionUsage(router,ConnectionRouting.load(c)))
        assertEquals(1,Connections.all(c).size)
    }
    @Test fun `no writing choice fails closed instead of reviving a legacy provider`() {
        val c=RuntimeEnvironment.getApplication()
        val p=c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        p.edit().clear().putBoolean("provider_profiles_migrated",true)
            .putString("selected_text_profile","deleted-profile")
            .putString("cleanup_provider","openai_compatible")
            .putString("cleanup_base_url","https://legacy.example.com/v1").commit()
        val config=CleanupProviderConfig.load(c)
        assertThrows(IllegalArgumentException::class.java) { config.endpoint() }
        assertEquals("",CleanupProviderConfig.key(c,config))
    }
}
