package dev.sudharsana.babbleflow

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** onphone-speed S2a: the shared and own branches of the on phone engine, with a fake recognizer so no native library is needed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneEngineTest {
    @org.junit.After fun noLeak() {
        val end = System.nanoTime() + 60_000_000_000L
        while (TakeRecognizer.alive.get() != 0 && System.nanoTime() < end) Thread.sleep(10)
        assertEquals("recognizers still counted after the test", 0, TakeRecognizer.alive.get())
    }
    private val c get() = RuntimeEnvironment.getApplication()
    private class Fake(val text: String = "hello there") : SpeechTranscriber {
        @Volatile var closed = false; @Volatile var calls = 0
        @Volatile var onDecode: () -> Unit = {}
        val seenCancelled: MutableList<Boolean> = java.util.Collections.synchronizedList(mutableListOf())
        val languages: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean): LocalTranscriber.Recognition { calls++; languages += language; seenCancelled += cancelled(); onDecode(); seenCancelled += cancelled(); return LocalTranscriber.Recognition(text, "en") }
        override fun close() { closed = true }
    }
    private val pcm = ByteArray(3200) { if (it % 2 == 0) 0 else 8 }
    private fun request(take: TakeRecognizer?) = SpeechRequest(pcm, setOf("en"), emptyList(), recognizer = take)
    private fun keyOf(model: String = "phone-model", language: String = "en") = RecognizerKey.of(c, model, language)
    private fun await(check: () -> Boolean) { val end = System.nanoTime() + 60_000_000_000L; while (!check() && System.nanoTime() < end) Thread.sleep(10); assertTrue(check()) }

    @Test fun `the take's recognizer is used, reports warm, and is never closed by the engine`() = runBlocking {
        val shared = Fake(); val owns = mutableListOf<Fake>()
        val take = TakeRecognizer(); take.preload(keyOf()) { shared }
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> Fake().also { owns += it } }
        val out = engine.transcribe(request(take), StepDeadline.SINGLE_STEP) as SpeechOutcome.Text
        engine.transcribe(request(take), StepDeadline.SINGLE_STEP)      // a second piece of the same take
        assertEquals(2, shared.calls); assertFalse("the take closes it, not the engine", shared.closed); assertTrue(owns.isEmpty())
        assertEquals(true, out.engine!!.warm); assertEquals("hello there", out.text)
        take.close(); await { shared.closed }
    }

    @Test fun `the take's language reaches a preloaded recognizer on every piece, and a take with several languages sends none`() = runBlocking {
        val shared = Fake()
        val take = TakeRecognizer(); take.preload(keyOf()) { shared }
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> Fake() }
        engine.transcribe(SpeechRequest(pcm, setOf("hi"), emptyList(), recognizer = take), StepDeadline.SINGLE_STEP)
        engine.transcribe(SpeechRequest(pcm, setOf("ar"), emptyList(), recognizer = take), StepDeadline.SINGLE_STEP)
        engine.transcribe(SpeechRequest(pcm, setOf("hi", "en"), emptyList(), recognizer = take), StepDeadline.SINGLE_STEP)
        assertEquals(listOf("hi", "ar", ""), shared.languages.toList())
        take.close(); await { shared.closed }
    }

    @Test fun `the cancel check the decode polls follows the take's job`() = runBlocking {
        val fake = Fake(); val started = kotlinx.coroutines.CompletableDeferred<Unit>(); val proceed = java.util.concurrent.CountDownLatch(1)
        fake.onDecode = { started.complete(Unit); proceed.await() }
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> fake }
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { engine.transcribe(request(null), StepDeadline.SINGLE_STEP) }
        started.await(); job.cancel(); proceed.countDown(); job.join()
        assertEquals("not cancelled before the job is, cancelled after", listOf(false, true), fake.seenCancelled.toList())
    }

    @Test fun `with no take recognizer the engine loads its own, closes it, and reports cold`() = runBlocking {
        val owns = mutableListOf<Fake>()
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> Fake().also { owns += it } }
        val out = engine.transcribe(request(null), StepDeadline.SINGLE_STEP) as SpeechOutcome.Text
        assertEquals(1, owns.size); assertTrue(owns.single().closed); assertEquals(1, owns.single().calls); assertEquals(false, out.engine!!.warm)
    }

    @Test fun `a take recognizer for another model is released first, then the engine loads and closes its own`() = runBlocking {
        val shared = Fake(); val owns = mutableListOf<Fake>(); var sharedClosedWhenOwnLoaded: Boolean? = null
        val take = TakeRecognizer(); take.preload(keyOf(model = "other-model")) { shared }
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> sharedClosedWhenOwnLoaded = shared.closed; Fake().also { owns += it } }
        val out = engine.transcribe(request(take), StepDeadline.SINGLE_STEP) as SpeechOutcome.Text
        assertEquals("the held model is gone before the second one loads", true, sharedClosedWhenOwnLoaded)
        assertEquals(0, shared.calls); assertTrue(owns.single().closed); assertEquals(false, out.engine!!.warm)
        // A later piece of the same take loads its own too: the holder has ended.
        engine.transcribe(request(take), StepDeadline.SINGLE_STEP); assertEquals(2, owns.size)
    }

    @Test fun `a changed language is a different key for multilingual Whisper, which reads it`() = runBlocking {
        val shared = Fake(); val owns = mutableListOf<Fake>(); val whisper = ModelFixtures.WHISPER_BASE
        val take = TakeRecognizer(); take.preload(keyOf(model = whisper, language = "ta")) { shared }
        val engine = PhoneEngine(c, whisper) { _, _, _ -> Fake().also { owns += it } }
        engine.transcribe(request(take), StepDeadline.SINGLE_STEP)       // the request says "en"
        assertEquals(0, shared.calls); assertEquals(1, owns.size)
    }

    @Test fun `a request that forces auto uses the empty language for the key and the load, whatever languages it names`() = runBlocking {
        val shared = Fake(); val whisper = ModelFixtures.WHISPER_BASE
        val take = TakeRecognizer(); take.preload(keyOf(model = whisper, language = "")) { shared }
        val engine = PhoneEngine(c, whisper) { _, _, _ -> error("the take's recognizer must be used") }
        val auto = SpeechRequest(pcm, setOf("ta"), emptyList(), recognizer = take, flipped = true)
        engine.transcribe(auto, StepDeadline.SINGLE_STEP)
        assertEquals(1, shared.calls)
        // Without it the same request names Tamil, a different key, so the held model is not used.
        val languages = mutableListOf<String>()
        val plain = PhoneEngine(c, whisper) { _, language, _ -> languages += language; Fake() }
        plain.transcribe(SpeechRequest(pcm, setOf("ta"), emptyList(), recognizer = take), StepDeadline.SINGLE_STEP)
        assertEquals(listOf("ta"), languages)
        val own = mutableListOf<String>()
        val forced = PhoneEngine(c, whisper) { _, language, _ -> own += language; Fake() }
        forced.transcribe(SpeechRequest(pcm, setOf("ta"), emptyList(), flipped = true), StepDeadline.SINGLE_STEP)
        assertEquals("its own load is auto too", listOf(""), own)
        take.close()
    }

    @Test fun `a flipped request keeps the language for a model that does not read it`() = runBlocking {
        val languages = mutableListOf<String>()
        val engine = PhoneEngine(c, ModelFixtures.INDIC_TA) { _, language, _ -> languages += language; Fake() }
        engine.transcribe(SpeechRequest(pcm, setOf("ta"), emptyList(), flipped = true), StepDeadline.SINGLE_STEP)
        assertEquals(listOf("ta"), languages)
    }

    @Test fun `a changed language keeps the recognizer for a model that does not read it`() = runBlocking {
        val shared = Fake(); val owns = mutableListOf<Fake>(); val parakeet = ModelFixtures.PARAKEET_06B
        val take = TakeRecognizer(); take.preload(keyOf(model = parakeet, language = "es")) { shared }
        val engine = PhoneEngine(c, parakeet) { _, _, _ -> Fake().also { owns += it } }
        engine.transcribe(request(take), StepDeadline.SINGLE_STEP)       // the request says "en"
        assertEquals(1, shared.calls); assertTrue(owns.isEmpty()); assertFalse(shared.closed)
        take.close(); await { shared.closed }
    }

    @Test fun `a changed dictionary is a different key`() = runBlocking {
        val shared = Fake(); val owns = mutableListOf<Fake>()
        val take = TakeRecognizer(); take.preload(keyOf()) { shared }
        c.appPrefs().edit().putString(Dictionary.PREF_KEY, "Kubernetes").commit()
        val engine = PhoneEngine(c, "phone-model") { _, _, _ -> Fake().also { owns += it } }
        engine.transcribe(request(take), StepDeadline.SINGLE_STEP)
        assertEquals(0, shared.calls); assertEquals(1, owns.size)
    }

    @Test fun `the engine's own recognizer is counted while it is loaded and given back after its close, also when the load fails`() = runBlocking {
        var duringLoad = -1; var duringDecode = -1
        val own = object : SpeechTranscriber {
            override fun transcribeDetailed(samples: FloatArray, sampleRate: Int, wantTimes: Boolean, language: String, cancelled: () -> Boolean): LocalTranscriber.Recognition { duringDecode = TakeRecognizer.alive.get(); return LocalTranscriber.Recognition("hello there", "en") }
            override fun close() {}
        }
        PhoneEngine(c, "phone-model") { _, _, _ -> duringLoad = TakeRecognizer.alive.get(); own }.transcribe(request(null), StepDeadline.SINGLE_STEP)
        assertEquals(1, duringLoad); assertEquals(1, duringDecode); assertEquals(0, TakeRecognizer.alive.get())
        // Nothing loaded, and an exception while loading: neither leaves a count behind.
        PhoneEngine(c, "phone-model") { _, _, _ -> null }.transcribe(request(null), StepDeadline.SINGLE_STEP)
        assertEquals(0, TakeRecognizer.alive.get())
        runCatching { PhoneEngine(c, "phone-model") { _, _, _ -> error("native") }.transcribe(request(null), StepDeadline.SINGLE_STEP) }
        assertEquals(0, TakeRecognizer.alive.get())
    }

    @Test fun `the core count is read once per own load, passed to the load and reported`() = runBlocking {
        var reads = 0; var passed = -1
        val engine = PhoneEngine(c, "phone-model", { reads++; 4 }) { _, _, t -> passed = t; Fake() }
        val out = engine.transcribe(request(null), StepDeadline.SINGLE_STEP) as SpeechOutcome.Text
        assertEquals(1, reads); assertEquals(4, passed); assertEquals(4, out.engine!!.threads)
    }

    @Test fun `a piece served by the take's recognizer reports the count that recognizer was loaded with, and reads none`() = runBlocking {
        var reads = 0; val shared = Fake()
        val take = TakeRecognizer(); take.preload(keyOf(), 3) { shared }
        val engine = PhoneEngine(c, "phone-model", { reads++; 4 }) { _, _, _ -> Fake() }
        val out = engine.transcribe(request(take), StepDeadline.SINGLE_STEP) as SpeechOutcome.Text
        assertEquals(3, out.engine!!.threads); assertEquals(0, reads); take.close(); await { shared.closed }
    }
    // ---- why the model did not load (reliability-12) ----
    private fun failure(create: (String, String, Int) -> SpeechTranscriber?): SpeechOutcome.Failed =
        runBlocking { PhoneEngine(c, "phone-model", { 2 }, create).transcribe(request(null), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed

    @Test fun `a load that runs out of memory says so and keeps the failure kind`() {
        val out = failure { _, _, _ -> throw OutOfMemoryError("java heap") }
        assertEquals(ModelLoadFailure.MEMORY, out.loadFailure); assertEquals(PhoneEngine.NOT_ENOUGH_MEMORY, out.note)
        assertEquals(FailureKind.SERVER_ERROR, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery)
        assertEquals(0, TakeRecognizer.alive.get())
    }

    @Test fun `a load that reports memory through the engine reason says so`() {
        val out = failure { _, _, _ -> throw ModelLoadException(ModelLoadFailure.MEMORY) }
        assertEquals(ModelLoadFailure.MEMORY, out.loadFailure); assertEquals(PhoneEngine.NOT_ENOUGH_MEMORY, out.note)
    }

    @Test fun `missing or unreadable files say to download again`() {
        val out = failure { _, _, _ -> null }
        assertEquals(ModelLoadFailure.FILES, out.loadFailure); assertEquals(PhoneEngine.COULD_NOT_LOAD, out.note)
        assertEquals(FailureKind.SERVER_ERROR, out.kind)
    }

    @Test fun `a native library that did not start does not tell the person to download again`() {
        val out = failure { _, _, _ -> throw ModelLoadException(ModelLoadFailure.RUNTIME) }
        assertEquals(ModelLoadFailure.RUNTIME, out.loadFailure); assertNotEquals(PhoneEngine.COULD_NOT_LOAD, out.note)
        // The note is a stored key of a meeting pass. UserText maps it (groundwork for ADR 0018: the meeting view does not read through UserText yet).
        assertEquals(RecordingMessages.TRANSCRIPTION_FAILED_KEPT, out.note)
    }

    @Test fun `a load reason never carries the engine's text`() {
        assertEquals("MEMORY", ModelLoadException(ModelLoadFailure.MEMORY).message)
        val out = failure { _, _, _ -> throw OutOfMemoryError("/data/user/0/secret/path") }
        assertFalse(out.note.contains("secret")); assertFalse(out.note.contains("/"))
    }

    // ---- where a failed load is classified (one function for both transcribers) ----
    @Test fun `a java heap out of memory is memory whatever the files say`() {
        assertEquals(ModelLoadFailure.MEMORY, loadFailureOf(OutOfMemoryError(), filesComplete = false))
        assertEquals(ModelLoadFailure.MEMORY, loadFailureOf(OutOfMemoryError(), filesComplete = true))
    }

    @Test fun `a native library that did not start is the runtime, never memory and never a bad download`() {
        assertEquals(ModelLoadFailure.RUNTIME, loadFailureOf(UnsatisfiedLinkError(), filesComplete = true))
        assertEquals(ModelLoadFailure.RUNTIME, loadFailureOf(NoClassDefFoundError(), filesComplete = false))
    }

    @Test fun `an engine exception with complete files is memory, with no read of the phone's free memory`() {
        // The engine fails a native allocation with an exception, never with OutOfMemoryError; a model needs far more than its file size, so free memory is not asked.
        assertEquals(ModelLoadFailure.MEMORY, loadFailureOf(IllegalArgumentException("native"), filesComplete = true))
        assertEquals(ModelLoadFailure.MEMORY, loadFailureOf(RuntimeException(), filesComplete = true))
    }

    @Test fun `an engine exception with files that are not complete is the bad download case`() {
        assertNull(loadFailureOf(IllegalArgumentException("native"), filesComplete = false))
        assertNull(loadFailureOf(RuntimeException(), filesComplete = false))
    }

    @Test fun `a hotword rejection with complete files is reported as memory, on purpose`() {
        // The engine throws one exception for a failed native allocation and for a rejected hotword setup; the classifier never sees which, so memory wins.
        assertEquals(ModelLoadFailure.MEMORY, loadFailureOf(HotwordConfigurationException("rejected"), filesComplete = true))
        assertNull(loadFailureOf(HotwordConfigurationException("rejected"), filesComplete = false))
    }

    @Test fun `the memory sentence fits the voice keyboard and the floating mic in every language`() {
        val locales = listOf("", "-es", "-fr", "-it", "-ja", "-pt-rBR", "-ru", "-tr", "-zh-rCN")
        val keys = listOf("speech_model_out_of_memory", "speech_model_files_unusable")
        locales.forEach { suffix ->
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(java.io.File("src/main/res/values$suffix/strings.xml"))
            val all = doc.getElementsByTagName("string")
            keys.forEach { key ->
                val text = (0 until all.length).map { all.item(it) as org.w3c.dom.Element }.first { it.getAttribute("name") == key }.textContent.replace("\\'", "'")
                // Those two surfaces cut a take's message at 90 characters (take(90)).
                assertTrue("values$suffix/$key is ${text.length} characters", text.length <= 90)
            }
        }
    }

    // ---- the two transcribers use that classification (the native library is absent in a unit test, which is an Error: the runtime) ----
    private fun whole(name: String) = java.io.File(c.filesDir, "models/$name").apply {
        mkdirs(); listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt").forEach { java.io.File(this, it).writeBytes(byteArrayOf(1)) }
    }

    @Test fun `an offline model whose native library cannot start says runtime, not bad files`() {
        whole("some-parakeet-style-model")
        val thrown = runCatching { LocalTranscriber.create(c, "some-parakeet-style-model") }.exceptionOrNull()
        assertEquals(ModelLoadFailure.RUNTIME, (thrown as ModelLoadException).reason)
    }

    @Test fun `a Nemotron model whose native library cannot start says runtime, not bad files`() {
        val archive = MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMOTRON_STREAMING }.archive
        whole(archive)
        val thrown = runCatching { LocalTranscriber.create(c, archive) }.exceptionOrNull()
        assertEquals(ModelLoadFailure.RUNTIME, (thrown as ModelLoadException).reason)
    }

    // The app's own file check (modelFilesComplete) is the only thing that sends a person to download again: a missing, empty (short) or unreadable file.
    private fun lacking(name: String, drop: String, how: (java.io.File) -> Unit): java.io.File = whole(name).also { dir ->
        how(dir.listFiles()!!.first { it.name.startsWith(drop) })
    }

    @Test fun `a model folder with missing files is still a null, the one bad download case`() {
        java.io.File(c.filesDir, "models/empty-model").mkdirs()
        assertNull(LocalTranscriber.create(c, "empty-model"))
        assertNull(NemotronTranscriber.create(java.io.File(c.filesDir, "models/empty-model"), 1))
    }

    // These three cases stop at the config step, before the engine loads and before the classifier runs. A non-empty file with bad bytes passes the file
    // check and reads as memory (see loadFailureOf); the SHA-256 check at download time is what keeps such a file out.
    @Test fun `a missing, empty or unreadable file reads as the download sentence`() {
        val archive = MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMOTRON_STREAMING }.archive
        val cases = listOf<(java.io.File) -> Unit>(
            { it.delete() },                                     // missing
            { it.writeBytes(ByteArray(0)) },                     // empty: nothing left of it
            { it.delete(); it.mkdirs() },                        // unreadable: a folder where the file belongs, which is not a file
        )
        cases.forEachIndexed { i, damage ->
            val offline = lacking("some-parakeet-style-model-$i", "tokens", damage)
            assertFalse(LocalTranscriber.modelFilesComplete(offline))
            assertNull("offline case $i", LocalTranscriber.create(c, offline.name))
            java.io.File(c.filesDir, "models/$archive").deleteRecursively()
            val nemotron = lacking(archive, "joiner", damage)
            assertFalse(NemotronTranscriber.filesComplete(nemotron))
            assertNull("nemotron case $i", LocalTranscriber.create(c, archive))
        }
    }

    // ---- the call sites run the file check on the engine's own folder after the engine refuses (a fake recognizer builder stands in for the engine) ----
    private fun refusing(onThrow: () -> Unit = {}): Nothing { onThrow(); throw IllegalStateException("engine refused") }

    @Test fun `an offline engine that refuses complete files reads as memory`() {
        whole("seam-offline-complete")
        val thrown = runCatching { LocalTranscriber.create(c, "seam-offline-complete") { refusing() } }.exceptionOrNull()
        assertEquals(ModelLoadFailure.MEMORY, (thrown as ModelLoadException).reason)
    }

    @Test fun `an offline engine that refuses after a file went missing reads as the download sentence`() {
        val dir = whole("seam-offline-damaged")
        val out = LocalTranscriber.create(c, "seam-offline-damaged") { refusing { java.io.File(dir, "tokens.txt").delete() } }
        assertNull(out)
    }

    @Test fun `a Nemotron engine that refuses complete files reads as memory`() {
        val dir = whole(MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMOTRON_STREAMING }.archive)
        val thrown = runCatching { NemotronTranscriber.create(dir, 1) { refusing() } }.exceptionOrNull()
        assertEquals(ModelLoadFailure.MEMORY, (thrown as ModelLoadException).reason)
    }

    @Test fun `a Nemotron engine that refuses after a file went missing reads as the download sentence`() {
        val dir = whole(MODEL_CATALOG.single { it.architecture == ModelArchitecture.NEMOTRON_STREAMING }.archive)
        assertNull(NemotronTranscriber.create(dir, 1) { refusing { java.io.File(dir, "joiner.int8.onnx").delete() } })
    }
}
