package dev.sudharsana.babbleflow

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * G-008: also backs the `po_help` claim "polishing with This phone keeps working, but other polishing ... paused" (9 locales): the first two tests prove the
 * first half, the cloud case proves the second. Change that copy only together with these tests.
 *
 * G-008: This phone polishing is allowed and labelled under On this phone only, and cloud polishing is still refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class PhoneOnlyPolishRerunTest {
    private val c get()=RuntimeEnvironment.getApplication()
    private val gib=1024L*1024*1024
    private fun text(id:String)=ProviderProfile(id,"Text $id","text","chat","https://$id.example/v1","m-$id",allowNoKey=true)
    private lateinit var model:Model
    private val oldNative=SpeechFlows.nativeAvailable
    private val speech get()=SpeechChoice(PHONE_TARGET,model.archive,null)
    @Before fun setup() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        LocalPhoneModel.deviceProvider={LocalPolishDevice(listOf("arm64-v8a"),12*gib,50*gib)}
        PolishFlows.save(c,PolishFlow(1,true,listOf(FlowStep(PHONE_TARGET,addedAt=0,id="phone-polish"))))
        SpeechFlows.nativeAvailable={true}
        // An installed speech model, so the speech half of a re run under On this phone only can resolve.
        model=MODEL_CATALOG.first {it.archive==RECOMMENDED_ARCHIVE}
        ModelDownloader.modelDir(c,model).apply {
            mkdirs()
            java.io.File(this,"base-tokens.txt").writeText("a 0");java.io.File(this,"base-encoder.int8.onnx").writeText("e");java.io.File(this,"base-decoder.int8.onnx").writeText("d")
        }
    }
    @After fun tearDown() {PhoneOnly.set(c,false);LocalPhoneModel.deviceProvider=LocalPhoneModel::device;SpeechFlows.nativeAvailable=oldNative}

    @Test fun `the label names This phone polishing instead of Setup needed`() {
        assertEquals("This phone · polishing",CleanupRouting.label(c))
        PhoneOnly.set(c,true)
        assertEquals("This phone · polishing",CleanupRouting.label(c))
    }
    @Test fun `an explicit re run with This phone polishing is allowed while On this phone only is on`() {
        PhoneOnly.set(c,true)
        val route=StudioRoute.capture(c,RouteOverride(speech,PolishChoice.Step(PHONE_TARGET,"")))
        assertNull(route.cleanupWarning)
        assertTrue(route.automaticCleanup!!.phoneModel)
    }
    @Test fun `This phone polishing needs no consent time outside the flow`() {
        PolishFlows.save(c,PolishFlow(1,true,emptyList()))
        PhoneOnly.set(c,true)
        val route=CleanupRouting.captureChoice(c,PHONE_TARGET,"",null,cloudAllowed=true)
        assertTrue(route.phoneModel)
    }
    @Test fun `cloud polishing stays blocked in a re run while On this phone only is on`() {
        val cloud=text("cloud");c.saveConnection(cloud,"")
        PhoneOnly.set(c,true)
        val route=StudioRoute.capture(c,RouteOverride(speech,PolishChoice.Step(cloud.id,"m"),consentAt=1L))
        assertNull(route.automaticCleanup)
        assertEquals(CleanupRouting.privacyNotice(),route.cleanupWarning)
        assertThrows(RouteRefused::class.java) {CleanupRouting.captureChoice(c,cloud.id,"m",1L,cloudAllowed=true)}
    }
}
