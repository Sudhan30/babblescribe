package dev.sudharsana.babbleflow

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File

/**
 * The sherpa-onnx diarizer and speaker embedding model, loaded from the verified speaker pack. It lives only in the `:speaker` process
 * ([SpeakerService]) and is the one place that calls the native library for speakers. Needs a device to run (the native library is arm only in this
 * app); [SpeakerRun] and everything around it is tested with a stand in [DiarizerBackend].
 */
internal class SherpaDiarizer(private val dir: File, speakers: Int?) : DiarizerBackend, AutoCloseable {
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    private val segmentation = File(dir, SpeakerPack.SEGMENTATION).path
    private val embedding = File(dir, SpeakerPack.EMBEDDING).path
    private var config = OfflineSpeakerDiarizationConfig(
        segmentation = OfflineSpeakerSegmentationModelConfig(pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = segmentation), numThreads = threads, debug = false, provider = "cpu"),
        embedding = SpeakerEmbeddingExtractorConfig(model = embedding, numThreads = threads, debug = false, provider = "cpu"),
        clustering = FastClusteringConfig(numClusters = speakers ?: -1, threshold = SpeakerRun.CLUSTER_THRESHOLD),
        minDurationOn = 0.3f, minDurationOff = 0.5f,
    )
    private val diarizer = OfflineSpeakerDiarization(config = config)
    private val extractor = SpeakerEmbeddingExtractor(config = config.embedding)

    override fun diarize(samples: FloatArray, numClusters: Int?, threshold: Float): List<RawTurn> {
        // With a count the clusterer is told the count; without one the threshold decides.
        config = config.copy(clustering = FastClusteringConfig(numClusters = numClusters ?: -1, threshold = threshold))
        diarizer.setConfig(config)
        return diarizer.process(samples).map { RawTurn(it.start, it.end, it.speaker) }
    }

    override fun embed(samples: FloatArray): FloatArray? {
        val stream = extractor.createStream()
        return try {
            stream.acceptWaveform(samples, SpeakerRun.SAMPLE_RATE); stream.inputFinished()
            if (extractor.isReady(stream)) extractor.compute(stream) else null
        } finally { stream.release() }
    }

    override fun close() { runCatching { diarizer.release() }; runCatching { extractor.release() } }
}
