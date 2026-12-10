package dev.sudharsana.babbleflow

import android.content.Context
import java.io.File

/** On-phone speech models in a test: writes the files that make [ModelDownloader.isInstalled] true, with no real model. */
internal object ModelFixtures {
    const val PARAKEET_110M = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8"
    const val PARAKEET_06B = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
    const val WHISPER_BASE_EN = "sherpa-onnx-whisper-base.en"
    const val WHISPER_BASE = "sherpa-onnx-whisper-base"
    const val INDIC_TA = "sherpa-onnx-indicconformer-ta-int8"

    fun model(archive: String) = MODEL_CATALOG.first { it.archive == archive }

    fun install(c: Context, archive: String) {
        val model = model(archive)
        val dir = ModelDownloader.modelDir(c, model).apply { mkdirs() }
        if (model.files.isNotEmpty()) model.files.forEach { File(dir, it.name).writeText("fixture") }
        else { File(dir, "tokens.txt").writeText("a 0"); File(dir, "model.int8.onnx").writeText("fixture") }
    }

    fun clear(c: Context) { File(c.filesDir, "models").deleteRecursively() }
}

/** Sets the feature flag for one test and puts it back, together with the pair listener and the native engine seam. */
internal class BilingualTestState(private val c: Context) {
    private val oldFlag = BilingualFlags.feature
    private val oldNative = SpeechFlows.nativeAvailable
    private val oldAbis = NativeEngine.deviceAbis

    fun setUp(feature: Boolean = true) {
        c.appPrefs().edit().clear().commit()
        ModelFixtures.clear(c)
        BilingualFlags.feature = feature
        SpeechFlows.nativeAvailable = { true }
        // The reader asks the device's ABI where a take asks the engine, so the test phone is an arm64 phone (see ArmDeviceRule).
        NativeEngine.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
        LanguagePair.install(c)
    }

    fun tearDown() {
        BilingualFlags.feature = oldFlag
        SpeechFlows.nativeAvailable = oldNative
        NativeEngine.deviceAbis = oldAbis
        PhoneOnly.set(c, false)
        LanguagePair.refresh()
    }
}
