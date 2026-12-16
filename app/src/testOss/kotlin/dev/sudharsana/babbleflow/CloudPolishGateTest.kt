package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** ADR-004: private takes and "Phone and my server only" never send text to a cloud polishing step. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class CloudPolishGateTest {
    private val c get()=RuntimeEnvironment.getApplication()
    private fun cloud()=ProviderProfile("or","OpenRouter","text","chat","https://openrouter.ai/api/v1","m",allowNoKey=true)
    private fun paired(server:MockWebServer)=ProviderProfile(PAIRED_SERVER_ID,"Paired","speech","transcription",server.url("/v1").toString(),"whisper-large-v3",allowHttp=true,allowNoKey=true)
    @Before fun setup() {c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()}

    @Test fun aPrivateTakeAndTheSwitchBothRefuseAHostedStepAndNothingElseDoes() {
        c.saveConnection(cloud(),"");PolishFlows.choose(c,true,"or","m")
        assertNotNull(CleanupRouting.capture(c))
        assertNull(CleanupRouting.capture(c,privateTake=true))
        assertNull(CleanupRouting.capture(c,cloudAllowed=false))
        assertTrue(CleanupRouting.refusedForPrivacy(c,true,true));assertTrue(CleanupRouting.refusedForPrivacy(c,false,false))
        assertFalse(CleanupRouting.refusedForPrivacy(c,false,true))
    }

    @Test fun aPrivateAddressIsNotCloud() {
        val nas=ProviderProfile("nas","NAS","text","chat","https://nas.local/v1","m",allowNoKey=true)
        c.saveConnection(nas,"");PolishFlows.choose(c,true,"nas","m")
        assertNotNull(CleanupRouting.capture(c,privateTake=true,cloudAllowed=false))
    }

    @Test fun theStudioRouteCarriesTheNoticeInsteadOfAHostedRoute() {
        c.saveConnection(cloud(),"");PolishFlows.choose(c,true,"or","m")
        val nas=ProviderProfile("nas","NAS","speech","transcription","https://nas.local/v1","w",allowNoKey=true)
        c.saveConnection(nas,"")
        SpeechFlows.save(c, SpeechFlow(2,listOf(FlowStep("nas",addedAt=1,model="w")))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
        val route=StudioRoute.capture(c)
        assertNull(route.automaticCleanup);assertEquals(CleanupRouting.CLOUD_OFF_NOTICE,route.cleanupWarning)
        assertEquals("Not polished · cloud polishing is off here · original words kept",CleanupRouting.CLOUD_OFF_NOTICE)
    }

    @Test fun aHostedStepSendsNoRequestAndAPairedStepStillPolishes() = runBlocking<Unit> {
        // No route is captured for the hosted step, so the cleaner has nothing to send to: the gate acts before any request exists.
        c.saveConnection(cloud(),"");PolishFlows.choose(c,true,"or","m")
        assertNull(CleanupRouting.capture(c,privateTake=true,cloudAllowed=true))
        assertNull(CleanupRouting.capture(c,privateTake=false,cloudAllowed=false))
        MockWebServer().use {server->
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(MockResponse().setBody("""{"text":"Hello.","outcome":"cleaned"}"""))
            c.saveConnection(paired(server),"");PolishFlows.choose(c,true,PAIRED_SERVER_ID,"")
            val route=CleanupRouting.capture(c,privateTake=true,cloudAllowed=false)!!
            val result=AndroidDictationCleaner(c).clean(CleanupDocument({sequenceOf("hello")}),route,"en",emptyList()) {}
            assertEquals("cleaned",result.outcome);assertEquals(2,server.requestCount)
        }
    }

    @Test fun aGatedRouteMustStayOnTheOwnNetwork() {
        val nas=ProviderProfile("nas","NAS","text","chat","https://box.ts.net/v1","m",allowNoKey=true)
        c.saveConnection(nas,"");PolishFlows.choose(c,true,"nas","m")
        assertFalse(CleanupRouting.capture(c)!!.ownNetworkOnly)
        val gated=CleanupRouting.capture(c,privateTake=true)!!
        assertTrue(gated.ownNetworkOnly);assertTrue(CleanupRouting.capture(c,cloudAllowed=false)!!.ownNetworkOnly)
        assertTrue(CleanupRouting.current(c,gated))
    }

    @Test fun theOwnNetworkClientRefusesANameThatResolvesPublicly() {
        val publicDns=object:okhttp3.Dns {override fun lookup(hostname:String)=listOf(java.net.InetAddress.getByAddress(hostname,byteArrayOf(8,8,8,8)))}
        val client=okhttp3.OkHttpClient.Builder().ownNetworkOnly(publicDns).build()
        val e=assertThrows(PrivateAddressRefused::class.java) {client.newCall(okhttp3.Request.Builder().url("https://box.ts.net/v1").build()).execute()}
        assertTrue(e.message!!.contains("box.ts.net"))
        val mixed=object:okhttp3.Dns {override fun lookup(hostname:String)=listOf(java.net.InetAddress.getByAddress(hostname,byteArrayOf(192.toByte(),168.toByte(),1,5)),java.net.InetAddress.getByAddress(hostname,byteArrayOf(8,8,8,8)))}
        assertThrows(PrivateAddressRefused::class.java) {okhttp3.OkHttpClient.Builder().ownNetworkOnly(mixed).build().newCall(okhttp3.Request.Builder().url("https://box.ts.net/v1").build()).execute()}
    }

    @Test fun aVoiceCommandIsRefusedForACloudWritingModelWhileTheSwitchIsOn() {
        val cloud=cloud()
        assertEquals(WritingChoices.CLOUD_COMMAND_REFUSED,WritingChoices.commandRefusal(cloud,false))
        assertNull(WritingChoices.commandRefusal(cloud,true))
        assertNull(WritingChoices.commandRefusal(cloud.copy(baseUrl="https://nas.local/v1"),false))
    }

    @Test fun theWritingConfigAndKeyComeFromOneChoice() {
        val a=ProviderProfile("a","A","text","chat","https://a.example/v1","ma",allowNoKey=true)
        c.saveConnection(a,"");c.selectWriting(a)
        val (profile,_)=WritingChoices.route(c)!!
        assertEquals("ma",profile.model)
        val config=CleanupProviderConfig.load(c)
        assertEquals(WritingChoices.route(c)!!.second,CleanupProviderConfig.key(c,config))
        // A config that is no longer the choice's gets no key at all.
        assertEquals("",CleanupProviderConfig.key(c,config.copy(baseUrl="https://elsewhere.example/v1")))
    }
}
