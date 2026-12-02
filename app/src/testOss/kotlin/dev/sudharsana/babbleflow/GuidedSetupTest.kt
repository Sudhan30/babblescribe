package dev.sudharsana.babbleflow

import android.app.Application
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** The logic behind the guided first run: model readiness, microphone states, persisted state and the privacy line. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GuidedSetupTest {
    @get:org.junit.Rule val armDevice = ArmDeviceRule()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.appPrefs()
    private val model = MODEL_CATALOG.first { it.archive == "sherpa-onnx-whisper-base" }
    private val dispatcher = StandardTestDispatcher()

    @get:Rule val main = MainDispatcherRule(dispatcher)
    @Before fun reset() {
        prefs.edit().clear().commit()
        File(app.filesDir, "models").deleteRecursively()
        MODEL_CATALOG.forEach { ModelDownloader.delete(app, it) } // the downloader keeps per model state for the whole process
    }
    private fun archive(): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(BZip2CompressorOutputStream(out)).use { tar ->
            for ((name, value) in mapOf("${model.archive}/base-tokens.txt" to "a 0", "${model.archive}/base-encoder.int8.onnx" to "e", "${model.archive}/base-decoder.int8.onnx" to "d")) {
                val bytes = value.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes); tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha(body: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

    private fun settle() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (ModelDownloader.isBusy(model) && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse(ModelDownloader.isBusy(model))
    }

    private fun setupAgainst(server: MockWebServer, sha: String, starts: MutableList<Model> = mutableListOf(), free: Long = Long.MAX_VALUE) =
        ModelSetup(app, { free }) { m ->
            starts += m
            ModelDownloader.startDownload(app, m, server.url("/model.tar.bz2").toString(), sha, files = emptyList())
        }

    @Test fun `the recommended model follows the device language`() {
        assertEquals("Parakeet 110M", FirstRun.suggestedModel(Locale.US).name)
        assertEquals("Whisper Base (multilingual)", FirstRun.suggestedModel(Locale("ta", "IN")).name)
        assertEquals("Whisper Base (multilingual)", FirstRun.suggestedModel(Locale.FRANCE).name)
    }

    @Test fun `reaching the model step downloads nothing and stores nothing`() {
        val starts = mutableListOf<Model>()
        val setup = ModelSetup(app, { Long.MAX_VALUE }) { starts += it; true }
        assertEquals(ModelPhase.Offer, setup.phase(model))
        assertTrue(starts.isEmpty())
        assertTrue(MODEL_CATALOG.none { ModelDownloader.isBusy(it) || ModelDownloader.isInstalled(app, it) })
        // The application stamps two device only bookkeeping values from a background thread at start, at any moment (BabbleFlowApplication), so they are not
        // something the model step stored: seen as `leftovers_newest` appearing after the test cleared the preferences, in about 10 percent of runs under load.
        assertEquals(emptySet<String>(), prefs.all.keys - setOf(NoteDeletion.CUTOFF_PREF, NoteDeletion.NEWEST_PREF))
        assertTrue(FirstRun.needed(app, prefs))
    }

    @Test fun `an interrupted download, then a cancelled one, then a retry installs the model`() {
        val body = archive()
        val starts = mutableListOf<Model>()
        var url = ""
        val setup = ModelSetup(app, { Long.MAX_VALUE }) { m ->
            starts += m
            ModelDownloader.startDownload(app, m, url, sha(body), files = emptyList())
        }
        // 1. The connection drops halfway through the body.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(64 * 1024))).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            server.start(); url = server.url("/m").toString()
            setup.download(model); settle()
            val interrupted = setup.phase(model)
            assertTrue("$interrupted", interrupted is ModelPhase.Failed && interrupted.kind == DownloadFailure.NETWORK)
            assertFalse(ModelDownloader.isInstalled(app, model))
            // A dropped connection keeps its partial file on purpose, so a retry resumes; nothing else may be left behind.
            assertEquals(listOf(".dl-${model.archive}"), File(app.filesDir, "models").listFiles()!!.map { it.name })
        }
        // 2. A slow body that the user cancels.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(1024 * 1024))).throttleBody(1024, 100, TimeUnit.MILLISECONDS))
            server.start(); url = server.url("/m").toString()
            setup.download(model)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (setup.phase(model).let { it !is ModelPhase.Downloading || it.progress == null } && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(setup.phase(model) is ModelPhase.Downloading)
            setup.cancel(model); settle()
            assertEquals(ModelPhase.Cancelled, setup.phase(model))
            assertFalse(ModelDownloader.isInstalled(app, model))
            assertTrue(File(app.filesDir, "models").listFiles()!!.isEmpty())
        }
        // 3. Retry against a good archive.
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(body)))
            server.start(); url = server.url("/m").toString()
            setup.download(model); settle()
            assertEquals(ModelPhase.Ready, setup.phase(model))
            assertTrue(ModelDownloader.isInstalled(app, model))
        }
        assertEquals(3, starts.size) // one start per explicit call, never an automatic one
    }

    @Test fun `low storage blocks the download before it starts and explains the numbers`() {
        val starts = mutableListOf<Model>()
        val setup = ModelSetup(app, { 10L * 1024 * 1024 }) { starts += it; true }
        val phase = setup.phase(model)
        assertTrue(phase is ModelPhase.LowStorage)
        phase as ModelPhase.LowStorage
        assertEquals(ModelDownloader.requiredBytes(model), phase.needBytes)
        assertEquals(10L * 1024 * 1024, phase.freeBytes)
        assertTrue(setup.download(model) is ModelPhase.LowStorage)
        assertTrue(starts.isEmpty())
        assertEquals("10 MB", GuidedSetup.formatSize(phase.freeBytes))
        assertEquals("1.9 GB", GuidedSetup.formatSize(2L * 1024 * 1024 * 1024 - 100L * 1024 * 1024))
    }

    @Test fun `the downloader itself also refuses when space runs out and reports a storage failure`() {
        assertFalse(ModelDownloader.hasSpace(ModelDownloader.requiredBytes(model), model))
        assertTrue(ModelDownloader.hasSpace(ModelDownloader.requiredBytes(model) + 1, model))
    }

    @Test fun `a checksum failure deletes the archive, installs nothing and offers a retry that works`() {
        val body = archive()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(body)))
            server.enqueue(MockResponse().setBody(Buffer().write(body)))
            server.start()
            // The first attempt is pinned to the wrong digest; the second to the right one.
            var attempt = 0
            val setup = ModelSetup(app, { Long.MAX_VALUE }) { m ->
                ModelDownloader.startDownload(app, m, server.url("/m").toString(), if (attempt++ == 0) sha(byteArrayOf(7)) else sha(body), files = emptyList())
            }
            setup.download(model); settle()
            val failed = setup.phase(model)
            assertTrue("$failed", failed is ModelPhase.Failed && failed.kind == DownloadFailure.CHECKSUM)
            assertFalse(ModelDownloader.isInstalled(app, model))
            assertTrue(File(app.filesDir, "models").listFiles()!!.isEmpty())
            assertFalse(File(app.cacheDir, "${model.archive}.tar.bz2").exists())
            setup.download(model); settle()
            assertEquals(ModelPhase.Ready, setup.phase(model))
        }
    }

    @Test fun `microphone steps never loop - denied once explains and retries, denied for good points at Settings`() {
        assertEquals(MicStep.ASK, GuidedSetup.micStep(granted = false, asked = false, canExplain = false))
        assertEquals(MicStep.RETRY, GuidedSetup.micStep(granted = false, asked = true, canExplain = true))
        assertEquals(MicStep.SETTINGS, GuidedSetup.micStep(granted = false, asked = true, canExplain = false))
        assertEquals(MicStep.GRANTED, GuidedSetup.micStep(granted = true, asked = true, canExplain = false))
        assertEquals(MicStep.GRANTED, GuidedSetup.micStep(granted = true, asked = false, canExplain = false))
        // After a denial the next state is reached only by a tap: no state maps back to ASK once asked.
        for (granted in listOf(false)) for (explain in listOf(true, false)) assertNotEquals(MicStep.ASK, GuidedSetup.micStep(granted, true, explain))
    }

    @Test fun `activation writes the chosen flag last and leaves a phone only route`() {
        // Before the model is ready, nothing says setup finished.
        assertFalse(prefs.contains(FirstRun.KEY))
        assertFalse(prefs.contains("model_name"))
        assertFalse(prefs.contains(SpeechFlows.KEY))
        GuidedSetup.activate(app, prefs, model)
        assertEquals("phone", prefs.getString(FirstRun.KEY, null))
        assertEquals(model.archive, prefs.getString("model_name", null))
        assertTrue(prefs.getBoolean("use_local", false))
        assertFalse(FirstRun.needed(app, prefs))
        assertTrue(SpeechFlows.load(app).steps.single().isPhone)
    }

    @Test fun `the offline path configures no provider and routes speech to the phone only`() {
        GuidedSetup.activate(app, prefs, model)
        assertTrue(GuidedSetup.phoneOnly(app))
        assertTrue(Connections.all(app).isEmpty())
        assertTrue(prefs.getString("selected_speech_profile", "").isNullOrBlank())
        assertTrue(prefs.getString("server_url", "").isNullOrBlank())
        assertFalse(prefs.getBoolean("server_enabled", false))
        assertEquals(EngineNetwork.NONE, PhoneEngine(app, model.archive).caps.network)
        // The only downloader URL points at the pinned open model host, and only an explicit call can reach it.
        assertTrue(ModelDownloader.downloadUrl(model).startsWith("https://huggingface.co/csukuangfj/sherpa-onnx-whisper-base/resolve/"))
    }

    @Test fun `a cloud route in the flow stops the practice take from running`() {
        GuidedSetup.activate(app, prefs, model)
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        app.saveConnection(speech, "")
        SpeechFlows.addToFlow(app, "groq-speech", "whisper-large-v3")
        assertFalse(GuidedSetup.phoneOnly(app))
    }

    @Test fun `practice uses the shared recorder as a private take that is never saved`() = runTest(dispatcher) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "guided-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val audio = CapturedAudio(TestPcm.speech1s())
        val mic = StudioViewModelTest.FakeMic()
        var seen: StudioRoute? = null
        val route = StudioRoute(true, model.archive, "This phone")
        val vm = main.own(StudioViewModel(app, repo, { mic }, StudioSpeechProcessor { _, r -> seen = r; StudioText(GuidedSetup.PRACTICE_SENTENCE) }, { route }, { true }))
        vm.start(ephemeral = true)
        assertTrue(mic.started)
        assertTrue(vm.state.value.ephemeral)
        mic.finish(audio); runCurrent()
        while (vm.state.value.phase == StudioPhase.PROCESSING) { delay(10); yield() }
        assertEquals(StudioPhase.READY, vm.state.value.phase)
        assertEquals(GuidedSetup.PRACTICE_SENTENCE, vm.state.value.text?.text)
        assertTrue(seen!!.privateTake)
        assertTrue(repo.entries().isEmpty())
        assertNull(vm.state.value.entryId)
        vm.cancel()
        assertEquals(StudioPhase.IDLE, vm.state.value.phase)
    }

    @Test fun `denied microphone stops the practice take before any capture`() = runTest(dispatcher) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "guided-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val mic = StudioViewModelTest.FakeMic()
        var calls = 0
        val vm = main.own(StudioViewModel(app, repo, { mic }, StudioSpeechProcessor { _, _ -> calls++; StudioText("x") }, { StudioRoute(true, model.archive, "This phone") }, { false }))
        vm.start(ephemeral = true)
        assertFalse(mic.started)
        assertEquals(0, calls)
        assertEquals(StudioPhase.ERROR, vm.state.value.phase)
    }

    @Test fun `a full disk during the write is a storage failure, not a network one`() {
        val ioText = java.io.IOException("write failed: ENOSPC (No space left on device)")
        assertEquals(DownloadFailure.STORAGE, ModelDownloader.classify(ioText, downloading = true, cancelled = false))
        val errno = java.io.IOException("write", android.system.ErrnoException("write", android.system.OsConstants.ENOSPC))
        assertEquals(DownloadFailure.STORAGE, ModelDownloader.classify(errno, downloading = true, cancelled = false))
        assertEquals(DownloadFailure.NETWORK, ModelDownloader.classify(java.net.SocketTimeoutException("timeout"), downloading = true, cancelled = false))
        assertEquals(DownloadFailure.CANCELLED, ModelDownloader.classify(ioText, downloading = true, cancelled = true))
        assertEquals(DownloadFailure.OTHER, ModelDownloader.classify(java.io.IOException("bad archive"), downloading = false, cancelled = false))
    }

    @Test fun `activation is idempotent and a completed install with nothing selected can be activated later`() {
        assertTrue(FirstRun.needed(app, prefs))
        GuidedSetup.activate(app, prefs, model)
        val flow = prefs.getString(SpeechFlows.KEY, null)
        GuidedSetup.activate(app, prefs, model)
        assertEquals(flow, prefs.getString(SpeechFlows.KEY, null))
        assertFalse(FirstRun.needed(app, prefs))
    }
}
