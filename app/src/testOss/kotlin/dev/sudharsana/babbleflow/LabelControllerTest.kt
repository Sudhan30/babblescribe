package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** The app scoped controller: Forget and Clear stop the run for good, and no note text is kept between runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class LabelControllerTest {
    private val app get()=RuntimeEnvironment.getApplication()
    private val key=KeyGenerator.getInstance("AES").apply {init(256)}.generateKey()
    private val server=MockWebServer()
    private lateinit var repo:TranscriptRepository
    private lateinit var labels:NoteLabels
    private val bodies=CopyOnWriteArrayList<String>()
    private val arrived=CountDownLatch(1)
    private var delaySeconds=2L
    private lateinit var activity:android.app.Activity

    @Before fun setup() {
        LabelsClient.clearCache();LabelRunController.reset();LabelGate.release()
        val cipher=AesHistoryCipher {key};labels=NoteLabels(NoteLabelDatabase(app,"ctl-l-${UUID.randomUUID()}.db"),cipher)
        repo=TranscriptRepository(app,TranscriptStore(TranscriptDatabase(app,"ctl-h-${UUID.randomUUID()}.db"),cipher),labels)
        LabelRunController.repoProvider={repo};LabelRunController.busyProvider={false}
        server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse {
                if(request.path!!.endsWith("/capabilities"))return MockResponse().setBody("""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1","max_notes":8,"max_chars":6000}}""")
                val body=request.body.readUtf8();bodies+=body;arrived.countDown()
                val n=JSONObject(body).getJSONArray("notes").getJSONObject(0).getInt("n")
                return MockResponse().setBody("""{"notes":[{"n":$n,"themes":[{"area":"work","topic":"sprint planning"}],"tone":"calm","register":"casual"}],"model":"m"}""")
                    .setBodyDelay(delaySeconds,TimeUnit.SECONDS)
            }
        }
        server.start()
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated",true).commit()
        app.saveConnection(ProviderProfile("configured-server","My server","speech","transcription",server.url("/v1").toString().trimEnd('/'),"whisper",allowHttp=true,allowNoKey=true),"")
        activity=Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).create().get()
        AppVisibility.visible(activity,true)
    }
    @After fun stop() {LabelRunController.cancel();AppVisibility.visible(activity,false);runCatching {server.shutdown()}}
    private suspend fun noteList():List<TranscriptEntry> {
        (1..3).forEach {i->repo.save(TranscriptEntry(text=(1..20).joinToString(" ") {"zz${i}zz$it"},createdAt=1000L*i),repo.policy())}
        return repo.entries()
    }
    private fun waitUntil(ms:Long=10_000,block:()->Boolean) {val end=System.currentTimeMillis()+ms;while(!block() && System.currentTimeMillis()<end)Thread.sleep(20)}

    @Test fun `Forget waits for the run to stop so nothing is written after the wipe`()=runBlocking {
        val entries=noteList()
        LabelRunController.start(app,entries)
        assertTrue("a request reached the server",arrived.await(10,TimeUnit.SECONDS))
        LabelRunController.forget(repo)
        assertFalse(LabelRunController.running());assertTrue(labels.all().isEmpty())
        Thread.sleep(2500)          // the slow answer would have landed by now
        assertTrue("nothing landed after the wipe",labels.all().isEmpty());assertEquals(RunPhase.IDLE,LabelRunController.state.value.phase)
    }
    @Test fun `clearing history cancels the run and nothing more is sent`()=runBlocking {
        val entries=noteList()
        LabelRunController.start(app,entries)
        assertTrue(arrived.await(10,TimeUnit.SECONDS))
        repo.clear()
        waitUntil {!LabelRunController.running()}
        assertFalse(LabelRunController.running());Thread.sleep(500)
        assertEquals(1,bodies.size);assertTrue(labels.all().isEmpty())
    }
    @Test fun `starting again reads the notes as they are now`()=runBlocking {
        delaySeconds=0
        val entries=noteList()
        repo.delete(entries.first {it.text.startsWith("zz1zz")}.id)
        LabelRunController.start(app,repo.entries())
        waitUntil {LabelRunController.state.value.phase==RunPhase.DONE}
        assertEquals(RunPhase.DONE,LabelRunController.state.value.phase)
        assertTrue(bodies.toString(),bodies.none {it.contains("zz1zz")});assertEquals(LabelRunController.state.value.toString(),2,labels.all().size)
    }
}
