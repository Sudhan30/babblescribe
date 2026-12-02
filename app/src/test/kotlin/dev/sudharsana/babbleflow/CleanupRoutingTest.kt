package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Cleanup uses only the model the user chose on step 1 of the polishing flow. A missing choice means cleanup is unavailable, never another provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CleanupRoutingTest {
    private val c get()=RuntimeEnvironment.getApplication()
    private fun text(id:String)=ProviderProfile(id,"Text $id","text","chat","https://$id.example/v1","m-$id",allowNoKey=true)
    @Before fun setup() {c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()}

    @Test fun pairedStepWithoutAPairedServerNeverUsesTheWritingProfile() {
        val writing=text("writing");c.saveConnection(writing,"");c.selectWriting(writing)
        c.appPrefs().edit().putString(PolishFlows.KEY,PolishFlow(1,true,listOf(FlowStep(PAIRED_SERVER_ID,addedAt=1,id="c-1"))).json().toString()).commit()
        assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}
        c.appPrefs().edit().putString(PolishFlows.KEY,PolishFlow(1,true,emptyList()).json().toString()).commit()
        assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}
    }

    @Test fun anEmptyOrDanglingFlowUsesNoProvider() {
        listOf(text("a"),text("b")).forEach {c.saveConnection(it,"")}
        c.selectWriting(text("a"))
        PolishFlows.save(c,PolishFlow(1,true,emptyList()))
        assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}
        c.appPrefs().edit().putString(PolishFlows.KEY,PolishFlow(1,true,listOf(FlowStep("missing",addedAt=1,id="c-1",model="m"))).json().toString()).commit()
        assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}
    }

    @Test fun cleanupOffCapturesNothing() {
        c.saveConnection(text("a"),"")
        c.activateCleanup(text("a"),enabled=false)
        assertNull(CleanupRouting.capture(c))
    }

    @Test fun stepOneUsesExactlyItsConnectionAndModel() {
        listOf(text("a"),text("b")).forEach {c.saveConnection(it,"")}
        PolishFlows.choose(c,true,"b","chosen-model")
        val route=CleanupRouting.capture(c)!!
        assertEquals("b",route.profile!!.id);assertEquals("chosen-model",route.model)
        assertEquals("https://b.example/v1/chat/completions",route.profile!!.endpoint())
    }

    @Test fun theModelIsPartOfTheRouteIdentity() {
        c.saveConnection(text("a"),"")
        PolishFlows.choose(c,true,"a","one");val first=CleanupRouting.capture(c)!!
        PolishFlows.choose(c,true,"a","two");val second=CleanupRouting.capture(c)!!
        assertNotEquals(first.identity(),second.identity())
        assertFalse(CleanupRouting.current(c,first));assertTrue(CleanupRouting.current(c,second))
    }

    @Test fun aHeldStepIsUnavailableUntilTheUserChoosesItAgain() {
        c.saveConnection(text("a"),"")
        PolishFlows.choose(c,true,"a","one")
        PolishFlows.hold(c,"a")
        assertEquals(PolishFlows.HELD,assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}.message)
        PolishFlows.choose(c,true,"a","one")
        assertEquals("a",CleanupRouting.capture(c)!!.profile!!.id)
    }

    @Test fun pairedStepUsesThePairedServer() {
        val paired=ProviderProfile("configured-server","Private GPU","speech","transcription","https://gpu.example/v1","whisper-large-v3",allowNoKey=true)
        c.saveConnection(paired,"");c.saveConnection(text("writing"),"")
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
        val route=CleanupRouting.capture(c)!!
        assertNull(route.profile);assertEquals("https://gpu.example/v1",route.paired!!.baseUrl)
    }

    @Test fun theSpeechModelOfThePairedServerIsNotPartOfTheCleanupRoute() {
        val paired=ProviderProfile("configured-server","Private GPU","speech","transcription","https://gpu.example/v1","whisper-large-v3",allowNoKey=true)
        c.saveConnection(paired,"");c.activateSpeech(paired)
        PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
        val route=CleanupRouting.capture(c)!!
        SpeechFlows.updateStep(c,SpeechFlows.load(c).steps.single().id,"another-model","ta")
        assertEquals(route,CleanupRouting.capture(c));assertTrue(CleanupRouting.current(c,route))
    }

    @Test fun theWritingChoiceNeverLeaksIntoCleanup() {
        val writing=text("writing");c.saveConnection(writing,"");c.selectWriting(writing)
        PolishFlows.save(c,PolishFlow(1,true,emptyList()))
        assertThrows(IllegalStateException::class.java) {CleanupRouting.capture(c)}
        assertEquals(emptyList<FlowStep>(),PolishFlows.load(c).steps)
    }

    @Test fun nothingWritesTheLegacyCleanupKeysAnyMore() {
        c.saveConnection(text("a"),"")
        c.appPrefs().edit().putString("cleanup_route","paired").putString("selected_cleanup_profile","stale").putString("selected_text_profile","stale").commit()
        PolishFlows.choose(c,true,"a","m");c.selectWriting(text("a"))
        val p=c.appPrefs()
        assertEquals("paired",p.getString("cleanup_route",null));assertEquals("stale",p.getString("selected_cleanup_profile",null));assertEquals("stale",p.getString("selected_text_profile",null))
        assertTrue(p.getBoolean("use_post_processing",false)) // the one legacy mirror that is still written
    }

    @Test fun emptyCleanupChoiceNeverResolvesToTheWritingProfile() {
        val writing=text("writing").toConnection()
        assertThrows(IllegalArgumentException::class.java) {resolveCleanupRoute(true,"","",listOf(writing))}
        assertThrows(IllegalArgumentException::class.java) {resolveCleanupRoute(true,"writing","",listOf(writing))}
        assertEquals("",resolveCleanupRoute(false,"","",listOf(writing)))
        assertEquals(PAIRED_SERVER_ID,resolveCleanupRoute(true,PAIRED_SERVER_ID,"",listOf(writing)))
        assertEquals("writing",resolveCleanupRoute(true,"writing","m",listOf(writing)))
    }
}
